"""Offline verification. No cloud credentials, network, or live model calls."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import MagicMock, patch
from agent import Broker, BODY_LIMIT, PERIOD, parse, stale
from sorter import Sorter, classify, choices, MAX_CLAUDE_CALLS, model_input, validate

NOW = 1800000000
SLOT = "a" * 32
TOKEN = "x" * 43


def item(i, text):
    return dict(token=f"{i:043d}", kind="screenshot", topic="Screenshots", lines=[text], labels=[], sensitive=False)


def work(rows):
    return dict(version=1, id=TOKEN, slot=SLOT, items=rows, smart=True)


class TestBroker(unittest.TestCase):
    def test_invitation_limits(self):
        invite = dict(mode="invite", ticket=TOKEN, slot=SLOT, expires=NOW+300)
        self.assertEqual(parse(invite, NOW), invite)
        self.assertIsNone(parse(invite, NOW+301))
        self.assertIsNone(parse({"mode": "off"}, NOW))
        for change in [dict(expires=NOW+500), dict(mode="unknown"), dict(slot="../folder"), dict(ticket="")]:
            with self.assertRaises(ValueError):
                parse(invite | change, NOW)

    def test_queue_records_and_receipts(self):
        for kind in ("m","p","i","cm","cp","qm","qp","bm","bp","am","ap","ai","acm","acp"):
            name = kind + "/" + TOKEN
            self.assertFalse(stale(name, 95, 0))
            self.assertTrue(stale(name, BODY_LIMIT+1, 0))
            self.assertEqual(stale(name,95,15*PERIOD),not kind.startswith("a"))
            self.assertTrue(stale(name,95,31*PERIOD))
        for name in ("invalid","mp/"+TOKEN,"cp/"+TOKEN+"/more","bp/../","i/"+TOKEN[:-1]):
            self.assertTrue(stale(name,100,0))
        self.assertTrue(stale("acm/"+TOKEN,1025,0))

    def test_link_restarts_and_revokes_without_resurrection(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)/"state"
            backend = MagicMock()
            backend.closed.return_value = False
            backend.detached.return_value = False
            backend.sweep.return_value = 0
            backend.desired.return_value = dict(mode="linked",ticket=TOKEN,slot=SLOT)
            broker = Broker(backend, state)
            broker.step(NOW)
            broker.step(NOW+20)
            self.assertEqual(backend.issue.call_count,1)
            broker.step(NOW+8*3600)
            self.assertEqual(backend.issue.call_count,2)
            backend.detached.return_value = True
            broker = Broker(backend,state)
            broker.step(NOW+8*3600+1)
            backend.revoke.assert_called_once()
            self.assertIsNone(json.loads(state.read_bytes()))
            backend.closed.return_value = True
            broker.step(NOW+8*3600+10)
            self.assertEqual(backend.issue.call_count,2)


class TestSort(unittest.TestCase):
    def setUp(self):
        self.provider = MagicMock()
        self.provider.ready.return_value = True
        self.provider.return_value = {0: dict(topic="Reading",line=0,confidence=92,via="claude")}
        self.sorter = Sorter(":memory:",self.provider)
        self.addCleanup(self.sorter.db.close)

    def test_strong_matches_and_sensitive_material_stay_out_of_model(self):
        examples = [
            ("Train to the airport boarding pass gate arrival", "Travel"),
            ("Coffee shop subtotal tax invoice receipt", "Receipts"),
            ("Bistro table for two dinner", "Food"),
            ("Pull request GitHub build failed", "Code"),
            ("View cart select size add to bag", "Shopping"),
            ("Open the novel fiction and essays", "Reading"),
            ("Figma typography and color palette", "Design"),
        ]
        rows = [item(i, text) for i,(text,_) in enumerate(examples)]
        result = self.sorter.resolve(work(rows),NOW)
        self.assertEqual([r["topic"] for r in result["items"]],[t for _,t in examples])
        self.assertEqual(0,result["used"])
        private = item(1,"Your verification code should never be shared")
        self.assertFalse(classify(private)[1])
        private = item(1,"A quiet evening across the river")
        private["sensitive"] = True
        self.sorter.resolve(work([private]),NOW)
        self.provider.assert_not_called()

    def test_batch_cache_budget_and_expiry(self):
        text = "A quiet evening across the river"
        result = self.sorter.resolve(work([item(1,text),item(2,text)]),NOW)
        self.assertEqual(result["used"],1)
        self.assertEqual([r["topic"] for r in result["items"]],["Reading","Reading"])
        self.assertEqual(len(self.provider.call_args.args[0]),1)
        again = self.sorter.resolve(work([item(3,text)]),NOW+1)
        self.assertEqual(again["items"][0]["via"],"cache")
        self.assertNotIn(text,str(self.sorter.db.execute("SELECT * FROM labels").fetchall()))
        for i in range(8):
            self.sorter.resolve(work([item(i,text+str(i))]),NOW+5)
        self.assertEqual(self.provider.call_count,MAX_CLAUDE_CALLS)
        self.sorter.resolve(work([item(5,text)]),NOW+91*PERIOD)
        self.assertEqual(self.provider.call_count,MAX_CLAUDE_CALLS+1)

    def test_screen_controls_beat_artwork_avatars_and_old_people_hint(self):
        cases = [
            (["Up Next", "Play Next", "Queue", "Music"], "Music"),
            (["Now Playing", "Lyrics", "Up Next"], "Music"),
            (["Apple Music • Lyrics", "Verse"], "Music"),
            (["Listen again", "Albums for you", "Podcasts"], "Music"),
            (["Similar Artists", "Top Picks", "Radio"], "Music"),
            (["Post", "… Views", "Quotes", "Reply"], "Social"),
            (["Reposts • Likes • Bookmarks", "Views"], "Social"),
            (["Music video", "Watch later", "Up next"], "Media"),
            (["Continue watching", "Next episode", "Season …"], "Media"),
            (["WhatsApp", "Did you see the post with the song lyrics?", "Last seen"], "Conversations"),
            (["Send message", "Can you share lyrics from Apple Music?"], "Conversations"),
            (["Message", "Sent", "Reply to the post with the most views"], "Conversations"),
        ]
        rows = [item(i,"") | dict(lines=lines, labels=["portrait","people","person"], topic="People")
                for i,(lines,_) in enumerate(cases)]
        result = self.sorter.resolve(work(rows), NOW)
        self.assertEqual(result["version"], 1)
        self.assertEqual([r["topic"] for r in result["items"]], [topic for _,topic in cases])
        for row, source in zip(result["items"],rows):
            self.assertEqual(row["token"],source["token"])
            self.assertGreaterEqual(row["confidence"],75)
            self.assertEqual(row["via"],"rules")
            self.assertTrue(row["terms"])
            self.assertNotIn("people",row["terms"])
            if row["topic"] in ("Music","Social"):
                self.assertIn(row["topic"].lower(),row["terms"])
        self.provider.assert_not_called()

    def test_people_requires_visual_evidence_in_a_photo_or_video(self):
        proposal = json.dumps([dict(i=0,topic="People",line=0,confidence=99)])
        for kind in ("photo","video","screenshot"):
            for labels in (["portrait"],["people"],["person"],["profile","head"],["personal"],[]):
                with self.subTest(kind=kind,labels=labels):
                    row = item(1,"Personal portrait of family and friends") | dict(
                        kind=kind,topic="People",labels=labels)
                    expected = kind != "screenshot" and labels in (["portrait"],["people"],["person"])
                    self.assertEqual(classify(row)[0]["topic"] == "People",expected)
                    self.assertEqual(bool(choices(proposal,[model_input(row)])),expected)

    def test_single_mentions_do_not_establish_a_feed_or_player(self):
        for text in ("personal", "Profile Head", "Can you reply to my post?", "music",
                     "I love that album", "A playlist of songs", "Top picks", "Views",
                     "These song lyrics remind me of you", "Any similar artists?",
                     "Can you queue that song?", "I want to listen again to that album"):
            with self.subTest(text=text):
                row = item(1,text) | dict(topic="People",labels=["portrait","people"])
                self.assertEqual(classify(row)[0]["topic"],"Other")

    def test_model_and_cache_cannot_assign_people_to_screenshots(self):
        row = item(1,"A quiet evening across the river") | dict(topic="People",labels=["portrait"])
        bad = dict(topic="People",line=0,confidence=99,via="claude")
        self.provider.return_value = {0: bad}
        result = self.sorter.resolve(work([row]),NOW)
        self.assertEqual(result["used"],1)
        self.assertEqual(result["items"][0]["topic"],"Other")
        self.sorter.db.execute("UPDATE labels SET payload=?", (json.dumps(bad),))
        again = self.sorter.resolve(work([row]),NOW+1)
        self.assertEqual(again["items"][0]["topic"],"Other")
        self.assertNotIn("people",again["items"][0]["terms"])
        self.assertEqual(again["items"][0]["via"],"rules")

    def test_abstention_preserves_each_items_own_rules(self):
        text = "A quiet evening across the river"
        rows = [item(1,text) | dict(topic="Design"),item(2,text) | dict(topic="Reading")]
        self.provider.return_value = {}
        for offset in (0,1):
            result = self.sorter.resolve(work(rows),NOW+offset)
            self.assertEqual([r["topic"] for r in result["items"]],["Design","Reading"])
            self.assertEqual([r["token"] for r in result["items"]],[r["token"] for r in rows])
        self.provider.assert_called_once()

    def test_cache_separates_kinds_and_pairings_without_expanding_model_hints(self):
        row = item(1,"") | dict(lines=["A quiet evening across the river " + "x"*54]*7,
                                labels=["object"]*10)
        photo = row | dict(token=item(2,"")["token"],kind="photo")
        self.provider.return_value = {0: dict(topic="Social",line=0,confidence=90),
                                      1: dict(topic="Music",line=1,confidence=92)}
        first = self.sorter.resolve(work([row,photo]),NOW)
        self.assertEqual([r["topic"] for r in first["items"]],["Social","Music"])
        records = self.provider.call_args.args[0]
        self.assertEqual(records,[dict(kind=kind,lines=[row["lines"][0][:72]]*5,labels=["object"]*6)
                                  for kind in ("screenshot","photo")])
        again = self.sorter.resolve(work([photo,row]),NOW+1)
        self.assertEqual([r["topic"] for r in again["items"]],["Music","Social"])
        self.assertEqual(again["used"],0)
        another = self.sorter.resolve(work([row]) | dict(slot="b"*32),NOW+2)
        self.assertEqual(another["used"],1)
        with patch("sorter.CACHE_POLICY", 1):
            self.assertEqual(self.sorter.resolve(work([row]),NOW+3)["used"],1)
        self.assertNotIn(SLOT,str(self.sorter.db.execute("SELECT * FROM labels").fetchall()))

    def test_unknown_or_fabricated_model_fields_fail_closed(self):
        record = item(1,"A quiet evening across the river")
        for change in [dict(topic="invented"),dict(i=2),dict(line=7),dict(confidence=9),dict(line=True)]:
            row = dict(i=0,topic="Reading",line=0,confidence=94) | change
            self.assertEqual(choices(json.dumps([row]),[record]),{})
        for rows in ([],[record,record],[item(1,"a"*120)]):
            with self.assertRaises(ValueError):
                validate(work(rows))
        self.provider.side_effect = ValueError("unusable response")
        result = self.sorter.resolve(work([record]),NOW)
        self.assertEqual(result["items"][0]["via"],"rules")


if __name__ == "__main__":
    unittest.main()

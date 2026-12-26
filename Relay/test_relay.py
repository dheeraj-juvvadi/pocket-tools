"""Offline verification. No cloud credentials, network, or live model calls."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import MagicMock
from agent import Broker, BODY_LIMIT, PERIOD, parse, stale
from sorter import Sorter, classify, choices, MAX_CLAUDE_CALLS, validate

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

"""Synthetic messages. No connector access or cloud credentials are used in CI."""
import importlib.util
from datetime import datetime, timezone
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from agent import stale
from ready import MAX_CALLS, Rate, decrypt, encrypt, merge, settings
from ready_reader import TOOLS, question
from requests_index import confirmed, form_url, inspect_form, requirements

NOW = 1800000000
LINK = "https://forms.gle/AllNewRegistrations"
DIRECT = "https://docs.google.com/forms/d/e/ExampleRegistration/viewform"
QUOTE = "Fill the university registration form by 9 April."
REQUEST = dict(title="Student registration",sender="Design Club",quote=QUOTE,deadline="9 April",link=LINK)

class Page:
    def __init__(self, status, body=b"", location=""):
        self.status_code=status
        self.headers={"Content-Type":"text/html","Location":location}
        self.body=body
    def __enter__(self):return self
    def __exit__(self,*args):pass
    def iter_content(self,n):return [self.body]

class ReadyTests(unittest.TestCase):
    def test_private_sources_and_writes_are_never_admitted(self):
        self.assertEqual(5,len(TOOLS))
        self.assertTrue(all(t.split("__")[-1] in {"list_messages","get_thread","get_message","get_message_context","search_threads"} for t in TOOLS))
        self.assertNotIn("mcp__claude_ai_Gmail",question(NOW-60,NOW,["WhatsApp"]))
        self.assertNotIn("mcp__claude_ai_WhatsApp",question(NOW-60,NOW,["Gmail"]))
        self.assertFalse(settings(None))
        self.assertFalse(settings(b'{"enabled":false}'))
        value=dict(version=1,key="Q"*43,enabled=True,WhatsApp=True,Gmail=False,slot="a"*32)
        self.assertEqual(settings(json.dumps(value))[2],{"WhatsApp"})
        with self.assertRaises(ValueError):
            settings(json.dumps(value|dict(slot="../directory")))
        self.assertTrue(stale("ready/check",2,0))
        self.assertTrue(stale("ready/files",1048577,0))
        self.assertFalse(stale("ready/view",300,3600))

    def test_google_form_allowlist_strips_answers_and_rejects_foreign_redirects(self):
        self.assertEqual(DIRECT,form_url(DIRECT+"?usp=sharing&entry.321=Smith"))
        for bad in ("http://forms.gle/welcome1","https://forms.gle@elsewhere.com/welcome1",
                    LINK+"/../download",DIRECT.replace("viewform","formResponse"),
                    DIRECT.replace("google.com","google.com.invalid"),"file:///private/key","https://127.0.0.1"):
            self.assertEqual("",form_url(bad))
        calls=[]
        def get(url,**kwargs):
            self.assertFalse(kwargs["allow_redirects"])
            calls.append(url)
            return Page(302,location="https://evil.invalid/please-login")
        self.assertEqual(("unavailable",""),inspect_form(LINK,get))
        self.assertEqual([LINK],calls)
        self.assertEqual(("signIn",""),inspect_form(LINK,lambda *a,**k:Page(302,location="https://accounts.google.com/Login")))
        self.assertEqual(("closed",""),inspect_form(LINK,lambda *a,**k:Page(200,b"No longer accepting responses")))
        self.assertEqual(("unavailable",""),inspect_form(LINK,lambda *a,**k:Page(200,b"x"*1500001)))

    def test_visible_fields_only_and_one_request_across_sources(self):
        html=b"""<html><script>Upload a passport copy.</script><body>
        <h1>Workshop application</h1><p>Passport size photo (JPG, max 200 KB)</p>
        <div>Resume PDF under 2 MB</div></body></html>"""
        def get(url,**kwargs):
            return Page(301,location=DIRECT+"?usp=sharing") if url==LINK else Page(200,html)
        data = {k:["Design Club "+QUOTE+" "+LINK] for k in ("WhatsApp","Gmail")}
        self.assertEqual(1,len(confirmed([REQUEST|dict(source=k) for k in data],data,NOW,
                                         lambda url: inspect_form(url,get))))
        rows=confirmed([REQUEST|dict(source=k) for k in data],data,NOW,lambda url: inspect_form(url,get))
        self.assertEqual(set(rows[0]["sources"]),set(data))
        self.assertEqual(rows[0]["deadline"],"9 April")
        self.assertEqual(rows[0]["needs"],[dict(kind="photo",formats=["jpg"],maxBytes=200000),
                                           dict(kind="resume",formats=["pdf"],maxBytes=2000000)])
        self.assertEqual([],confirmed([REQUEST|dict(source="WhatsApp")],data,NOW,lambda url:("closed","")))

    def test_promised_certificate_in_description_is_not_an_upload_field(self):
        markup=b"""<div>You will receive an internship certificate on completion.</div>
        <div role="list"><div role="listitem"><div role="heading" aria-level="3">Name</div></div>
        <div role="listitem"><div>Attach a passport size photo (JPEG, max 90 KB)</div></div></div>"""
        state,questions=inspect_form(DIRECT,lambda *a,**k:Page(200,markup))
        self.assertEqual(state,"checked")
        self.assertEqual(requirements(questions),[dict(kind="photo",maxBytes=90000,formats=["jpg"])])
        self.assertEqual([],requirements("You will receive an internship certificate."))
        self.assertEqual([],requirements("A completion certificate will be provided."))

    def test_untrusted_output_cannot_invent_a_quote_link_or_file(self):
        rows=[REQUEST|dict(source="Gmail",quote="Please send a passport copy.")]
        self.assertEqual([],confirmed(rows,{"Gmail":[QUOTE+" "+LINK]},NOW))
        def reject(*args):raise AssertionError("Unverified link fetched")
        self.assertEqual([],confirmed([REQUEST|dict(source="Gmail")],{"Gmail":[QUOTE]},NOW,reject))
        unrelated=json.dumps({"messages":[{"body":QUOTE},{"body":LINK}]})
        self.assertEqual([],confirmed([REQUEST|dict(source="Gmail")],{"Gmail":[unrelated]},NOW,reject))
        quote="Please attach your CV in PDF and passport size photo in JPEG below 100 KB."
        rows=[REQUEST|dict(source="WhatsApp",quote=quote,deadline="Tomorrow")]
        result=confirmed(rows,{"WhatsApp":[quote]},NOW,reject)[0]
        self.assertFalse(result["form"] or result["deadline"])
        self.assertEqual(result["sender"],"WhatsApp")
        self.assertEqual(set(x["kind"] for x in result["needs"]),{"resume","photo"})
        self.assertEqual([],confirmed([REQUEST|dict(source="Gmail",quote="Upload your OTP using the form")],
                                      {"Gmail":["Upload your OTP using the form "+LINK]},NOW,reject))
        self.assertEqual(requirements("Please upload a passport copy")[0]["kind"],"identity")
        self.assertEqual(requirements("Please upload passport photo")[0]["kind"],"photo")

    def test_budget_survives_restart_and_expired_cards_are_dropped(self):
        with tempfile.TemporaryDirectory() as work:
            path=Path(work)/"rate.json"
            for t in range(MAX_CALLS):
                rate=Rate(path)
                now=NOW+t*900
                self.assertTrue(rate.eligible(now,now-60,True))
                rate.charge(now)
                self.assertFalse(rate.eligible(now+1,now-60,True))
            self.assertFalse(Rate(path).eligible(NOW+10000,0,True))
            self.assertTrue(Rate(path).eligible(NOW+90000,0,False))
        old=[dict(id="x",sources=["Gmail"],found=NOW-15*86400),dict(id="y",sources=["WhatsApp"],found=NOW-10)]
        self.assertEqual([],merge(old,[],NOW,{"Gmail"}))
        self.assertEqual([old[1]],merge(old,[],NOW,{"WhatsApp","Gmail"}))

    @unittest.skipUnless(importlib.util.find_spec("cryptography"), "Azure runtime only")
    def test_encrypted_feed_is_authenticated(self):
        key="a"*43
        payload=dict(version=1,items=[dict(quote=QUOTE)])
        sealed=encrypt(key,payload)
        self.assertNotIn(QUOTE.encode(),sealed)
        self.assertEqual(payload,decrypt(key,sealed))
        self.assertEqual({},decrypt("b"*43,sealed))
        self.assertEqual({},decrypt(key,sealed[:-1]))
        self.assertNotEqual(sealed,encrypt(key,payload))

    def test_format_prefix_negation_and_size_intervals(self):
        self.assertEqual(requirements("Upload a passport size photo under 25 KB and a PDF résumé by Monday."),[
            dict(kind="photo",formats=[],maxBytes=25000),dict(kind="resume",formats=["pdf"],maxBytes=0)])
        for text in ["Do not upload a passport photo or a PDF resume.", "Your signature is not required.",
                     "Don't attach a mark sheet.", "A passport copy is optional.", "No need to send a CV."]:
            self.assertEqual([],requirements(text),text)
        self.assertEqual(["resume"],[n["kind"] for n in requirements("No passport copy, but please attach a PDF CV.")])
        for text,limit in [("10 KB - 50 KB",50000),("10–50 KB",50000),("between 20 KB and 100 KB",100000),
                           ("minimum 10 KB, maximum 1.5 MB",1500000),("at least 90 KB",0),("from 10 KB to 2 MB",2000000)]:
            self.assertEqual(limit,requirements("JPEG passport photo "+text)[0]["maxBytes"],text)

    def test_date_requires_evidence_and_provider_time_in_india(self):
        from requests_index import due_date
        self.assertEqual("2026-12-28",due_date("Monday, 28 December 2026"))
        self.assertEqual("2026-12-28",due_date("Dec 28, 2026"))
        for ambiguous in ["03/04/2026","31 February 2026","Monday","tomorrow","28 December",
                          "Sunday, 28 December 2026","28 December 2026 or 29 December 2026"]:
            self.assertEqual("",due_date(ambiguous),ambiguous)
        now=int(datetime(2026,12,26,21,tzinfo=timezone.utc).timestamp())
        quote="Please attach a PDF CV by tomorrow."
        row=dict(source="WhatsApp",quote=quote,deadline="tomorrow",dueDate="2099-01-01")
        stamp="2026-12-26T20:00:00Z"  # 01:30 in India on the 27th
        def date(messages):
            return confirmed([row],{"WhatsApp":[json.dumps(messages)]},now)[0]["dueDate"]
        self.assertEqual("2026-12-28",date([dict(body=quote,timestamp=stamp)]))
        self.assertEqual("",date([dict(body=quote),dict(body="Unrelated",timestamp=stamp)]))
        self.assertEqual("",date([dict(body=quote,timestamp="2026-12-26T20:00:00")]))

    def test_album_subjects_and_layout_are_evidence_bound(self):
        from requests_index import collections
        from ready import merge_collections, rearrange, schedule_context
        from ready_reader import MODEL
        self.assertEqual(MODEL,"claude-sonnet-5-6")
        quote="Can we pick photos for the Coorg trip this weekend?"
        row=dict(source="WhatsApp",quote=quote,title="Coorg trip",keywords=["Coorg","invented","trip"],layout="pair")
        data={"WhatsApp":[quote]}
        albums=collections([row,row],data,NOW)
        self.assertEqual(1,len(albums))
        self.assertEqual(["coorg"],albums[0]["keywords"])
        self.assertNotIn("quote",albums[0])
        for update in [dict(source="Gmail"),dict(keywords=["trip"]),dict(title="Another trip"),
                       dict(quote="A fake Coorg trip"),dict(keywords=[]),dict(title="https://evil.invalid")]:
            self.assertFalse(collections([row|update],data,NOW))
        self.assertFalse(merge_collections(albums,[],NOW,{"Gmail"}))
        self.assertFalse(merge_collections(albums,[],NOW+15*86400,{"WhatsApp"}))
        request="Please upload your CV."
        second="Please attach a passport photo."
        rows=[dict(source="Gmail",quote=q,title="Fabricated",primary="send",layout="form",focus=True)
              for q in [request,second]]
        cards=confirmed(rows,{"Gmail":[request,second]},NOW)
        self.assertEqual([True,False],[x["focus"] for x in cards])
        self.assertEqual(("Résumé","","quote"),tuple(cards[0][s] for s in ("title","primary","layout")))
        view=dict(items=cards,collections=albums)
        self.assertNotIn("quote",json.dumps(schedule_context(view)))
        rearrange(view,[dict(ref="R1",layout="files",primary="photo",title="fake",focus=True),
                        dict(ref="C0",layout="hero",keywords=["fake"]),dict(ref="R9"),dict(ref="R1")])
        self.assertEqual([second,request],[x["quote"] for x in view["items"]])
        self.assertEqual("photo",view["items"][0]["primary"])
        self.assertEqual("hero",view["collections"][0]["layout"])
        self.assertEqual(["coorg"],view["collections"][0]["keywords"])

    def test_five_hours_follows_the_last_check_across_midnight_and_restart(self):
        from ready import TTL, COOLDOWN
        self.assertEqual(TTL,18000)
        at=int(datetime(2026,12,31,15,12,18,tzinfo=timezone.utc).timestamp())
        with tempfile.TemporaryDirectory() as work:
            path=Path(work)/"budget.json"
            path.write_text(json.dumps([at-3000,at]))
            rate=Rate(path)
            rate.start(at+1800,at)
            self.assertEqual(at+TTL,rate.next_at)
            self.assertFalse(rate.due(at+TTL-1))
            self.assertTrue(rate.due(at+TTL))
            self.assertEqual(rate.skip(at+TTL-1,at,True),"upcoming")
            rate.charge(at+3600)
            restarted=Rate(path)
            restarted.start(at+4000,at+3600)
            self.assertEqual(at+TTL,restarted.next_at)
            for k in range(1,26):
                rate=Rate(path)
                due=at+TTL*k
                self.assertFalse(rate.due(due-1))
                self.assertTrue(rate.due(due))
                rate.charge(due+11,scheduled=True)
                self.assertEqual(rate.next_at,due+TTL)
                self.assertFalse(Rate(path).due(due+12))
                self.assertEqual(rate.skip(due+11,0,True),"cooldown")
                self.assertTrue(rate.eligible(due+11+COOLDOWN,0,True))

    def test_no_catch_up_burst_and_manual_budget_cannot_block_the_clock(self):
        from ready import TTL
        with tempfile.TemporaryDirectory() as work:
            path=Path(work)/"budget.json"
            r=Rate(path)
            r.start(NOW)
            self.assertTrue(r.due(NOW))
            r.charge(NOW,scheduled=True)
            for i in range(MAX_CALLS):
                r.charge(NOW+(i+1)*900)
            self.assertEqual(r.skip(NOW+TTL,0,True),"budget")
            self.assertTrue(r.due(NOW+TTL))
            late=NOW+5*TTL+63
            r.charge(late,scheduled=True)
            self.assertEqual(Rate(path).next_at,NOW+6*TTL)
            self.assertFalse(r.due(late+59))
            r.charge(NOW+7*TTL-60,scheduled=True)
            self.assertEqual(Rate(path).next_at,NOW+8*TTL)

    def test_owner_and_two_clients_share_one_clock_and_one_answer(self):
        import ready
        from unittest.mock import Mock
        from ready import FEED, PULSE, TTL, CONFIG
        owner=Mock()
        desk,box=owner.desk,owner.session.return_value
        slot="2"*32
        owner.desired.return_value=dict(slot=slot,mode="linked")
        owner.closed.return_value=owner.detached.return_value=False
        config=json.dumps(dict(enabled=True,version=1,key="a"*43,slot=slot,Gmail=True,WhatsApp=True))
        initial=dict(version=1,updated=NOW,checked=NOW,items=[],connected=["Gmail","WhatsApp"],stale=False,parser=3)
        data={(desk,CONFIG):config,(desk,FEED):json.dumps(initial).encode()}
        def read(channel,name,limit): return data.get((channel,name))
        def put(channel):
            def write(name,body,overwrite):data[(channel,name)]=body
            return write
        owner.delete.side_effect=lambda channel,name:data.pop((channel,name),None)
        desk.upload_blob.side_effect=put(desk)
        box.upload_blob.side_effect=put(box)
        with tempfile.TemporaryDirectory() as work, patch("ready.read",side_effect=read), \
                patch("ready.encrypt",side_effect=lambda k,v,*_:json.dumps(v).encode()), \
                patch("ready.decrypt",side_effect=lambda k,v:json.loads(v)), \
                patch("ready.time.time",return_value=NOW+60) as clock, \
                patch("ready.Rate",side_effect=lambda _:Rate(Path(work)/"budget.json")):
            reader=Mock(return_value=([],{"Gmail":["no matches"],"WhatsApp":["no matches"]}))
            worker=ready.Ready(owner,reader)
            worker.run()
            reader.assert_not_called()
            self.assertEqual(json.loads(data[desk,FEED])["nextCheck"],NOW+TTL)
            self.assertEqual(data[desk,FEED],data[box,FEED])
            for channel in [desk,box]:data[channel,PULSE]=b"\2"
            clock.return_value=NOW+1800
            worker.run()
            self.assertEqual(reader.call_count,1)
            self.assertEqual(json.loads(data[box,FEED])["nextCheck"],NOW+TTL)
            for channel in [desk,box]:data[channel,PULSE]=b"\2"
            clock.return_value=NOW+TTL+5
            worker.run()
            self.assertEqual(reader.call_count,2)
            self.assertEqual(json.loads(data[desk,FEED])["nextCheck"],NOW+2*TTL)
            self.assertEqual(data[desk,FEED],data[box,FEED])
            clock.return_value+=60
            worker=ready.Ready(owner,reader)
            worker.run()
            self.assertEqual(reader.call_count,2)
            # A scheduled pass runs without a pulse, even with both clients shut.
            clock.return_value=NOW+2*TTL+1
            reader.side_effect=ValueError("no connectors")
            worker.run()
            self.assertEqual(reader.call_count,3)
            failed=json.loads(data[box,FEED])
            self.assertTrue(failed["stale"])
            self.assertEqual(failed["updated"],NOW+TTL+5)
            self.assertEqual(failed["nextCheck"],NOW+3*TTL)
            clock.return_value+=60
            worker.run()
            self.assertEqual(reader.call_count,3)
            data[desk,CONFIG]=json.dumps({"enabled":False})
            clock.return_value=NOW+3*TTL+20
            worker.run()
            self.assertEqual(reader.call_count,3)

    @unittest.skipUnless(importlib.util.find_spec("cryptography"), "Azure runtime only")
    def test_delivery_retries_survive_restart_without_rescanning_or_crossing_scopes(self):
        import ready
        from unittest.mock import Mock
        for outage in ("owner", "phone", "settings", "rekey", "disabled", "unpair", "sources", "damaged"):
            with self.subTest(outage=outage), tempfile.TemporaryDirectory() as work:
                host=Mock()
                desk,box=host.desk,host.session.return_value
                config=dict(enabled=True,version=1,key="a"*43,slot="b"*32,Gmail=True)
                host.desired.return_value=dict(slot=config["slot"],mode="linked")
                host.closed.return_value=host.detached.return_value=False
                store={}
                online=False
                def get(channel,name,limit):
                    if name==ready.CONFIG:
                        if outage=="settings" and not online and store.get("preparing"):
                            raise OSError("Cannot recheck settings")
                        return json.dumps(config)
                    return store.get((channel,name))
                def put(channel):
                    def publish(name,data,overwrite):
                        if name==ready.ACTIVITY:
                            event=decrypt(config["key"],data,ready.ACTIVITY_BINDING)
                            if event.get("phase")=="preparing":store["preparing"]=True
                        if name==ready.FEED and not online and channel is (box if outage=="phone" else desk):
                            raise OSError("Service unavailable")
                        store[channel,name]=data
                    return publish
                desk.upload_blob.side_effect=put(desk)
                box.upload_blob.side_effect=put(box)
                quote="Please upload your CV for the workshop."
                reader=Mock(return_value=([dict(source="Gmail",quote=quote)],{"Gmail":[quote]}))
                path=Path(work)/"budget.json"
                with patch("ready.read",side_effect=get),patch("ready.time.time",return_value=NOW) as clock, \
                        patch("ready.Rate",side_effect=lambda _:Rate(path)):
                    with self.assertRaises(OSError):
                        ready.Ready(host,reader).run()
                    self.assertEqual(reader.call_count,1)
                    self.assertEqual(Rate(path).next_at,NOW+ready.TTL)
                    for file in Path(work).iterdir():
                        self.assertNotIn(quote.encode(),file.read_bytes())
                        self.assertNotIn(config["key"].encode(),file.read_bytes())
                    if outage=="rekey":config["key"]="c"*43
                    if outage=="disabled":config["enabled"]=False
                    if outage=="unpair":config["slot"]=""
                    if outage=="sources":config.update(Gmail=False,WhatsApp=True)
                    if outage=="damaged":path.with_suffix(".pending").write_bytes(b"broken")
                    online=True
                    clock.return_value+=65
                    restored=ready.Ready(host,reader)
                    restored.run()
                    clock.return_value+=65
                    restored.run()
                    self.assertEqual(reader.call_count,1)
                    self.assertEqual(list(Path(work).iterdir()),[path])
                    if outage in {"rekey","disabled","unpair","sources","damaged"}:
                        self.assertNotIn((box,ready.FEED),store)
                        self.assertNotIn((desk,ready.FEED),store)
                    else:
                        for target in (desk,box):
                            view=decrypt(config["key"],store[target,ready.FEED])
                            self.assertEqual(view["items"][0]["quote"],quote)
                            self.assertEqual(view["nextCheck"],NOW+ready.TTL)

    def test_worker_hands_off_only_phases_and_skips_without_recharging(self):
        import ready
        from unittest.mock import Mock
        at=int(datetime(2026,12,26,1,30,tzinfo=timezone.utc).timestamp())
        owner=Mock()
        desk,box=owner.desk,owner.session.return_value
        slot="1"*32
        owner.desired.return_value=dict(slot=slot,mode="linked")
        owner.closed.return_value=owner.detached.return_value=False
        config=json.dumps(dict(enabled=True,version=1,key="a"*43,slot=slot,Gmail=True))
        def read(channel,name,limit):
            if name==ready.CONFIG:return config
            if name==ready.PULSE and channel is desk and clock.return_value>at:return b"\2"
        def seal(key,value,binding=ready.BINDING):
            return json.dumps(value).encode()
        with tempfile.TemporaryDirectory() as work, patch("ready.read",side_effect=read), \
                patch("ready.encrypt",side_effect=seal),patch("ready.decrypt",return_value={}), \
                patch("ready.time.time",return_value=at) as clock,patch("ready.Rate",return_value=Rate(Path(work)/"rate.json")):
            reader=Mock(return_value=([],{"Gmail":["No matching messages"]}))
            worker=ready.Ready(owner,reader)
            worker.run()
            self.assertEqual(1,reader.call_count)
            for channel in [desk,box]:
                phases=[json.loads(call.args[1]) for call in channel.upload_blob.call_args_list if call.args[0]==ready.ACTIVITY]
                self.assertEqual(["connecting","review","preparing"],[p["phase"] for p in phases])
                self.assertTrue(all(set(p)=={"version","phase","at"} and len(json.dumps(p))<1024 for p in phases))
                owner.delete.assert_any_call(channel,ready.ACTIVITY)
            clock.return_value+=30
            worker.run()
            self.assertEqual(1,reader.call_count)
            final=[json.loads(call.args[1]) for call in desk.upload_blob.call_args_list if call.args[0]==ready.ACTIVITY]
            self.assertEqual("cooldown",final[-1]["phase"])

    def test_stream_phases_only_come_from_authorized_tool_events(self):
        from ready_reader import Stream,GM
        from unittest.mock import Mock
        text="Photos from the Coorg trip"
        suggestion=dict(source="Gmail",title="Coorg trip",quote=text,keywords=["coorg"],layout="grid")
        def event(role,**row):
            return dict(type=role,message=dict(content=[row]))
        use=event("assistant",type="tool_use",id="1",name=GM+"search_threads")
        result=event("user",type="tool_result",tool_use_id="1",content=text)
        finish=dict(type="result",modelUsage={"claude-sonnet-5-6":{"inputTokens":16}},result=json.dumps(dict(items=[],collections=[suggestion],
                    arrange=[dict(ref="R0",layout="quote")],phase="imaginary")))
        stream=Stream.__new__(Stream)
        stream.send=Mock()
        stream.read=Mock(side_effect=[use,result,finish])
        phases,albums,arrange=[],[],[]
        rows,sources=stream.extract(NOW-60,NOW,{"Gmail"},phases.append,albums,[{"ref":"R0"}],arrange)
        self.assertEqual(([],{"Gmail":[text]}),(rows,sources))
        self.assertEqual(["gmail"],phases)
        self.assertEqual([suggestion],albums)
        self.assertEqual("R0",arrange[0]["ref"])
        stream.read=Mock(side_effect=[use,result,dict(finish,modelUsage={"unselected":{"inputTokens":12}})])
        with self.assertRaises(ValueError): stream.extract(NOW-60,NOW,{"Gmail"})
        stream.read=Mock(side_effect=[event("assistant",type="tool_use",id="2",name=GM+"send_message")])
        with self.assertRaises(ValueError):
            stream.extract(NOW-60,NOW,{"Gmail"},phases.append)
        self.assertEqual(["gmail"],phases)

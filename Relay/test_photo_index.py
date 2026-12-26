import base64
import datetime as dt
import importlib.util
import os
import sqlite3
import tempfile
import time
import types
import unittest
from pathlib import Path
from unittest import mock

from agent import stale
from photo_index import (Archive, IST, PhotoWorker, VIDEO, day_term, expand, forms, month_term, near, seal, terms,
                         understand, unseal)

LOCKED=unittest.skipUnless(importlib.util.find_spec("cryptography"),"Requires worker dependencies")
CLOUD=unittest.skipUnless(importlib.util.find_spec("azure") and importlib.util.find_spec("azure.core"),"Requires Azure core")
NOW=int(dt.datetime(2026,3,18,12,tzinfo=IST).timestamp())  # a Wednesday


def ident(n):
    return "item"+str(n).zfill(39)


def stamp(*when):
    return int(dt.datetime(*when,tzinfo=IST).timestamp()*1000)


class IndexTests(unittest.TestCase):
    def test_mailbox_bounds(self):
        self.assertFalse(stale("photo/query",120,2))
        self.assertTrue(stale("photo/query",5000,2))
        self.assertTrue(stale("photo/answer",65,900))
        self.assertTrue(stale("ready/activity",1500,1))
        self.assertTrue(stale("photo/query/other",33,1))
        self.assertEqual(["cafe","kissa"],terms("Show me a Café, KISSA"))
        self.assertIn("beach",expand({"beach":"coast seaside"})["coast"])

    @unittest.skipUnless(importlib.util.find_spec("cryptography"), "Requires worker dependencies")
    def test_real_envelope_revisions_search_ranking_and_revoke(self):
        with tempfile.TemporaryDirectory() as path:
            target=Path(path)/"search.sqlite"
            key=os.urandom(32)
            a=Archive(target,key,{"beach":"coast sand","airplane":"flight plane"})
            self.addCleanup(a.db.close)
            value=dict(kind="photo",name="DSC034.jpg",date=1778000000000,id="P"*43,words="beach ocean sunset")
            other=dict(kind="video",name="Movie.mp4",date=1778000000000,id="V"*43,words="sunset airplane")
            msg=dict(source="mac",revision=1,items=[value,other])
            blob=seal(key,"photo/1/batch",msg)
            self.assertNotIn(b"sunset",blob)
            with self.assertRaises(Exception):unseal(key,"other",blob)
            self.assertEqual(a.add(unseal(key,"photo/1/batch",blob)),2)
            self.assertEqual(a.add(msg),2)
            self.assertNotIn(b"DSC034",target.read_bytes())
            self.assertNotIn(b"airplane",target.read_bytes())
            self.assertEqual(a.search("mac","the sunset at the coast")[0],["P"*43,"V"*43])
            self.assertEqual(a.search("mac","plane")[0],["V"*43])
            self.assertEqual(a.search("b"*32,"plane")[0],[])
            self.assertEqual(a.add(dict(msg,source="b"*32)),2)
            a.erase_source("b"*32)
            self.assertEqual(a.search("b"*32,"plane")[0],[])
            self.assertEqual(a.add(dict(msg,revision=2,items=[dict(id="V"*43,gone=True)])),1)
            a.add(msg)
            self.assertEqual(a.search("mac","plane")[0],[])
            self.assertEqual(a.search("mac","shore",True,lambda text:["beach"])[2],"sonnet")
            ids,_,via=a.search("mac","shore",True,lambda text:self.fail("already cached"))
            self.assertEqual(via,"cache")
            self.assertEqual(ids,["P"*43])
            with self.assertRaises(ValueError):
                a.add(dict(msg,revision=3,items=[dict(value,words="test"),dict(other,name="../name")]))
            self.assertEqual(a.search("mac","test")[0],[])


class IntentTests(unittest.TestCase):
    def test_dates_kind_shape_and_order(self):
        plan=understand("latest videos of the beach from march 2024",NOW)
        self.assertEqual((plan.clues,plan.order),(["beach"],"new"))
        self.assertEqual(plan.limits,[[month_term(2024,3)],[VIDEO]])
        self.assertEqual(understand("cake 12th march 2024",NOW).limits,[[day_term(dt.date(2024,3,12))]])
        self.assertEqual(understand("cake 2024-03-12",NOW),understand("cake 12/03/2024",NOW))
        self.assertEqual(understand("dog yesterday",NOW).limits,[[day_term(dt.date(2026,3,17))]])
        self.assertEqual(understand("dog last month",NOW).limits,[[month_term(2026,2)]])
        self.assertEqual(understand("dog 3 months ago",NOW).limits,[[month_term(2025,12)]])
        self.assertIn(month_term(2024,1),understand("snow winter 2023",NOW).limits[0])
        self.assertEqual(understand("vertical poster",NOW).limits,[["\1stall","vertical"]])

    def test_ordinary_words_are_not_dates(self):
        for query in ("sun over sea","may flowers","mar design","hair clip"):
            self.assertEqual(understand(query,NOW).limits,[],query)
        self.assertEqual(understand("sun over sea",NOW).clues,["sun","over","sea"])
        for strange in ("31 february 2024","99/99/2024","\1video","...","9999","0 days ago"):
            understand(strange,NOW)

    def test_spelling(self):
        self.assertTrue(near("sunet","sunset") and near("sunste","sunset") and near("sunsat","sunset"))
        self.assertFalse(near("sunset","sunset") or near("sun","sunset") or near("cat","dog"))
        self.assertIn("beach",forms("beaches"))
        self.assertIn("party",forms("parties"))
        self.assertEqual(forms("dress"),[])


@LOCKED
class RankingTests(unittest.TestCase):
    def setUp(self):
        folder=tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path=Path(folder.name)/"search.sqlite"
        self.key=os.urandom(32)
        self.archive=self.open()
        self.revision=0

    def open(self):
        a=Archive(self.path,self.key,{"beach":"coast seaside","dog":"puppy canine","car":"automobile"})
        self.addCleanup(a.db.close)
        return a

    def add(self,*rows,source="mac"):
        self.revision+=1
        items=[dict(id=ident(n),kind=k,date=d,name=name,words=w) for n,k,d,name,w in rows]
        return self.archive.add(dict(source=source,revision=self.revision,items=items))

    def gone(self,n):
        self.revision+=1
        self.archive.add(dict(source="mac",revision=self.revision,items=[dict(id=ident(n),gone=True)]))

    def find(self,query,source="mac",**kw):
        kw.setdefault("now",NOW)
        return [int(i[4:]) for i in self.archive.search(source,query,**kw)[0]]

    def note(self,n,tags,digest="D",shape="wide",score=2):
        return [ident(n),digest*43,shape,score,tags]

    def test_removed_spelling_hints_are_source_scoped_and_survive_reopen(self):
        self.add((18,"video",NOW,"violin.mp4","seashell sunset"),
                 (19,"photo",NOW,"sky.jpg","sunset"))
        self.add((18,"video",NOW,"violin.mp4","seashell"),source="c"*32)
        second=self.open()
        self.assertIn("seashell",second.words["mac"])
        self.gone(18)
        second.recall()
        for index in (self.archive,second,self.open()):
            self.assertIn("sunset",index.words["mac"])
            self.assertNotIn("seashell",index.words["mac"])
            self.assertNotIn("violin",index.words["mac"])
            self.assertIn("seashell",index.words["c"*32])
            self.assertEqual(index.spellings("mac","seashel"),([],[]))
        self.add((18,"video",NOW,"violin.mp4","seashell"))
        self.assertIn("seashell",self.archive.words["mac"])

    def test_existing_unreferenced_words_pruned_and_live_tags_preserved(self):
        self.add((3,"photo",NOW,"evergreen.jpg","orchid"))
        with self.archive.db:
            self.archive.learn("mac",["discardedhint"])
            self.archive.db.execute("DELETE FROM progress WHERE name='dictionary-clean'")
        self.archive.recall()
        self.assertIn("discardedhint",self.archive.words["mac"])
        second=self.open()
        self.assertNotIn("discardedhint",second.words["mac"])
        self.assertIn("orchid",second.words["mac"])
        second.annotate([self.note(3,"traceword")])
        self.assertIn("traceword",second.words["mac"])
        second.annotate([self.note(3,"orange roses")])
        self.assertIn("roses",second.words["mac"])
        self.assertNotIn("traceword",second.words["mac"])
        second.annotate([self.note(3,"orchid chrome blue"),self.note(3,"tulip tree green yellow")])
        self.assertNotIn("chrome",second.words["mac"])
        self.assertIn("tulip",second.words["mac"])

    def test_every_clue_beats_repeated_single_clues(self):
        self.add(*[(n,"photo",stamp(2025,1,1),"red.jpg","red dress wall paint") for n in range(1,60)],
                 (90,"photo",stamp(2019,1,1),"a.jpg","automobile red road"),(91,"photo",stamp(2019,1,1),"b.jpg","car blue"))
        found=self.find("red car")
        self.assertEqual(found[0],90)
        self.assertGreater(len(found),50)

    def test_dates_use_india_time_and_do_not_flood(self):
        # 19:00 UTC on 31 December is already the new year in India.
        self.add((1,"photo",int(dt.datetime(2023,12,31,19,tzinfo=dt.timezone.utc).timestamp()*1000),"a.jpg","cake"),
                 (2,"photo",stamp(2023,12,31,20),"b.jpg","cake"),(3,"photo",stamp(2024,1,5),"c.jpg","road"),
                 (4,"video",stamp(2022,5,5),"d.mp4","cake"),(5,"photo",0,"e.jpg","cake"))
        self.assertEqual(self.find("cake 2024")[0],1)
        self.assertNotIn(3,self.find("cake 2024"))
        self.assertEqual(self.find("cake video")[0],4)
        self.assertEqual(self.find("1 january 2024"),[1])
        self.assertEqual(self.find("videos"),[4])
        self.assertEqual(self.find("photos from 2024"),[3,1])
        self.assertEqual(self.find("oldest cake")[:2],[5,4])
        self.assertEqual(self.find("cake 1970"),[1,2,4,5])

    def test_typos_prefixes_and_plurals(self):
        self.add((1,"photo",stamp(2024,1,1),"a.jpg","sunset temple"),(2,"photo",stamp(2024,1,1),"b.jpg","dogs garden"))
        for query in ("sunste","sunest","sunse","templ","temples"):self.assertEqual(self.find(query),[1],query)
        self.assertEqual(self.find("dog"),[2])
        self.assertEqual(self.archive.search("mac","sunste",now=NOW)[1],["sunset"])
        self.archive=self.open()
        self.assertEqual(self.find("sunste"),[1])
        self.assertEqual(self.find("sunste",source="b"*32),[])

    def test_annotations_survive_updates_and_share_a_digest(self):
        self.add((1,"photo",stamp(2024,1,1),"a.jpg","road"),(2,"photo",stamp(2024,1,1),"b.jpg",""))
        self.assertEqual(self.archive.annotate([self.note(1,"kite sky"),self.note(2,"kite sky"),self.note(3,"kite sky")]),3)
        self.assertEqual(self.archive.db.execute("SELECT count(*) FROM visuals").fetchone()[0],1)
        self.assertEqual(sorted(self.find("kite")),[1,2])
        # The result came first. Its item picks it up on arrival.
        self.add((3,"video",stamp(2024,1,1),"c.mp4","late"),(1,"photo",stamp(2025,6,1),"renamed.jpg","street"))
        self.assertEqual(sorted(self.find("kite")),[1,2,3])
        self.assertEqual(self.find("road"),[])
        self.assertEqual(self.find("street kite june 2025")[0],1)
        # A richer description reaches every copy. A poorer replay changes nothing.
        self.archive.annotate([self.note(1,"kite sky orange festival",score=3)])
        self.assertEqual(sorted(self.find("festival")),[1,2,3])
        before=list(self.archive.db.iterdump())
        self.archive.annotate([self.note(1,"kite sky")])
        self.archive.annotate([self.note(1,"kite sky orange festival",score=3)])
        self.assertEqual(before,list(self.archive.db.iterdump()))
        self.assertEqual(self.archive.looks("mac",[ident(1),ident(9)]),[["wide",3],None])

    def test_deleted_items_stay_deleted(self):
        self.add((1,"photo",stamp(2024,1,1),"a.jpg","road"),(2,"photo",stamp(2024,1,1),"b.jpg","road"))
        self.archive.annotate([self.note(1,"kite"),self.note(2,"kite")])
        self.gone(1)
        self.assertEqual(self.find("kite"),[2])
        self.assertEqual(self.archive.annotate([self.note(1,"kite sky orange")]),0)
        self.assertEqual(self.find("kite"),[2])
        self.gone(2)
        for table in ("visuals","postings"):
            self.assertEqual(self.archive.db.execute("SELECT count(*) FROM "+table).fetchone()[0],0)
        self.add((1,"photo",stamp(2024,1,1),"a.jpg","road"))
        self.assertEqual(self.find("road"),[1])

    def test_annotation_validation(self):
        self.add((1,"photo",stamp(2024,1,1),"a.jpg","road"))
        good=self.note(1,"kite")
        for bad in ([],[good]*37,"x",None,[self.note(1,"kite",shape="round")],[self.note(1,"kite",score=True)],
                    [self.note(1,"kite",score=4)],[self.note(1,"k"*281)],[self.note(1," ! ")],[good[:4]],[["x"]+good[1:]]):
            with self.assertRaises(ValueError):self.archive.annotate(bad)
        self.assertEqual(self.archive.annotate([good,self.note(1,"",digest="E")]),1)

    def test_nothing_readable_at_rest(self):
        self.add((1,"photo",stamp(2024,1,1),"holiday.jpg","waterfall"))
        self.archive.annotate([self.note(1,"kingfisher branch")])
        self.archive.search("mac","mountain",True,lambda q:["everest"],now=NOW)
        raw=b"".join(f.read_bytes() for f in self.path.parent.iterdir())
        for word in (b"holiday",b"waterfall",b"kingfisher",b"mountain",b"everest",b"D"*43,b"wide"):self.assertNotIn(word,raw)
        self.assertEqual(len({len(b) for b, in self.archive.db.execute("SELECT body FROM vocabulary")}),1)

    def test_model_is_the_last_resort(self):
        self.add((1,"photo",stamp(2024,1,1),"a.jpg","sunset temple"),(2,"photo",stamp(2024,1,1),"b.jpg","lamp"))
        never=lambda q:self.fail("model used for "+q)
        for query in ("sunset temple","temples 2024","videos","last week"):
            self.assertEqual(self.archive.search("mac",query,True,never,now=NOW)[2],"index")
        asked=[]
        def hints(q):asked.append(q);return ["lamp"]
        ids,words,via=self.archive.search("mac","deepam brass 2024",True,hints,now=NOW)
        self.assertEqual((ids,words,via,asked),([ident(2)],["lamp"],"sonnet",["deepam brass"]))
        self.assertEqual(self.archive.search("mac","brass deepam yesterday",True,never,now=NOW+60)[2],"cache")

    def test_fruitless_and_failed_calls_are_not_repeated(self):
        never=lambda q:self.fail("repeated")
        def broken(q):raise OSError
        self.archive.search("mac","qwerty",True,lambda q:[],now=NOW)
        self.assertEqual(self.archive.search("mac","qwerty",True,never,now=NOW+3600)[2],"index")
        self.archive.search("mac","asdfgh",True,broken,now=NOW+100)
        self.assertEqual(self.archive.search("mac","asdfgh",True,never,now=NOW+600)[2],"index")
        self.assertEqual(self.archive.search("mac","asdfgh",True,lambda q:["x1"],now=NOW+1100)[2],"sonnet")
        with self.assertRaises(ValueError):self.archive.search("other","new words",True,never,now=NOW+5000)

    def test_upgrade_from_first_index(self):
        """The live database moves over in steps and answers throughout."""
        self.archive.db.close()
        self.path.unlink()
        db=sqlite3.connect(self.path)
        db.executescript("""CREATE TABLE items(row INTEGER PRIMARY KEY,owner TEXT,identifier TEXT,rev INTEGER,body BLOB,UNIQUE(owner,identifier));
            CREATE TABLE matches(term BLOB,row INTEGER,PRIMARY KEY(term,row)) WITHOUT ROWID;""")
        import hmac
        lookup=hmac.digest(self.key,b"photo/1/inverted-index","sha256")
        for n in range(1,2301):
            owner="b"*32 if n%10==0 else "mac"
            words="sunset beach" if n%2 else "temple"
            db.execute("INSERT INTO items VALUES(?,?,?,1,?)",(n,owner,ident(n),seal(self.key,"photo/1/record/"+owner+"/"+ident(n),
                       [ident(n),"photo",stamp(2024,1,1),"a.jpg",words])))
            db.executemany("INSERT INTO matches VALUES(?,?)",[(hmac.digest(lookup,w.encode(),"sha256")[:12],n) for w in words.split()])
        db.commit();db.close()
        self.archive=self.open()
        self.revision=5
        self.assertEqual(len(self.find("temple")),120)
        self.add((2300,"photo",stamp(2024,1,1),"z.jpg","lotus"))
        self.archive.annotate([self.note(2299,"kite")])
        self.gone(2297)
        with mock.patch("photo_index.time.monotonic",side_effect=[0,1,9]):self.assertFalse(self.archive.upgrade(5))
        self.assertEqual(self.archive.legacy(),1000)
        self.archive=self.open()
        self.assertEqual(self.find("lotus"),[2300])
        self.assertEqual(self.find("beach kite")[0],2299)
        self.assertEqual(len(self.find("beach")),120)
        self.assertTrue(self.archive.upgrade(60))
        self.assertIsNone(self.archive.legacy())
        count=lambda s,w:self.archive.frequency(s,w)
        self.assertEqual((count("mac","beach"),count("mac","kite"),count("b"*32,"temple"),count("b"*32,"beach")),(1149,1,230,0))
        self.archive.erase_source("b"*32)
        self.assertEqual(count("b"*32,"temple"),0)
        self.assertTrue(self.open().upgrade())


class Mailbox:
    """The few blob operations one search needs, with real ETag rules."""
    def __init__(self):self.files,self.version={},0
    def upload_blob(self,name,data,overwrite=False):
        self.version+=1
        self.files[name]=(data,self.version)
    def download_blob(self,name,offset=0,length=None):
        from azure.core.exceptions import ResourceNotFoundError
        if name not in self.files:raise ResourceNotFoundError()
        data,tag=self.files[name]
        return types.SimpleNamespace(readall=lambda:data[:length],properties=types.SimpleNamespace(etag=tag))
    def get_blob_client(self,name):
        from azure.core.exceptions import ResourceModifiedError
        def delete(etag,match_condition):
            if self.files[name][1]!=etag:raise ResourceModifiedError()
            del self.files[name]
        return types.SimpleNamespace(exists=lambda:name in self.files,delete_blob=delete)


@LOCKED
@CLOUD
class MailboxTests(unittest.TestCase):
    slot="c"*32

    def setUp(self):
        from ready import CONFIG
        import json
        self.key=os.urandom(32)
        self.box,desk=Mailbox(),Mailbox()
        token=base64.urlsafe_b64encode(self.key).decode().rstrip("=")
        desk.upload_blob(CONFIG,json.dumps(dict(enabled=True,version=1,key=token,slot=self.slot,Gmail=True)).encode())
        self.desired=dict(mode="linked",slot=self.slot)
        self.worker=PhotoWorker(types.SimpleNamespace(desk=desk,session=lambda s:self.box,closed=lambda s:False,
                                                      detached=lambda s:False,desired=lambda:self.desired))
        self.searches=[]
        def search(source,text,assist):self.searches.append(text);return [ident(1)],[],"index"
        self.worker.db=types.SimpleNamespace(search=search,looks=lambda s,ids:[["wide",2]])

    def ask(self,text="beach",when=None,number=1):
        job=dict(id=ident(number),text=text,mac=True,when=time.time() if when is None else when)
        self.box.upload_blob("photo/query",seal(self.key,"photo/1/query/"+self.slot,job))

    def test_answers_once(self):
        self.ask()
        self.assertTrue(self.worker.query(self.desired))
        self.assertFalse(self.worker.query(self.desired))
        body=unseal(self.key,"photo/1/answer/"+self.slot,self.box.files["photo/answer"][0])
        self.assertEqual((body["id"],body["matches"],body["looks"]),(ident(1),[ident(1)],[["wide",2]]))

    def test_bad_requests_do_not_block_the_next(self):
        for bad in (b"",b"junk"*20,b"x"*5000,seal(self.key,"photo/1/query/"+self.slot,["list"]),
                    seal(self.key,"photo/1/query/"+self.slot,dict(id=ident(1),text="beach",mac=True,when="now"))):
            self.box.upload_blob("photo/query",bad)
            self.assertFalse(self.worker.query(self.desired))
            self.assertEqual(self.box.files,{})
        self.ask(when=time.time()-900)
        self.assertFalse(self.worker.query(self.desired))
        self.assertEqual((self.box.files,self.searches),({},[]))

    def test_newer_search_wins(self):
        self.ask("first")
        def slow(source,text,assist):
            self.ask("second",number=2)
            return [ident(1)],[],"index"
        self.worker.db.search=slow
        self.assertTrue(self.worker.query(self.desired))
        self.assertEqual(set(self.box.files),{"photo/query"})


if __name__=="__main__":
    unittest.main()

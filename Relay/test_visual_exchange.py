"""Tests use synthetic identifiers and a memory-only private mailbox."""
from types import SimpleNamespace
import unittest
import hashlib
import base64
import importlib.util
import os

from photo_index import PhotoWorker,Archive,unseal,seal

@unittest.skipUnless(importlib.util.find_spec("cryptography"),"Requires worker dependencies")
class Exchange(unittest.TestCase):
    def test_publish_only_after_durable_acceptance(self):
        key=os.urandom(32)
        worker=PhotoWorker(SimpleNamespace(desk=self))
        worker.db=Archive(":memory:",key,{})
        self.addCleanup(worker.db.db.close)
        oid="s"*43
        worker.db.add(dict(revision=2,source="mac",items=[dict(id=oid,kind="photo",name="1.jpg",date=13000000000)]))
        obj=base64.urlsafe_b64encode(hashlib.sha256(b"87/0").digest()).decode().rstrip("=")
        payload=seal(key,"photo/1/results",dict(results=[[oid,"D"*43,"tall",3,"waterfall river"]]))
        disk={"photo/opus-stats":seal(key,"photo/1/stats",dict(end=87,offset=36)),
              "photo/opus-out/"+obj:payload[:-1]+bytes([payload[-1]^1])}
        def read(box,name,limit):return disk.get(name)
        self.upload_blob=lambda name,data,overwrite:disk.update({name:data})
        with self.assertRaises(Exception):worker.visuals(read)
        self.assertNotIn("photo/opus-applied",disk)
        disk["photo/opus-out/"+obj]=payload
        self.assertFalse(worker.visuals(read))
        self.assertEqual(worker.db.search("mac","waterfall")[0],[oid])
        self.assertFalse(worker.visuals(read))
        status=unseal(key,"photo/1/stats",disk["photo/opus-applied"])
        self.assertEqual((status["count"],status["offset"]),(1,36))

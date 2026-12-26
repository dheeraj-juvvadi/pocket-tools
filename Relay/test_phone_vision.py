"""The model stub receives decoded pixels only. No subscriptions or accounts used."""
import base64
import importlib.util
import io
import os
import unittest

from agent import stale
from phone_vision import ANSWER, QUERY, PhoneVision, decode_request
from photo_index import seal, unseal


@unittest.skipUnless(all(importlib.util.find_spec(name) for name in ("PIL","cryptography")),"worker dependencies")
class PhonePanels(unittest.TestCase):
    slot="2"*32
    job="x"*43
    now=1800000000
    token="n"*43

    def setUp(self):
        self.key=os.urandom(32)

    def jpeg(self,w,h):
        from PIL import Image
        f=io.BytesIO()
        Image.new("RGB",(w,h),"orange").save(f,"JPEG")
        return f.getvalue()

    def request(self,items):
        return seal(self.key,"vision/1/query/"+self.slot,{"id":self.job,"when":self.now,"items":items})

    def test_one_description_for_duplicates(self):
        source=self.jpeg(240,300)
        data=base64.b64encode(source).decode()
        body=self.request([[self.token,data],["m"*43,data]])
        job,previews=decode_request(self.key,self.slot,body,self.now)
        count=[]
        def model(image,n):
            self.assertNotIn(self.job.encode(),image)
            self.assertNotIn(source,image)
            self.assertEqual(n,1)
            count.append(n)
            return [(3,"warm orange")],{}
        engine=PhoneVision(None,":memory:",model)
        self.addCleanup(engine.db.close)
        packet=engine.generate(self.key,self.slot,job,previews,self.now)
        response=unseal(self.key,"vision/1/answer/"+self.slot,packet)
        self.assertEqual(response["id"],job)
        self.assertEqual(len(response["results"]),2)
        self.assertEqual(response["results"][0],[self.token,"tall",3,"warm orange"])
        self.assertEqual(packet,engine.generate(self.key,self.slot,job,previews,self.now+65))
        self.assertEqual(count,[1])
        self.assertIsNone(engine.generate(self.key,self.slot,"a"*43,previews,self.now+30))
        self.assertNotIn(b"warm orange",packet)

    def test_bounds_expiry_and_context(self):
        self.assertFalse(stale(QUERY,600000,86400))
        self.assertTrue(stale(QUERY,600001,0))
        self.assertTrue(stale(ANSWER,90,48*3600+1))
        self.assertFalse(stale(ANSWER,16384,10))
        item=[self.token,base64.b64encode(self.jpeg(120,80)).decode()]
        for rows in ([],[item,item],[item]*25,[[self.token,base64.b64encode(self.jpeg(321,5)).decode()]],
                     [["not-an-id",item[1]]],[[self.token,"not an image"]]):
            with self.assertRaises(ValueError):decode_request(self.key,self.slot,self.request(rows),self.now)
        with self.assertRaises(ValueError):decode_request(self.key,self.slot,self.request([item]),self.now+49*3600)
        with self.assertRaises(Exception):decode_request(self.key,"a"*32,self.request([item]),self.now)

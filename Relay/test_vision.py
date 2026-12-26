"""Offline checks of the annotation parser. No model, image or network is used."""
import importlib.util
import json
from types import SimpleNamespace
import unittest

if importlib.util.find_spec("cryptography"):
    from vision import SONNET, Quota, clean_rows, describe


@unittest.skipUnless(importlib.util.find_spec("cryptography"),"Requires worker dependencies")
class VisionTests(unittest.TestCase):
    def test_rows_are_ordered_clean_and_bounded(self):
        rows=clean_rows('Here: [[1,3,"Red kite, kite a@b.com 9876543210"],[2,0,"'+"longword "*3+'"]]',2)
        self.assertEqual(rows,[(3,"red kite"),(0,"longword")])
        long=" ".join("word"+"abcdefghij"[n%10]*(n%20+2) for n in range(60))
        self.assertLessEqual(len(clean_rows(json.dumps([[1,1,long]]),1)[0][1].encode()),280)
        for bad in ('[[2,1,"x y"]]','[[1,4,"kite"]]','[[1,true,"kite"]]','[[1,1,""]]','[]','none'):
            with self.assertRaises(ValueError):clean_rows(bad,1)

    def reply(self,content=(),code=0,**result):
        lines=[dict(type="assistant",message=dict(content=list(content))),
               dict(type="result",modelUsage={SONNET:dict(inputTokens=9,outputTokens=5)},result='[[1,2,"kite sky"]]')|result]
        return lambda *a,**k:SimpleNamespace(returncode=code,stderr="",stdout="\n".join(map(json.dumps,lines)))

    def test_reply_and_limits(self):
        rows,metrics=describe(b"x",1,self.reply())
        self.assertEqual((rows,metrics["outputTokens"],metrics["words"]),([(2,"kite sky")],5,2))
        with self.assertRaises(RuntimeError):describe(b"x",1,self.reply([dict(type="tool_use")]))
        with self.assertRaises(Quota):describe(b"x",1,self.reply(code=1,result="Usage limit reached"))


if __name__=="__main__":
    unittest.main()

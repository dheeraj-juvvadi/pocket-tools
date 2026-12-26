"""Model identity checks use synthetic CLI envelopes. These tests make no model calls."""
import json
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import model_policy
import photo_index
import ready_reader
import sorter
import vision


class ModelPolicyTests(unittest.TestCase):
    def setUp(self):
        self.usage = {"claude-sonnet-5-6":{"inputTokens":10, "outputTokens":8}}

    def test_unverified_and_mixed_replies_are_not_accepted(self):
        self.assertEqual(model_policy.SONNET,"claude-sonnet-5-6")
        self.assertEqual(ready_reader.MODEL,model_policy.SONNET)
        self.assertTrue(model_policy.sonnet_reply({"modelUsage":self.usage}))
        for usage in [None, {}, [], {"different":{"inputTokens":10}},
                      {model_policy.SONNET:None}, self.usage|{"different":{"inputTokens":1}}]:
            self.assertFalse(model_policy.sonnet_reply({"modelUsage":usage}))
        self.assertFalse(model_policy.sonnet_reply({"modelUsage":self.usage,"is_error":True}))

    def test_sorting_search_and_previews_pin_one_model_without_a_fallback(self):
        def verify(args):
            self.assertEqual(args[args.index("--model")+1],"claude-sonnet-5-6")
            self.assertNotIn("--fallback-model",args)
            self.assertEqual(args[args.index("--tools")+1],"")
            self.assertIn("--no-session-persistence",args)

        def runner(args,**kwargs):
            verify(args)
            output=json.dumps(dict(type="result",modelUsage=self.usage,result=result))
            if not kwargs.get("text"): output=output.encode()
            return SimpleNamespace(returncode=0,stdout=output,stderr="")

        with patch.object(sorter.subprocess,"run",side_effect=runner):
            result="[]"
            self.assertEqual(sorter.PersonalClaude()([]),{})
            result='["bicycle"]'
            self.assertEqual(photo_index.enrich("cycle"),["bicycle"])
            result='[[1,2,"red bicycle"]]'
            self.assertEqual(vision.describe(b"test",1,runner)[1]["model"],"claude-sonnet-5-6")
            self.usage["unexpected"]={"inputTokens":5}
            with self.assertRaises(RuntimeError): vision.describe(b"test",1,runner)
            result='["bicycle"]'
            self.assertEqual(photo_index.enrich("cycle"),[])
            result="[]"
            with self.assertRaises(ValueError): sorter.PersonalClaude()([])

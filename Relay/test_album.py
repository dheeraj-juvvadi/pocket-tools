"""Only temporary files and random stand-ins for ciphertext are used here."""
from datetime import datetime, timezone
from pathlib import Path
import os
import json
import tempfile
import unittest
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

from agent import stale
from album import MAX_TOTAL, staged_request, read_staged, Album, GIB, MAX_PACK, NoSpace, PreviewDisk, ident, split_batch

NOW = 1_800_000_000

def batch(*packs):
    return b"PKA1" + b"".join(len(p).to_bytes(4, "big")+p for p in packs)

def entry(name, size=1):
    return SimpleNamespace(name=name, size=size, last_modified=datetime.fromtimestamp(NOW, timezone.utc))


class TestAlbum(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name) / "sealed"
        self.disk = PreviewDisk(self.root, free=lambda: 10*GIB)
        self.pack = os.urandom(351)
        self.key = ident(self.pack)

    def test_ten_decimal_gb_includes_packs_and_headroom(self):
        self.assertEqual(MAX_TOTAL, 10_000_000_000)
        disk = PreviewDisk(self.root, free=lambda: 50*GIB, capacity=20*GIB)
        disk.used = MAX_TOTAL-4095
        with self.assertRaises(NoSpace):
            disk.accept(batch(self.pack))
        disk.used -= 1
        self.assertEqual(disk.accept(batch(self.pack)), 1)
        self.assertEqual(disk.used, MAX_TOTAL)
        with self.assertRaises(NoSpace):
            PreviewDisk(self.root, free=lambda: 5*GIB+512, reserve=0).check(1)

    def test_stage_is_pinned_read_only_and_hashed(self):
        try:
            import requests
        except ImportError:
            self.skipTest("requires relay dependencies")
        body = batch(self.pack, os.urandom(MAX_PACK))
        key = ident(body)
        grant = "sp=r&sr=s&spr=https&se=expiry&sig=test%2Fsignature"
        def marker(reader, target=key):
            return b"PKF1"+json.dumps(dict(id=target, reader=reader)).encode()
        self.assertEqual(staged_request(marker(grant)), (key, grant))
        for bad in (grant+"&sp=d", grant+"&comp=list", grant.replace("https","http"),
                    grant.replace("sr=s","sr=c"), grant.replace("sp=r","sp=rw"), grant+"#", {}):
            with self.assertRaises(ValueError):
                staged_request(marker(bad))
        with self.assertRaises(ValueError):
            staged_request(marker(grant, "../invalid"))
        with patch.object(requests, "get") as get:
            res = get.return_value.__enter__.return_value
            res.status_code = 206
            res.raw.read.return_value = body
            host = SimpleNamespace(account="example", prefix="private")
            self.assertEqual(read_staged(host, key, grant), body)
            self.assertEqual(get.call_args.args[0], "https://example.file.core.windows.net/private-stage/"+key+"?"+grant)
            self.assertFalse(get.call_args.kwargs["allow_redirects"])
            res.raw.read.return_value = body[:-1]
            with self.assertRaises(OSError):
                read_staged(host, key, grant)
            res.status_code = 302
            with self.assertRaises(OSError):
                read_staged(host, key, grant)

    def test_durable_and_idempotent(self):
        body = batch(self.pack, os.urandom(MAX_PACK))
        self.assertEqual(self.disk.accept(body), 2)
        disk = PreviewDisk(self.root, free=lambda: 11*GIB)
        self.assertEqual(disk.read(self.key), self.pack)
        self.assertEqual(disk.accept(body), 2)
        self.assertEqual(disk.used, MAX_PACK+4096)
        self.assertEqual(0, (self.root / self.key).stat().st_mode & 0o077)
        cmd = b"PKD1"+self.key.encode()
        self.assertEqual(disk.discard(cmd),1)
        self.assertEqual(disk.discard(cmd),1)
        self.assertEqual(disk.used, MAX_PACK)
        self.assertIsNone(disk.read(self.key))

    def test_quota_headroom_and_resume_after_interruption(self):
        class Free:
            def __init__(self):
                self.n=0
            def __call__(self):
                self.n+=1
                return 5*GIB + (10**7 if self.n<3 else 200)
        self.disk.space = Free()
        body = batch(self.pack, os.urandom(400))
        with self.assertRaises(NoSpace):
            self.disk.accept(body)
        self.assertEqual(self.disk.used,4096)
        self.disk.space = lambda: 7*GIB
        self.assertEqual(self.disk.accept(body),2)
        self.assertEqual(self.disk.used,8192)
        capped = PreviewDisk(self.root, free=lambda: 15*GIB, capacity=8192)
        with self.assertRaises(NoSpace):
            capped.accept(batch(os.urandom(60)))
        self.assertEqual(capped.accept(body),2)

    def test_no_partial_malformed_or_foreign_paths(self):
        for bad in [b"", b"PKA1", batch(b""), batch(self.pack)[:-1], batch(self.pack,self.pack),
                    batch(self.pack)+b"1",batch(os.urandom(MAX_PACK+1)),b"PKA1"+bytes(4)]:
            with self.assertRaises(ValueError):
                self.disk.accept(bad)
        for bad in ["../etc/passwd","."*43,"",".","z"*44,self.key+"/"]:
            with self.assertRaises(ValueError):
                self.disk.read(bad)
        self.assertEqual(self.disk.used,0)
        self.disk.accept(batch(self.pack))
        with self.assertRaises(ValueError):
            self.disk.discard(b"PKD1"+self.key.encode()+b"/"*43)
        path = self.root/self.key
        self.assertEqual(path.read_bytes(),self.pack)
        path.write_bytes(os.urandom(len(self.pack)))
        self.assertIsNone(self.disk.read(self.key))
        self.disk.accept(batch(self.pack))
        self.assertEqual(self.disk.read(self.key),self.pack)
        self.assertEqual(self.disk.used,4096)

    def test_requested_pack_is_returned_only_to_current_mailbox(self):
        storage, box = MagicMock(), MagicMock()
        storage.session.return_value=box
        worker = Album(storage, self.disk)
        worker.next_in = worker.next_owner = NOW+100
        worker.tick(NOW, None)
        worker.tick(NOW, dict(mode="invite", slot="old"))
        storage.session.assert_not_called()
        self.disk.accept(batch(self.pack))
        box.list_blobs.return_value = [entry("vq/"+self.key),entry("vq/../../bad")]
        worker.tick(NOW, dict(mode="linked",slot="current"))
        storage.session.assert_called_once_with("current")
        box.upload_blob.assert_called_once_with("vr/"+self.key, self.pack, overwrite=True)
        storage.delete.assert_any_call(box,"vq/"+self.key)
        storage.delete.assert_any_call(box,"vq/../../bad")
        box.upload_blob.reset_mock()
        box.list_blobs.return_value = [entry("vq/"+self.key),entry("vr/"+self.key,len(self.pack))]
        worker.serve(box,NOW)
        box.upload_blob.assert_not_called()
        self.disk.discard(b"PKD1"+self.key.encode())
        box.list_blobs.return_value=[entry("vq/"+self.key)]
        worker.serve(box,NOW)
        box.upload_blob.assert_called_once_with("vr/"+self.key, b"\0", overwrite=True)

    def test_expiry_and_packet_size_rules(self):
        for name in ["view","vq/"+self.key,"vr/"+self.key]:
            self.assertFalse(stale(name,1,0))
            self.assertTrue(stale(name,1,901))
            self.assertTrue(stale(name,MAX_PACK+1,0))
        self.assertTrue(stale("vq/"+self.key,2,0))
        self.assertTrue(stale("vr/"+self.key+"/",1,0))

if __name__ == "__main__":
    unittest.main()

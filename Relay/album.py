"""Private preview storage. The serving process handles ciphertext by digest.
An optional, separate analysis pass can open specific images using expiring grants.

An owner-only inbox contains a short batch of content-addressed ciphertext.
The phone can only ask for opaque pack IDs via its current, revocable mailbox.
"""
from base64 import urlsafe_b64encode
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import tempfile
from urllib.parse import parse_qs

GIB = 1024**3
MAX_TOTAL = 10_000_000_000  # shared by grid previews, larger images, clips and Ready files
RESERVE = 5 * GIB
MAX_PACK = 512 * 1024
MAX_BATCH = 8 * 1024 * 1024
MAX_STAGED = 64 * 1024 * 1024
PACK_ID = re.compile(r"[a-zA-Z0-9_-]{43}")
INBOX = "album/in"
RECEIPTS = "album/accepted/"


def ident(data):
    return urlsafe_b64encode(hashlib.sha256(data).digest()).rstrip(b"=").decode("ascii")


def split_batch(raw):
    if not 37 <= len(raw) <= MAX_BATCH or raw[:4] != b"PKA1":
        raise ValueError("Unknown preview format")
    cursor, packs = 4, {}
    while cursor < len(raw):
        if cursor + 4 > len(raw) or len(packs) >= 128:
            raise ValueError("Truncated preview")
        length = int.from_bytes(raw[cursor:cursor+4], "big")
        cursor += 4
        if not 29 <= length <= MAX_PACK or length > len(raw) - cursor:
            raise ValueError("Invalid preview size")
        data = memoryview(raw)[cursor:cursor+length]
        name = ident(data)
        if name in packs:
            raise ValueError("Duplicate pack")
        packs[name] = data
        cursor += length
    return packs


def staged_request(raw):
    """Only the owner's mailbox can name a file. Never accept an arbitrary URL."""
    if len(raw) > 1024 or raw[:4] != b"PKF1":
        raise ValueError("Invalid transfer request")
    marker = json.loads(raw[4:])
    if not isinstance(marker, dict) or set(marker) != {"id", "reader"}:
        raise ValueError("Invalid transfer fields")
    key, reader = marker["id"], marker["reader"]
    if (not isinstance(key, str) or not PACK_ID.fullmatch(key) or not isinstance(reader, str)
            or not re.fullmatch("[a-zA-Z0-9_&=+%:./-]{16,768}", reader)):
        raise ValueError("Invalid transfer reference")
    fields = parse_qs(reader, strict_parsing=True, max_num_fields=12)
    if (not fields.get("sig") or not fields.get("se") or set(fields) - {"sv", "se", "st", "sp", "sr", "spr", "sig"}
            or any(fields.get(k) != [v] for k, v in {"sp": "r", "sr": "s", "spr": "https"}.items())
            or any(len(values) != 1 for values in fields.values())):
        raise ValueError("Invalid transfer permission")
    return key, reader


def read_staged(host, key, reader):
    import requests
    # The isolated share holds only ciphertext. Do not follow a redirect with
    # the read lease. Request one extra byte to detect overlong uploads.
    url = f"https://{host.account}.file.core.windows.net/{host.prefix}-stage/{key}?{reader}"
    headers = {"x-ms-version": "2023-11-03", "Accept-Encoding": "identity", "Range": f"bytes=0-{MAX_BATCH}"}
    try:
        with requests.get(url, headers=headers, timeout=(6, 18), allow_redirects=False, stream=True) as response:
            if response.status_code not in (200, 206):
                raise OSError("Temporary transfer unavailable")
            data = response.raw.read(MAX_BATCH + 1)
    except Exception:
        # Never propagate a request URL into a journal, log or error reply.
        raise OSError("Transfer failed") from None
    if not 37 <= len(data) <= MAX_BATCH or not data.startswith(b"PKA1") or ident(data) != key:
        raise OSError("Incomplete transfer")
    return data


class NoSpace(Exception):
    pass


class PreviewDisk:
    """The account is single-owner. Exactly one broker owns this directory."""
    def __init__(self, root=Path("album"), free=None, capacity=MAX_TOTAL, reserve=RESERVE):
        self.root = Path(root)
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        if self.root.is_symlink():
            raise ValueError("Unexpected storage path")
        self.space = free or (lambda: shutil.disk_usage(self.root).free)
        self.capacity = min(capacity, MAX_TOTAL)
        self.reserve = max(reserve, RESERVE)
        self.used = 0
        for file in self.root.iterdir():
            info = file.lstat()
            if not stat.S_ISREG(info.st_mode):
                raise ValueError("Unexpected storage entry")
            if PACK_ID.fullmatch(file.name):
                self.used += self.charge(info.st_size)
            elif file.name.startswith(".write-"):
                file.unlink()

    @staticmethod
    def charge(size):
        return (size + 4095) // 4096 * 4096

    def check(self, size):
        # Allow a little extra for the directory, journal and concurrent OS writes.
        if self.used + size > self.capacity or self.space() < self.reserve + size + 4*1024*1024:
            raise NoSpace()

    def read(self, name):
        if not PACK_ID.fullmatch(name):
            raise ValueError("Bad pack ID")
        path = self.root / name
        try:
            fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
            with os.fdopen(fd, "rb") as handle:
                if not stat.S_ISREG(os.fstat(fd).st_mode):
                    raise ValueError("Not a pack")
                data = handle.read(MAX_PACK + 1)
        except FileNotFoundError:
            return None
        if not 29 <= len(data) <= MAX_PACK or ident(data) != name:
            return None
        return data

    def sync(self):
        fd = os.open(self.root, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)

    def accept(self, raw):
        packs = split_batch(raw)
        work = [(key, value) for key, value in packs.items() if self.read(key) is None]
        if work:
            self.check(sum(self.charge(len(data)) for _, data in work))
        for key, data in work:
            target = self.root / key
            size = self.charge(len(data))
            self.check(size)
            replaced = self.charge(target.lstat().st_size) if target.exists() else 0
            with tempfile.NamedTemporaryFile(dir=self.root, prefix=".write-", delete=False) as handle:
                path = Path(handle.name)
                try:
                    handle.write(data)
                    handle.flush()
                    os.fsync(handle.fileno())
                    os.replace(path, target)
                    self.used += size - replaced
                finally:
                    path.unlink(missing_ok=True)
        # Acknowledge only after the directory entry and contents are durable.
        self.sync()
        return len(packs)

    def discard(self, raw):
        if not raw.startswith(b"PKD1") or not 0 < len(raw)-4 <= 43*2048 or (len(raw)-4) % 43:
            raise ValueError("Invalid cleanup batch")
        names = [raw[i:i+43].decode("ascii") for i in range(4,len(raw),43)]
        if any(not PACK_ID.fullmatch(name) for name in names):
            raise ValueError("Invalid cleanup target")
        for name in names:
            path = self.root / name
            try:
                info = path.lstat()
                if not stat.S_ISREG(info.st_mode):
                    raise ValueError("Unexpected cleanup target")
                path.unlink()
                self.used -= self.charge(info.st_size)
            except FileNotFoundError:
                pass
        self.sync()
        return len(names)


class Album:
    def __init__(self, storage, disk=None):
        self.host = storage
        self.disk = disk or PreviewDisk()
        self.next_in = self.next_view = self.recent = self.uploading = 0
        self.next_owner = self.owner_hot = 0

    def tick(self, now, link):
        if link and link["mode"] == "linked" and now >= self.next_view:
            self.next_view = now + 6
            session = self.host.session(link["slot"])
            if now < self.recent or session.get_blob_client("view").exists():
                if self.serve(session, now):
                    self.recent = now + 12
                self.next_view = now + 1
        if now >= self.next_owner:
            self.next_owner = now + 8
            if now < self.owner_hot or self.host.desk.get_blob_client("view").exists():
                if self.serve(self.host.desk, now):
                    self.owner_hot = now + 12
                self.next_owner = now + 1
        if now >= self.next_in:
            self.next_in = now + 15
            if self.receive():
                self.uploading = now + 36
            if now < self.uploading:
                self.next_in = now + 2

    def receive(self):
        from azure.core import MatchConditions
        from azure.core.exceptions import ResourceModifiedError, ResourceNotFoundError
        blob = self.host.desk.get_blob_client(INBOX)
        try:
            download = blob.download_blob(offset=0, length=MAX_BATCH+1)
        except ResourceNotFoundError:
            return False
        raw = download.readall()
        name = ident(raw)
        try:
            if raw.startswith(b"PKF1"):
                name, reader = staged_request(raw)
                try:
                    raw = read_staged(self.host, name, reader)
                except OSError:
                    raw = None
            if raw is None:
                status, count = "retry", 0
            else:
                count = self.disk.discard(raw) if raw.startswith(b"PKD1") else self.disk.accept(raw)
                status = "ready"
        except NoSpace:
            status, count = "full", 0
        except ValueError:
            status, count = "invalid", 0
        reply = dict(version=1, id=name, status=status, count=count, used=self.disk.used,
                     free=self.disk.space(), limit=self.disk.capacity, reserve=self.disk.reserve)
        self.host.desk.upload_blob(RECEIPTS + name, json.dumps(reply).encode(), overwrite=True)
        try:
            blob.delete_blob(etag=download.properties.etag, match_condition=MatchConditions.IfNotModified)
        except (ResourceNotFoundError, ResourceModifiedError):
            pass
        return True

    def serve(self, session, now):
        # Delete the wake-up before listing. A later request leaves another wake-up.
        self.host.delete(session, "view")
        pending, available, size = [], set(), 0
        for blob in session.list_blobs(name_starts_with="v"):
            if not blob.name.startswith(("vq/","vr/")):
                continue
            kind, sep, key = blob.name.partition("/")
            if (not sep or not PACK_ID.fullmatch(key) or kind not in {"vq","vr"} or
                    blob.size > (1 if kind == "vq" else MAX_PACK) or now-blob.last_modified.timestamp() > 900):
                self.host.delete(session, blob.name)
            elif kind == "vq":
                pending.append(key)
            else:
                available.add(key)
                size += blob.size
        for key in pending[:10]:
            if key not in available:
                if size + MAX_PACK > MAX_STAGED:
                    break
                data = self.disk.read(key) or b"\0"
                session.upload_blob("vr/"+key, data, overwrite=True)
                size += len(data)
            self.host.delete(session,"vq/"+key)
        return bool(pending)

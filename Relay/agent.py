"""Pocket link broker. Outbound HTTPS only. No account keys or screenshot keys.

The owner can replace one desired state. A phone gets a create-only lease on
one claim blob, then a short lease scoped to one private mailbox. A different,
unguessable lookup key is chosen by the phone inside the encrypted claim.
"""
from datetime import datetime, timedelta, timezone
import json
import logging
import os
from pathlib import Path
import re
import time

SLOT = re.compile("[a-f0-9]{32}")
TOKEN = re.compile("[a-zA-Z0-9_-]{43}")
PERIOD = 24 * 3600
BODY_LIMIT = 32 * 1024 * 1024 + 16384
CAPACITY = 2 * 1024**3
MAX_FILES = 8192
STATE = Path("current.json")


def parse(raw, now):
    if not raw or raw.get("mode") == "off":
        return None
    mode, slot, ticket = (raw.get(key, "") for key in ("mode", "slot", "ticket"))
    if not SLOT.fullmatch(slot) or not TOKEN.fullmatch(ticket):
        raise ValueError("Invalid link identifiers")
    if mode == "invite":
        expires = int(raw["expires"])
        if expires <= now:
            return None
        if expires > now + 360:
            raise ValueError("Invalid invitation lifetime")
    elif mode == "linked":
        expires = 0
    else:
        raise ValueError("Invalid link state")
    return dict(mode=mode, slot=slot, ticket=ticket, expires=expires)


def stale(name, size, age):
    if name in {"vision/query","vision/answer"}:
        return not 29<=size<=(600000 if name=="vision/query" else 16384) or age>48*3600
    if name in {"photo/query","photo/answer","ready/activity"}:
        return size<29 or size>{"photo/query":4096,"photo/answer":16384,"ready/activity":1024}[name] or age>600
    if name in {"ready/view","ready/files","ready/check"}:
        ceiling = {"ready/view":196608,"ready/files":1048576,"ready/check":1}[name]
        return size < 1 or size > ceiling or (name == "ready/check" and age > 3600)
    if name == "view" or re.fullmatch(r"v[qr]/[a-zA-Z0-9_-]{43}", name):
        return size not in range(1,(512*1024 if name.startswith("vr/") else 1)+1) or age > 900
    return (not re.fullmatch(r"(m|p|am|ap|i|ai|a?c[mp]|[qb][mp])/[a-zA-Z0-9_-]{43}", name) or
            size > (1024 if name.startswith("a") else BODY_LIMIT) or
            age > (30 if name.startswith("a") else 14) * PERIOD)


class Broker:
    def __init__(self, storage, path=STATE):
        self.store, self.path = storage, path
        self.active = json.loads(path.read_bytes()) if path.exists() else None
        self.renew, self.clean, self.quota = 0, 0, 0
        self.housekeeping = 0

    def persist(self, value):
        temp = self.path.with_suffix(".tmp")
        temp.write_text(json.dumps(value), encoding="utf-8")
        os.replace(temp, self.path)
        self.active = value
        self.renew, self.clean, self.quota = 0, 0, 0

    def step(self, now):
        if now >= self.housekeeping:
            self.store.tidy(now)
            self.housekeeping = now + 6 * 3600
        request = parse(self.store.desired(), now)
        if self.active and request != self.active:
            self.store.revoke(self.active)
            self.persist(None)
        if not request:
            return 7
        if not self.active:
            if self.store.closed(request["slot"]):
                return 15
            self.persist(request)
        slot = request["slot"]
        if request["mode"] == "invite":
            if not self.renew:
                self.store.invite(request, now)
                self.renew = request["expires"]
            return 2
        if not self.renew and self.store.closed(slot):
            self.store.revoke(request)
            self.persist(None)
            return 7
        if not self.renew:
            self.store.ensure(slot)
        if self.store.detached(slot):
            self.store.revoke(request)
            self.persist(None)
            return 7
        if now >= self.clean:
            self.quota = self.store.sweep(slot, now)
            self.clean = now + 1800
        if now >= self.renew:
            self.store.issue(request, now)
            self.renew = now + 8 * 3600
        return 8


class Azure:
    def __init__(self, account, prefix):
        from azure.identity import ManagedIdentityCredential
        from azure.storage.blob import BlobServiceClient
        if not re.fullmatch("[a-z0-9]{3,24}", account) or not re.fullmatch("pk-[a-f0-9]{14}", prefix):
            raise ValueError("Invalid account or namespace")
        self.account, self.prefix = account, prefix
        self.client = BlobServiceClient(f"https://{account}.blob.core.windows.net",
            credential=ManagedIdentityCredential(), retry_total=2, connection_timeout=10, read_timeout=30)
        self.desk = self.client.get_container_client(prefix + "-desk")
        self.hub = self.client.get_container_client(prefix + "-hub")
        self.key, self.deadline = None, 0

    def session(self, slot):
        if not SLOT.fullmatch(slot):
            raise ValueError("Invalid slot")
        return self.client.get_container_client(self.prefix + "-box-" + slot)

    def desired(self):
        from azure.core.exceptions import ResourceNotFoundError
        try:
            raw = self.desk.download_blob("desired", offset=0, length=2049).readall()
            if len(raw) > 2048:
                raise ValueError("Oversized desired state")
            return json.loads(raw)
        except ResourceNotFoundError:
            return None

    def closed(self, slot):
        return self.desk.get_blob_client("closed-" + slot).exists()

    def ensure(self, slot):
        from azure.core.exceptions import ResourceExistsError
        try:
            self.session(slot).create_container()
        except ResourceExistsError:
            pass

    @staticmethod
    def delete(container, name):
        from azure.core.exceptions import ResourceNotFoundError
        try:
            container.delete_blob(name, delete_snapshots="include")
        except ResourceNotFoundError:
            pass

    def tidy(self, now):
        for entry in self.desk.list_blobs(name_starts_with="claim-"):
            if now - entry.last_modified.timestamp() > PERIOD:
                self.delete(self.desk, entry.name)

    def revoke(self, request):
        from azure.core.exceptions import ResourceNotFoundError
        slot = request["slot"]
        # Leave an empty tombstone so the original create-only permission cannot
        # write a second claim before its five-minute expiration.
        self.desk.upload_blob("claim-" + slot, b"", overwrite=True)
        if request["mode"] == "linked":
            self.desk.upload_blob("closed-" + slot, b"1", overwrite=True)
            self.delete(self.desk,"sort-request")
            self.delete(self.desk,"sort-result")
            try:
                box = self.session(slot)
                # Azure may serve reads for 30 s after a container deletion. Remove
                # all messages first, in batches, so prior leases read no content.
                for page in box.list_blob_names(results_per_page=128).by_page():
                    names = list(page)
                    if names:
                        results = box.delete_blobs(*names, delete_snapshots="include", raise_on_any_failure=False)
                        for result in results:
                            if result.status_code not in (202, 404):
                                raise RuntimeError("Mailbox cleanup incomplete")
                box.delete_container()
            except ResourceNotFoundError:
                pass
        # Only retire the grant after purging the queue.
        self.delete(self.hub, request["ticket"])

    def detached(self, slot):
        from azure.core.exceptions import ResourceNotFoundError
        try:
            return self.session(slot).get_blob_client("disconnect").exists()
        except ResourceNotFoundError:
            return True

    def publish(self, request, sas, until):
        from azure.storage.blob import ContentSettings
        data = dict(mode=request["mode"], slot=request["slot"], sas=sas, expires=until)
        self.hub.upload_blob(request["ticket"], json.dumps(data).encode(), overwrite=True,
            content_settings=ContentSettings(content_type="application/json", cache_control="no-store"))

    def signing(self, now, expiry):
        start = datetime.fromtimestamp(now - 300, timezone.utc)
        if not self.key or self.deadline < expiry + 600:
            self.deadline = now + 3 * PERIOD
            self.key = self.client.get_user_delegation_key(start, datetime.fromtimestamp(self.deadline, timezone.utc))
        return dict(account_name=self.account, user_delegation_key=self.key, protocol="https",
                    start=start, expiry=datetime.fromtimestamp(expiry, timezone.utc))

    def invite(self, request, now):
        from azure.storage.blob import generate_blob_sas
        until = request["expires"]
        sas = generate_blob_sas(container_name=self.desk.container_name, blob_name="claim-" + request["slot"],
                                permission="c", **self.signing(now, until))
        self.publish(request, sas, until)

    def issue(self, request, now):
        from azure.storage.blob import generate_container_sas
        until = now + PERIOD
        # No overwrite or permission to manage containers. Inserts use If-None-Match: *.
        sas = generate_container_sas(container_name=self.session(request["slot"]).container_name,
                                     permission="rcdl", **self.signing(now, until))
        self.publish(request, sas, until)

    def sweep(self, slot, now):
        box = self.session(slot)
        count = size = 0
        for blob in box.list_blobs():
            if blob.name == "disconnect":
                continue
            if stale(blob.name, blob.size, now - blob.last_modified.timestamp()):
                self.delete(box, blob.name)
                continue
            count += 1
            size += blob.size
        # Clients enforce queue limits before staging and retry expired unacknowledged files.
        return int(size >= CAPACITY or count >= MAX_FILES)


def main():
    os.umask(0o077)
    logging.disable(logging.CRITICAL)
    storage = Azure(os.environ["POCKET_ACCOUNT"], os.environ["POCKET_PREFIX"])
    broker = Broker(storage)
    import sys
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from album import Album, PreviewDisk, MAX_TOTAL
    # Reserve part of the same 10 GB allowance for an encrypted search index,
    # its bounded write journal and the reusable vocabulary.
    album = Album(storage, PreviewDisk(capacity=MAX_TOTAL-320_000_000))
    previous = None
    backoff = 5
    while True:
        try:
            delay = broker.step(int(time.time()))
            status = broker.active["mode"] if broker.active else "ready"
            if broker.quota:
                status += " at capacity"
            backoff = 5
        except Exception as exc:
            # SDK exception messages can contain URLs with client permissions.
            status = "retry " + type(exc).__name__ + " http " + str(getattr(exc, "status_code", "-"))
            delay = backoff
            backoff = min(90, backoff * 2)
        if status != previous:
            print(status, flush=True)
            previous = status
        # Album work has its own cadence. Never accelerate the control-plane
        # loop on a busy scroll, or fail a pairing because of a preview error.
        until = time.monotonic() + delay
        while time.monotonic() < until:
            now = int(time.time())
            try:
                album.tick(now, broker.active)
                due = album.next_in
                if broker.active and broker.active.get("mode") == "linked":
                    due = min(due,album.next_view)
                pause = max(0.2,due-time.time())
            except Exception as exc:
                print("preview retry", type(exc).__name__, flush=True)
                pause = delay
            time.sleep(max(0,min(until-time.monotonic(),pause)))


if __name__ == "__main__":
    main()

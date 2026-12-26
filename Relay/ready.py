"""App-initiated Ready requests, with a separate key from documents and photos.

Only the owner may enable sources or authorize the linked slot. Phone requests
carry one byte, never a model prompt, arbitrary URL or filesystem path.
"""
from base64 import urlsafe_b64decode
import json
import os
from pathlib import Path
import re
import time

from ready_reader import read_context
from requests_index import collections, confirmed, due_date, inspect_form, presentation, requirements, safe_text

DAY = 86400
MAX_CALLS = 5
TTL = 5*3600
COOLDOWN = 8*60
FEED = "ready/view"
PULSE = "ready/check"
CONFIG = "ready/settings"
BINDING = b"pocket-sift/2/ready/1/view"
PENDING = b"pocket-sift/2/ready/1/pending/"
ACTIVITY = "ready/activity"
ACTIVITY_BINDING = b"pocket-sift/2/ready/1/activity"
PHASES = {"connecting","gmail","whatsapp","review","forms","preparing","budget","cooldown","current","upcoming"}
PARSER = 3


def settings(raw):
    if not raw:
        return None
    data = json.loads(raw)
    if not isinstance(data,dict) or data.get("enabled") is not True:
        return None
    if data.get("version")!=1 or not re.fullmatch("[a-zA-Z0-9_-]{43}",data.get("key","")):
        raise ValueError("Invalid Ready settings")
    slot = data.get("slot") or ""
    if slot and not re.fullmatch("[0-9a-f]{32}",slot):
        raise ValueError("Invalid scope")
    sources = {s for s in ("WhatsApp","Gmail") if data.get(s) is True}
    if not sources: return None
    return data["key"], slot, sources


def encrypt(key, value, binding=BINDING):
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    nonce=os.urandom(12)
    data=json.dumps(value,separators=(",",":"),ensure_ascii=False).encode("utf-8")
    if len(data)>196000: raise ValueError("Large response")
    return nonce+AESGCM(urlsafe_b64decode(key+"=")).encrypt(nonce,data,binding)


def decrypt(key, data, binding=BINDING):
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    if not data or not 29<=len(data)<=196608: return {}
    try:
        clear=AESGCM(urlsafe_b64decode(key+"=")).decrypt(data[:12],data[12:],binding)
        obj=json.loads(clear)
        return obj if obj.get("version")==1 else {}
    except Exception:
        return {}


def merge(old, new, now, sources):
    records={x["id"]:x for x in new}
    for record in old:
        if record["id"] in records or now-record["found"]>14*DAY:continue
        known=[x for x in record["sources"] if x in sources]
        if known: records[record["id"]]=dict(record,sources=known)
    cards=list(records.values())[:28]
    focused=False
    for card in cards:
        if card.get("focus"):
            card["focus"]=not focused
            focused=True
    return cards


def merge_collections(old,new,now,sources):
    result={}
    for row in new+old:
        if row.get("source") in sources and 0<=now-row.get("found",0)<=14*DAY:
            result.setdefault(row["id"],row)
    return list(result.values())[:6]


def schedule_context(view):
    cards=[dict(ref=f"R{i}",title=row["title"],dueDate=row.get("dueDate",""),
                needs=[n["kind"] for n in row["needs"]],form=bool(row["form"]))
           for i,row in enumerate(view.get("items",[])) if safe_text(row["title"])]
    albums=[dict(ref=f"C{i}",title=row["title"]) for i,row in enumerate(view.get("collections",[]))
            if safe_text(row["title"])]
    return cards+albums


def rearrange(view,choices):
    for field,prefix in (("items","R"),("collections","C")):
        remaining={f"{prefix}{i}":row for i,row in enumerate(view.get(field,[]))}
        ordered=[]
        for option in choices:
            if not isinstance(option,dict) or not isinstance(option.get("ref"),str):continue
            row=remaining.pop(option["ref"],None)
            if row is None:continue
            if prefix=="R":
                row=dict(row,**presentation(option,row["needs"],row["form"]))
            elif option.get("layout") in ("hero","pair","grid"):
                row=dict(row,layout=option["layout"])
            ordered.append(row)
        view[field]=ordered+list(remaining.values())


def refresh_questions(view, inspect=inspect_form):
    if not view or view.get("parser",0)>=PARSER:return False
    kept=[]
    forms={}
    for item in view.get("items",[]):
        needs=[]
        if item["form"]:
            link=item["form"]
            if link not in forms and len(forms)<5:forms[link]=inspect(link)
            status,fields=forms.get(link,("unavailable",""))
            if status=="closed":continue
            item["status"]=status
            needs=requirements(fields) if status=="checked" else item["needs"]
        present={row["kind"] for row in needs}
        item["needs"]=needs+[row for row in requirements(item["quote"]) if row["kind"] not in present]
        if not item["form"] and not item["needs"]:continue
        item.update(presentation(item,item["needs"],item["form"]))
        item["dueDate"]=due_date(item["deadline"]) if item["deadline"] in item["quote"] else ""
        kept.append(item)
    view["items"]=kept
    view["parser"]=PARSER
    return True


class Rate:
    """One five-hour clock on the VM. Clients observe the same encrypted result.

    The old file held a list of check times. Keep those usage records and
    start the first interval from the last check, without re-reading any mail.
    """
    def __init__(self, path):
        self.path = Path(path)
        value = json.loads(self.path.read_bytes()) if self.path.exists() else {}
        if isinstance(value, list):
            value = {"history": value}
        self.history = value.get("history", [])
        self.scheduled = value.get("scheduled", 0)
        self.next_at = value.get("next", 0)

    def save(self):
        tmp = self.path.with_suffix(".part")
        tmp.write_text(json.dumps(dict(history=self.history, scheduled=self.scheduled, next=self.next_at)),
                       encoding="ascii")
        os.replace(tmp, self.path)

    def start(self, now, checked=0):
        if 0 < self.next_at <= now + TTL + COOLDOWN:
            return
        prior = max((t for t in [*self.history, self.scheduled, checked] if 0 < t <= now), default=0)
        self.next_at = prior + TTL if prior else now
        self.save()

    def due(self, now):
        return now >= self.next_at

    def eligible(self, now, last, force):
        return not self.skip(now, last, force)

    def skip(self, now, last, force):
        # Manual checks cannot consume or postpone the next scheduled slot.
        calls = [v for v in self.history if v > now-DAY]
        if max([self.scheduled, *calls]) > max(0, now-COOLDOWN):
            return "cooldown"
        if not force and last and now-last < TTL:
            return "current"
        if 0 < self.next_at-now <= COOLDOWN:
            return "upcoming"
        if len(calls) >= MAX_CALLS:
            return "budget"
        return ""

    def charge(self, now, *, scheduled=False):
        self.history = [t for t in self.history if t > now-DAY]
        if scheduled:
            # Reserve before inference. A restart or a late poll must neither
            # replay a billable call nor run all the missed slots in a burst.
            anchor = self.next_at or now
            self.scheduled = now
            self.next_at = anchor + ((now-anchor)//TTL + 1)*TTL
            if self.next_at-now < COOLDOWN:
                self.next_at += TTL
        else:
            self.history.append(now)
        self.save()


def read(container, name, limit):
    from azure.core.exceptions import ResourceNotFoundError
    try:
        data=container.download_blob(name,offset=0,length=limit+1).readall()
        if len(data)>limit: raise ValueError("Oversized request")
        return data
    except ResourceNotFoundError:
        return None


class Ready:
    def __init__(self, host, reader=read_context):
        self.host,self.desk,self.reader=host,host.desk,reader
        self.rate=Rate("ready-budget.json")
        self.pending=self.rate.path.with_suffix(".pending")
        self.next_check=0
        self.previous_slot=None

    @staticmethod
    def pending_binding(state):
        _,slot,sources=state
        return PENDING + (slot + "/" + ",".join(sorted(sources))).encode("ascii")

    def stage(self,state,view):
        # Protect a completed check across an interrupted settings read, upload
        # or service restart. The spool never contains the account key.
        temp=self.pending.with_suffix(".pending.part")
        try:
            temp.write_bytes(encrypt(state[0],view,self.pending_binding(state)))
            os.replace(temp,self.pending)
        except OSError:
            # A full disk should not prevent a successful online delivery.
            print("Ready offline retry unavailable",flush=True)

    def recover(self,state):
        if not self.pending.exists():return
        view=decrypt(state[0],self.pending.read_bytes(),self.pending_binding(state))
        # Changing the key, paired phone or active sources invalidates the
        # packet. A later scheduled check also supersedes an older packet.
        if view and view.get("nextCheck")==self.rate.next_at:
            self.desk.upload_blob(FEED,encrypt(state[0],view),overwrite=True)
            self.previous_slot=None
        self.pending.unlink(missing_ok=True)

    def linked(self,slot):
        if not slot:return None
        desired=self.host.desired() or {}
        if desired.get("slot")!=slot or desired.get("mode")!="linked" or self.host.closed(slot):
            return None
        if self.host.detached(slot):return None
        return self.host.session(slot)

    def run(self):
        now=int(time.time())
        if now<self.next_check:return
        self.next_check=now+15
        state=settings(read(self.desk,CONFIG,1024))
        if not state:
            self.pending.unlink(missing_ok=True)
            self.previous_slot=None
            self.next_check=now+45
            return
        self.recover(state)
        key,slot,sources=state
        owner=read(self.desk,PULSE,1)
        # The Mac makes the first request when a slot is authorized.
        box=self.linked(slot) if slot else None
        mobile=read(box,PULSE,1) if box else None
        fresh=box is not None and slot!=self.previous_slot
        if owner is None and mobile is None and not fresh and not self.rate.due(now):return
        for channel,request in ((self.desk,owner),(box,mobile)):
            if channel and request is not None:self.host.delete(channel,PULSE)
        view=decrypt(key,read(self.desk,FEED,196608))
        last=view.get("updated",0)
        checked=max(last,view.get("checked",0))
        self.rate.start(now, checked)
        scheduled=self.rate.due(now)
        force=b"\2" in (owner,mobile)
        requested=scheduled or owner in (b"\1",b"\2") or mobile in (b"\1",b"\2")
        skip=self.rate.skip(now,checked,force) if requested and not scheduled else ""
        need=requested and not skip
        phase=None

        def progress(code):
            nonlocal phase
            if code==phase or code not in PHASES:return
            phase=code
            # Optional, short-lived, and bound separately from the feed. A
            # progress delivery failure must never consume another model call.
            try:
                if settings(read(self.desk,CONFIG,1024))!=state:return
                packet=encrypt(key,dict(version=1,phase=code,at=int(time.time())),ACTIVITY_BINDING)
                if len(packet)>1024:return
                self.desk.upload_blob(ACTIVITY,packet,overwrite=True)
                if box and self.linked(slot) is not None:
                    box.upload_blob(ACTIVITY,packet,overwrite=True)
            except Exception:
                pass

        def inspect(link):
            progress("forms")
            return inspect_form(link)

        try:
            repaired=refresh_questions(view,inspect)
            if need:
                self.rate.charge(now,scheduled=scheduled)
                # Scan the delta with a short overlap for late messages. A
                # source outage keeps the previous complete checkpoint.
                through=view.get("through",last if not view.get("stale") else 0)
                since=max(now-10*DAY, through-30*60) if through else now-7*DAY
                records={}
                items=[]
                suggestions=[]
                arrangement=[]
                view["items"]=merge(view.get("items",[]),[],now,sources)
                view["collections"]=merge_collections(view.get("collections",[]),[],now,sources)
                try:
                    progress("connecting")
                    if self.reader is read_context:
                        rows,records=self.reader(since,now,sources,progress=progress,suggestions=suggestions,
                            existing=schedule_context(view) if scheduled else None,arrange=arrangement)
                    else:
                        rows,records=self.reader(since,now,sources)
                    records={k:v for k,v in records.items() if k in sources and v}
                    if not records: raise ValueError("No verified messages")
                    progress("review")
                    items=confirmed(rows,records,now,inspect)
                    progress("preparing")
                    albums=collections(suggestions,records,now)
                    if scheduled:rearrange(view,arrangement)
                    view=dict(version=1,parser=PARSER,updated=now,checked=now,through=now if set(records)==sources else through,
                              connected=sorted(records),stale=set(records)!=sources,
                              items=merge(view.get("items",[]),items,now,sources),
                              collections=merge_collections(view.get("collections",[]),albums,now,sources))
                except Exception as exc:
                    print("Ready unavailable",type(exc).__name__,flush=True)
                    view=dict(version=1,parser=PARSER,updated=last,checked=now,through=through,connected=[],stale=True,
                              items=merge(view.get("items",[]),[],now,sources),
                              collections=merge_collections(view.get("collections",[]),[],now,sources))
                print("Ready scan",len(records),"sources",len(items),"verified requests",flush=True)
            elif skip:
                progress(skip)
            if not view:return
            view["connected"]=sorted(set(view.get("connected",[])).intersection(sources))
            view["items"]=merge(view.get("items",[]),[],now,sources)
            view["collections"]=merge_collections(view.get("collections",[]),[],now,sources)
            changed=need or repaired or view.get("nextCheck")!=self.rate.next_at
            view["nextCheck"]=self.rate.next_at
            if need:self.stage(state,view)
            if settings(read(self.desk,CONFIG,1024))!=state:
                self.pending.unlink(missing_ok=True)
                return
            payload=encrypt(key,view)
            if changed:
                self.desk.upload_blob(FEED,payload,overwrite=True)
                if need:self.pending.unlink(missing_ok=True)
            if box and (changed or fresh or mobile or owner):
                # An interrupted phone delivery is retried from the owner feed,
                # without a second call to Sonnet or either connector.
                self.previous_slot=None
                if self.linked(slot) is None:return
                box.upload_blob(FEED,payload,overwrite=True)
                self.previous_slot=slot
        finally:
            if phase and phase!=skip:
                for channel in (self.desk,box):
                    if channel is not None:
                        try:self.host.delete(channel,ACTIVITY)
                        except Exception:pass

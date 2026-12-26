"""One optional, bounded phone panel per normal sync. The phone controls opt-in.

Keep only keyed job receipts and encrypted captions. The in-memory renderer
strips metadata and surrounding filenames before the tool-free model call.
"""
import base64
import hmac
import io
import sqlite3
import time

from photo_index import ID, decode_key, seal, unseal
from ready import CONFIG, read, settings
from vision import Quota, describe, panel

QUERY = "vision/query"
ANSWER = "vision/answer"
EXPIRY = 48*3600
PER_DAY = 24


def decode_request(key, slot, body, now):
    if not 29<=len(body)<=600000:
        raise ValueError("Bad request size")
    msg=unseal(key,"vision/1/query/"+slot,body)
    job=msg["id"]
    if (not isinstance(job,str) or not ID.fullmatch(job) or type(msg.get("when")) is not int or
            not -180 <= now-msg["when"] < EXPIRY):
        raise ValueError("Expired request")
    items=msg["items"]
    if not isinstance(items,list) or not 1<=len(items)<=24:
        raise ValueError("Bad count")
    data={}
    from PIL import Image
    for row in items:
        if (not isinstance(row,list) or len(row)!=2 or not all(isinstance(x,str) for x in row)
                or not ID.fullmatch(row[0]) or row[0] in data or not 1<=len(row[1])<=21848):
            raise ValueError("Invalid preview item")
        image=base64.b64decode(row[1],validate=True)
        if not image.startswith(b"\xff\xd8\xff") or len(image)>16384:
            raise ValueError("Bad encoding")
        with Image.open(io.BytesIO(image),formats=["JPEG"]) as frame:
            if not 1<=max(frame.size)<=320:raise ValueError("Invalid dimensions")
            frame.verify()
        data[row[0]]=image
    return job,data


class PhoneVision:
    def __init__(self,host,db_path="phone-panels.sqlite",provider=describe):
        self.host=host
        self.provider=provider
        self.db=sqlite3.connect(db_path)
        self.db.execute("PRAGMA max_page_count=2048")
        self.db.executescript("""
            CREATE TABLE IF NOT EXISTS budget(stamp INTEGER,job BLOB);
            CREATE TABLE IF NOT EXISTS answers(job BLOB PRIMARY KEY,stamp INTEGER,packet BLOB);
        """)
        self.next=0

    def context(self):
        auth=settings(read(self.host.desk,CONFIG,1024))
        if not auth or not auth[1]:return None
        current=self.host.desired() or {}
        if (current.get("mode")!="linked" or auth[1]!=current.get("slot") or self.host.closed(auth[1])
                or self.host.detached(auth[1])):return None
        if not read(self.host.desk,"photo/owner",2048):return None
        return auth

    def generate(self,key,slot,job,data,now):
        code=hmac.digest(key,("phone-vision/1/"+slot+"/"+job).encode(),"sha256")
        with self.db:
            self.db.execute("DELETE FROM answers WHERE stamp<?",(now-EXPIRY,))
            self.db.execute("DELETE FROM budget WHERE stamp<?",(now-86400,))
            cached=self.db.execute("SELECT packet FROM answers WHERE job=?",(code,)).fetchone()
            if cached:return cached[0]
            calls,last=self.db.execute("SELECT count(*),coalesce(max(stamp),0) FROM budget").fetchone()
            if (calls>=PER_DAY or now-last<60 or
                    self.db.execute("SELECT count(*) FROM budget WHERE job=?",(code,)).fetchone()[0]>=3):
                return None
            self.db.execute("INSERT INTO budget VALUES(?,?)",(now,code))
        unique={}
        for image in data.values():unique.setdefault(image,len(unique))
        sheet,shapes=panel(list(unique))
        rows,_=self.provider(sheet,len(unique))
        if len(rows)!=len(unique):raise ValueError("Missing captions")
        results=[]
        for oid,image in data.items():
            n=unique[image]
            score,tags=rows[n]
            results.append([oid,shapes[n],score,tags])
        packet=seal(key,"vision/1/answer/"+slot,dict(id=job,results=results))
        if len(packet)>16384:raise ValueError("Oversized response")
        with self.db:self.db.execute("INSERT OR REPLACE INTO answers VALUES(?,?,?)",(code,now,packet))
        return packet

    def run(self):
        from azure.core.exceptions import ResourceNotFoundError,ResourceExistsError
        now=int(time.time())
        if now<self.next:return
        self.next=now+40
        auth=self.context()
        if not auth:return
        token,slot,_=auth
        box=self.host.session(slot)
        target=box.get_blob_client(QUERY)
        try:
            stream=target.download_blob(offset=0,length=600001)
        except ResourceNotFoundError:return
        if box.get_blob_client(ANSWER).exists():return
        key=decode_key(token)
        job,data=decode_request(key,slot,stream.readall(),now)
        try:
            packet=self.generate(key,slot,job,data,now)
        except Quota:
            self.next=now+3600
            return
        if not packet or self.context()!=auth:return
        try:
            if target.get_blob_properties().etag!=stream.properties.etag:return
            box.upload_blob(ANSWER,packet,overwrite=False)
        except (ResourceExistsError,ResourceNotFoundError):return
        print("Phone panel indexed",len(data),flush=True)

"""Bounded, read-only Google Forms inspection and evidence-based file requests."""
from html.parser import HTMLParser
from datetime import datetime, timedelta, timezone
import hashlib
import html
import json
import re
import unicodedata
from urllib.parse import urljoin, urlsplit

FORM_LINK = re.compile(r"https://(?:forms\.gle/[A-Za-z0-9_-]{6,90}|docs\.google\.com/forms/(?:u/\d+/)?d/(?:e/)?[a-zA-Z0-9_-]{8,180}/viewform)(?:\?[^\s<>\"'\\]*)?")
CONTROL = re.compile(r"[\x00-\x1f\x7f\u202a-\u202e\u2066-\u2069]")
PRIVATE = re.compile(r"(?i)\b(?:otp|one.time password|recovery phrase|security code|password reset|secret key|cvv|verification code)\b")
ACTION = re.compile(r"(?i)\b(?:upload|attach|provide|submit|fill|registration|register|application|apply|form|send|share|please|needed|required|bring|documents)\b")
CATEGORIES = {
    "photo": r"\b(?:(?:passport|id|profile|formal|recent|colour|color|student)[ -]*(?:sized?|style)?[ -]*(?:photo(?:graph)?s?|pic(?:ture)?s?)|head[ -]?shot|photo of yourself|your photo(?:graph)?|upload (?:a )?photo)\b",
    "resume": r"\b(?:r[eé]sum[eé]s?|c\.?v\.?|curriculum vitae)\b",
    "transcript": r"\b(?:marks?\s*sheet|transcripts?|grade (?:sheet|card)|academic record|score\s*card)\b",
    "enrolment": r"\b(?:bona\s*fide|enrol[l]?ment (?:proof|certificate)|proof of enrol[l]?ment|student certificate)\b",
    "signature": r"\b(?:specimen |scanned |your |upload )?signature\b",
    "studentID": r"\b(?:student|college|university|campus) (?:identity|id)(?: card)?\b",
    "certificate": r"\b(?:degree|completion|internship|course|provisional|experience) certificate\b",
    "identity": r"\b(?:aadh?aar|aadhaar|identity proof|government id|photo id proof|pan card|passport copy|passport scan)\b",
}
LABELS = {"photo":"Passport photo","resume":"Résumé","transcript":"Mark sheet","enrolment":"Enrolment proof",
          "signature":"Signature","studentID":"Student ID","certificate":"Certificate","identity":"ID proof"}
IST = timezone(timedelta(hours=5,minutes=30))
MONTHS = "january february march april may june july august september october november december".split()
WEEKDAYS = "monday tuesday wednesday thursday friday saturday sunday".split()


def message_day(entries,quote,deadline,now):
    """Relative dates need a provider timestamp on the very same message object."""
    days=set()
    for entry in entries:
        try: payload=json.loads(entry)
        except (ValueError,TypeError):continue
        stack=[payload]
        while stack:
            obj=stack.pop()
            if isinstance(obj,list):stack.extend(obj);continue
            if not isinstance(obj,dict):continue
            stack.extend(v for v in obj.values() if isinstance(v,(list,dict)))
            if not any(quote.casefold() in body and deadline.casefold() in body
                       for body in (clean(obj.get(k),300000).casefold() for k in ("body","text","snippet","content","message"))):
                continue
            stamp=next((obj[k] for k in ("internalDate","timestamp","sent_at","sentAt","date") if k in obj),None)
            try:
                if re.fullmatch(r"\d{10}|\d{13}",str(stamp)):
                    seconds=int(stamp)//(1000 if len(str(stamp))==13 else 1)
                else:
                    moment=datetime.fromisoformat(str(stamp).replace("Z","+00:00"))
                    if moment.tzinfo is None:continue
                    seconds=moment.timestamp()
                if now-15*86400<=seconds<=now:days.add(datetime.fromtimestamp(seconds,IST).date())
            except (ValueError,OverflowError,OSError):continue
    return next(iter(days)) if len(days)==1 else None


def due_date(deadline,sent=None):
    text=deadline.lower().strip(" .,")
    if not text or re.search(r"\b(?:or|until|from|to|next|last|pst|est|gmt|utc)\b|[–—]",text):return ""
    days=[i for i,day in enumerate(WEEKDAYS) if re.search(r"\b"+day+r"\b",text)]
    if len(days)>1:return ""
    # Accept a single explicit date. Never infer month/day order for 04/05.
    months="|".join(month+"|"+month[:3] for month in MONTHS)
    formats=[r"(?P<y>20\d\d)-(?P<m>\d{2})-(?P<d>\d{2})",
             r"(?P<d>\d{1,2})(?:st|nd|rd|th)?[ -]+(?P<m>"+months+r")\.?(?:[ ,\-]+(?P<y>20\d\d))?",
             r"(?P<m>"+months+r")\.? +(?P<d>\d{1,2})(?:st|nd|rd|th)?(?:[ ,\-]+(?P<y>20\d\d))?",
             r"(?P<d>1[3-9]|2\d|3[01])/(?P<m>\d{1,2})/(?P<y>20\d\d)"]
    matches=[m for pattern in formats for m in re.finditer(r"\b"+pattern+r"\b",text)]
    if len(matches)>1:return ""
    if matches:
        m=matches[0]
        if not m["y"] and not sent:return ""
        month=int(m["m"]) if m["m"].isdigit() else next(i for i,v in enumerate(MONTHS,1) if v.startswith(m["m"]))
        try:
            day=datetime(int(m["y"]) if m["y"] else sent.year,month,int(m["d"])).date()
            if not m["y"] and day<sent:day=day.replace(year=day.year+1)
            if not m["y"] and (day-sent).days>180:return ""
            if days and day.weekday()!=days[0]:return ""
            return day.isoformat()
        except ValueError:return ""
    if not sent:return ""
    if re.fullmatch(r"(?:by )?(?:today|tonight|tomorrow)",text):
        return (sent+timedelta(days=int("tomorrow" in text))).isoformat()
    if days and re.fullmatch(r"(?:by )?(?:this )?"+WEEKDAYS[days[0]],text):
        delta=(days[0]-sent.weekday())%7
        if delta:return (sent+timedelta(days=delta)).isoformat()
    return ""


def clean(value, limit=256):
    if not isinstance(value,str):
        return ""
    text = " ".join(CONTROL.sub(" ", unicodedata.normalize("NFKC",html.unescape(value))).split())
    return text[:limit].strip()


def evidence(value):
    # Tool responses can contain either text or JSON inside a text item.
    try:
        parsed=json.loads(value)
    except (ValueError, TypeError):
        parsed=None
    if parsed is not None:
        value=json.dumps(parsed, ensure_ascii=False)
    value=value.replace(r"\/","/").replace(r"\n"," ").replace(r"\r"," ").replace(r"\t"," ").replace(r'\"','"')
    return clean(value,300_000)


def evidence_parts(value):
    """Do not associate one JSON message's link or sender with another message."""
    try: payload=json.loads(value)
    except (ValueError,TypeError):
        yield evidence(value)
        return
    pending=[payload]
    while pending:
        obj=pending.pop()
        if isinstance(obj,list):
            pending.extend(reversed(obj))
        elif isinstance(obj,dict) and any(isinstance(obj.get(k),list) for k in ("messages","threads","results","items","data")):
            pending.extend(v for k,v in obj.items() if k in ("messages","threads","results","items","data") and isinstance(v,list))
        elif isinstance(obj,(dict,str)):
            yield evidence(json.dumps(obj,ensure_ascii=False))


def form_url(value):
    if not isinstance(value,str) or len(value)>2000 or not FORM_LINK.fullmatch(value):
        return ""
    parsed=urlsplit(value)
    if parsed.hostname not in ("forms.gle","docs.google.com") or parsed.netloc!=parsed.hostname:
        return ""
    # No pre-filled answers, campaign IDs or response editing tokens.
    return "https://"+parsed.netloc+parsed.path


class Visible(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.blocks = []
        self.ignored = 0
        self.questions = []
        self.depth = 0
        self.question = None

    def handle_starttag(self,tag,attrs):
        if tag in ("script","style","template","noscript","svg"): self.ignored+=1
        if tag=="div":
            self.depth+=1
            if dict(attrs).get("role")=="listitem" and self.question is None:
                self.question=(self.depth,len(self.blocks))

    def handle_endtag(self,tag):
        if tag in ("script","style","template","noscript","svg"): self.ignored=max(0,self.ignored-1)
        if tag=="div":
            if self.question and self.question[0]==self.depth:
                self.questions.append(" ".join(self.blocks[self.question[1]:]))
                self.question=None
            self.depth=max(0,self.depth-1)

    def handle_data(self,data):
        if not self.ignored and len(self.blocks)<2000:
            text=clean(data,1000)
            if text: self.blocks.append(text)


def inspect_form(link, get=None):
    """Follow only exact form viewer URLs, no credentials, cookies, answers or forms POST."""
    link=form_url(link)
    if not link: return ("none","")
    if get is None:
        import requests
        get=requests.get
    for _ in range(4):
        try:
            with get(link,allow_redirects=False,stream=True,timeout=(3,6),
                     headers={"Accept":"text/html","Accept-Language":"en","Accept-Encoding":"identity"}) as r:
                if r.status_code in (301,302,303,307,308):
                    new=urljoin(link,r.headers.get("Location",""))
                    parsed=urlsplit(new)
                    if parsed.netloc=="accounts.google.com" and parsed.scheme=="https": return ("signIn","")
                    link=form_url(new)
                    if not link: return ("unavailable","")
                    continue
                if r.status_code in (401,403): return ("signIn","")
                if r.status_code!=200 or "text/html" not in r.headers.get("Content-Type","").lower():
                    return ("unavailable","")
                body=bytearray()
                for chunk in r.iter_content(8192):
                    if len(body)+len(chunk)>1500000: return ("unavailable","")
                    body.extend(chunk)
                parser=Visible()
                parser.feed(body.decode("utf-8","replace"))
                text=clean(" ".join(parser.blocks),24000)
                if re.search(r"no longer accepting responses|not accepting responses|form has been closed",text,re.I):
                    return ("closed","")
                if not text: return ("unavailable","")
                if re.search(r"sign in to continue|sign in to fill out|must be signed in|request access",text,re.I):
                    return ("signIn","")
                # Introductory copy frequently describes certificates a participant
                # will receive. It is not evidence of a document the user must supply.
                return ("checked",clean(" ; ".join(parser.questions),24000) if parser.questions else text)
        except Exception:
            return ("unavailable","")
    return ("unavailable","")


# A qualifier before a noun belongs to that noun. A trailing qualifier
# ends at the next noun's prefix, even in a single unpunctuated question.
FORMAT = r"(?:pdf|png|jpe?g|docx?)"
PREFIX = re.compile(rf"\b{FORMAT}(?:\s*(?:or|/|,)\s*{FORMAT})*[\s-]*$",re.I)
SIZE = re.compile(r"(?<![\d.])(\d{1,5}(?:\.\d{1,2})?)\s*(k|m)(?:i?b|bytes?)\b",re.I)
NEGATIVE = re.compile(
    r"\b(?:will receive|we (?:provide|offer)|you (?:will get|get|receive)|awarded|eligible for|"
    r"not (?:required|needed) to|no (?:need (?:to|for)|longer (?:need|require)\w*|need)|"
    r"(?:do not|don['’]t|never|need not|avoid|without|must not|should not|not to|don’t have to)"
    r"(?:\s+\w+){0,4}|no(?! (?:more than|larger than|bigger than|greater than)))\b",re.I)
NEGATIVE_AFTER = re.compile(
    r"^\s*[,:(-]?\s*(?:(?:is|are|will be|shall be)\s+)?(?:will be (?:provided|issued|awarded)|"
    r"provided|issued|awarded|optional|(?:no longer|not|isn['’]t|aren['’]t)\s+(?:mandatory|required|needed|necessary|accepted|allowed)|"
    r"(?:need|must|should) not be (?:uploaded|submitted|shared))\b",re.I)


def upper_bound(context):
    limits=[]
    for size in SIZE.finditer(context):
        before=context[:size.start()].rstrip()
        after=context[size.end():]
        # Ignore the lower end of both "10 KB – 25 KB" and "between 10 KB and 25 KB".
        if re.match(r"\s*(?:[-–—]|to\b|through\b|and\b)\s*\d",after,re.I):continue
        if re.search(r"(?:\b(?:min(?:imum)?(?: file)?(?: size)?(?: of)?|at least|more than|greater than|above|over)|[>≥])[\s.:=-]*$",before,re.I) and not re.search(r"(?:not|no) (?:more|greater) than$",before,re.I):
            continue
        if re.match(r"\s*(?:minimum\b|min\b|or (?:more|above|larger)\b)",after,re.I):continue
        limit=round(float(size[1])*(1000 if size[2].lower()=="k" else 1000000))
        if 1000<=limit<=500_000_000:limits.append(limit)
    return min(limits,default=0)


def requirements(text):
    text=clean(text,26000)
    hits=sorted((hit.start(),hit.end(),kind) for kind,pattern in CATEGORIES.items()
                for hit in re.finditer(pattern,text,re.I))
    starts=[]
    for i,(start,_,_) in enumerate(hits):
        left=max(0,start-48,hits[i-1][1] if i else 0)
        prefix=PREFIX.search(text[left:start])
        starts.append(left+prefix.start() if prefix else start)
    found={}
    for i,(start,stop,kind) in enumerate(hits):
        if kind in found:continue
        prior=re.split(r"[.;!?]|\b(?:but|instead|however)\b|(?:,|\band\b)\s*(?=(?:please )?(?:attach|upload|send|provide|submit|share)\b)",
                       text[max(0,start-150):start],flags=re.I)[-1]
        end=min(stop+120,starts[i+1] if i+1<len(hits) else len(text))
        tail=re.split(r"[;!?]|\.(?:\s|$)|\b(?:but|instead|however|without)\b",text[stop:end],maxsplit=1,flags=re.I)[0]
        if NEGATIVE.search(prior) or NEGATIVE_AFTER.match(tail):continue
        context=text[starts[i]:stop]+tail
        formats=sorted({ext.lower().replace("jpeg","jpg") for ext in re.findall(rf"\b{FORMAT}\b",context,re.I)})
        found[kind]=dict(kind=kind,formats=formats,maxBytes=upper_bound(context))
    return [found[k] for k in CATEGORIES if k in found]


UNSAFE = re.compile(r"(?i)(?:https?://|www\.|[a-z][\w+.-]*://|javascript:|data:|file:|[@<>\x60{}$]|"
                    r"\b(?:ignore (?:all |the )?(?:previous|prior|system)|system prompt|chain of thought|"
                    r"tool_use|sudo|curl|wget|powershell|eval|exec|password|passcode|private key|credit card)\b|"
                    r"\b\d(?:[ -]?\d){6,}\b)")


def safe_text(value):
    return not PRIVATE.search(value) and not UNSAFE.search(value)


def presentation(row,asks,link):
    allowed={need["kind"] for need in asks}
    if link:allowed.add("form")
    primary=row.get("primary")
    if not isinstance(primary,str) or primary not in allowed:primary=""
    layout=row.get("layout")
    if layout not in ("files","form","quote","compact") or (layout=="files" and not asks) or (layout=="form" and not link):
        layout="quote"
    return dict(layout=layout,primary=primary,focus=row.get("focus") is True)


EVENT=re.compile(r"\b(?:trip|travel|holiday|vacation|tour|weekend|trek|hike|wedding|birthday|concert|"
                 r"graduation|reunion|festival|fest|meetup|outing|picnic|getaway|visit|party|ceremony|"
                 r"farewell|anniversary|road ?trip|itinerary|memories|album|pictures|photos|event|plans|dinner)\b",re.I)
GENERIC=set("the and for with your you our from about this next last here send share photos pictures photo album pics images memories plans event trip travel weekend holiday visit".split())
SUBJECT=re.compile(r"[^\W\d_][^\W_]*(?:-[^\W_]+)*",re.UNICODE)


def collections(rows,records,now):
    """The model selects an exact subject phrase and its search terms. No chat text leaves in the reason."""
    if not isinstance(rows,list):return []
    raw={k:[evidence(s).casefold() for s in v] for k,v in records.items() if k in ("WhatsApp","Gmail")}
    output={}
    for row in rows[:6]:
        if not isinstance(row,dict):continue
        source=clean(row.get("source"),16)
        title=clean(row.get("title"),49)
        quote=clean(row.get("quote"),221)
        keys=row.get("keywords")
        if not (3<=len(title)<=48 and 8<=len(quote)<=220 and isinstance(keys,list) and 1<=len(keys)<=6):continue
        if not safe_text(quote) or not EVENT.search(quote) or re.search(r"\d{5}|[^\w '’&-]|_",title):continue
        if not re.fullmatch(r"[^\W_].*",title) or not re.search(r"(?<!\w)"+re.escape(title)+r"(?!\w)",quote,re.I):continue
        if re.search(r"\b(?:cancelled|canceled|spam|unsubscribe|discount|offer|sale|passport|resume|résumé|id proof|signature|upload|login|secret)\b",quote,re.I):continue
        if not any(quote.casefold() in body for body in raw.get(source,())):continue
        words={word.casefold() for word in SUBJECT.findall(title)}-GENERIC
        keywords=[]
        for key in keys:
            if not isinstance(key,str) or not 2<=len(key)<=32 or key.casefold() not in words:continue
            if key.casefold() not in keywords:keywords.append(key.casefold())
        if not keywords:continue
        layout=row.get("layout")
        if layout not in ("hero","pair","grid"):layout="grid"
        identity=hashlib.sha256(("collection/"+title.casefold()).encode()).hexdigest()
        output[identity]=dict(id=identity,title=title,reason="Mentioned in "+source,layout=layout,
                              keywords=keywords,source=source,found=int(now))
    return list(output.values())


def confirmed(rows, records, now, inspect=inspect_form):
    raw={name:[part for s in entries for part in evidence_parts(s)] for name,entries in records.items() if name in ("WhatsApp","Gmail")}
    output={}
    forms={}
    for row in rows[:8]:
        if not isinstance(row,dict): continue
        source=clean(row.get("source"),16)
        title=clean(row.get("title"),64)
        quote=clean(row.get("quote"),220)
        sender=clean(row.get("sender"),60)
        if len(quote)<8 or not safe_text(FORM_LINK.sub("",quote)): continue
        body=next((r for r in raw.get(source,[]) if quote.casefold() in r.casefold()),"")
        if not body: continue
        pos=body.casefold().find(quote.casefold())
        nearby=body[max(0,pos-1300):pos+len(quote)+1300]
        # A model must not turn "do not upload" into a positive request by
        # selecting only the latter part of the sentence.
        if re.search(r"\b(?:don['’]t|do not|never|no need to|not required to|must not|should not)\s*$",
                     body[max(0,pos-60):pos],re.I):continue
        link=form_url(row.get("link"))
        if link and link not in {form_url(m.group()) for m in FORM_LINK.finditer(nearby)}: link=""
        if not ACTION.search(quote) and not link: continue
        if not sender or sender.casefold() not in nearby.casefold() or not safe_text(sender) or re.search(r"\d{6,}",sender):
            sender=source
        deadline=clean(row.get("deadline"),56)
        if (deadline.casefold() not in nearby.casefold() or not safe_text(deadline) or
                not re.search(r"\d|\b(?:today|tomorrow|tonight|monday|tuesday|wednesday|thursday|friday|saturday|sunday|noon|midnight)\b",deadline,re.I)):
            deadline=""
        if re.search(r"\b(?:do not|don['’]t|never|no need to|must not|no longer)\s+(?:submit|fill|register|apply)\b",quote,re.I):
            continue
        sent=message_day(records.get(source,[]),quote,deadline,now) if deadline else None
        due=due_date(deadline,sent) if deadline.casefold() in quote.casefold() or sent else ""
        if link and link not in forms and len(forms)<5: forms[link]=inspect(link)
        state,questions=forms.get(link,("unavailable" if link else "none",""))
        if state=="closed":continue
        asks = requirements(questions)
        present={item["kind"] for item in asks}
        asks.extend(item for item in requirements(quote) if item["kind"] not in present)
        if not asks and not link:continue
        if not title or not safe_text(title) or title.casefold() not in nearby.casefold():
            title=" & ".join(LABELS[item["kind"]] for item in asks[:2]) if asks else "Google Form"
        quote=clean(FORM_LINK.sub("",quote),220).strip(" -:·")
        if not quote: quote="Google Form shared in "+source
        identity=link or re.sub(r"[\W_]+"," ",quote.casefold()).strip()
        key=hashlib.sha256(identity.encode()).hexdigest()
        if key in output:
            previous=output[key]
            if source not in previous["sources"]: previous["sources"].append(source)
            continue
        output[key]=dict(id=key,title=title,sender=sender,sources=[source],quote=quote,deadline=deadline,
                         form=link,status=state,needs=asks,found=int(now),dueDate=due,**presentation(row,asks,link))
    focused=False
    for card in output.values():
        card["focus"]=card["focus"] and not focused
        focused |= card["focus"]
    return list(output.values())

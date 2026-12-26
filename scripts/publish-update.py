"""Publish signed, content-addressed builds to the owner's private Azure channels.
Never include an Azure credential, update private key or APK signing key in git.
"""
import argparse
import base64
import datetime as dt
from email.utils import format_datetime
import hashlib
import json
import os
from pathlib import Path
import plistlib
import re
import subprocess
import tempfile
from xml.sax.saxutils import escape, quoteattr
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
STORE = Path(os.environ.get("POCKET_RELEASE_HOME", Path.home() / ".local/share/pocket-tools"))
KEYS = STORE / "signing"
NAMES = {"bar":"Pocket-Bar-macOS.zip","sift":"Sift-macOS.zip","full":"Pocket.apk","lite":"Pocket-Lite.apk"}
BASE = "dev.dheeraj.pocket"


def run(*args, data=None):
    return subprocess.check_output([str(arg) for arg in args], input=data)


def mac(edition, archive, file_id, notes, url, scratch):
    label = "Sift" if edition == "sift" else "Pocket Bar"
    identifier = "dev.dheeraj.sift" if edition == "sift" else BASE + ".bar"
    folder = "Sift" if edition == "sift" else "Mac"
    signer, = (ROOT / folder / ".build/artifacts").glob("*/Sparkle/bin/sign_update")
    key = KEYS / (edition + ".ed")
    with ZipFile(archive) as z:
        info = plistlib.loads(z.read(label + ".app/Contents/Info.plist"))
    version, code = info["CFBundleShortVersionString"], int(info["CFBundleVersion"])
    assert info["CFBundleIdentifier"] == identifier
    assert info["SUPublicEDKey"] == (KEYS / (edition + ".pub")).read_text().strip()
    assert info["SUFeedURL"] == url(edition + ".xml")
    assert info["SURequireSignedFeed"] and info["SUVerifyUpdateBeforeExtraction"]
    run("ditto","-x","-k",archive,scratch)
    run("codesign","--verify","--strict","--deep",scratch / (label + ".app"))
    name = f"{edition}-{code}-{file_id[:16]}.zip"
    sig = run(signer,"--ed-key-file",key,"-p",archive).decode().strip()
    run(signer,"--ed-key-file",key,"--verify",archive,sig)
    date = format_datetime(dt.datetime.now(dt.timezone.utc),usegmt=True)
    # Never use unsigned external HTML in the updater.
    feed = scratch / (edition + ".xml")
    feed.write_text(f"""<?xml version="1.0" encoding="utf-8"?>
<rss version="2.0" xmlns:sparkle="http://www.andymatuschak.org/xml-namespaces/sparkle">
<channel>
<title>{label}</title>
<item>
<title>{label} {escape(version)}</title>
<pubDate>{date}</pubDate>
<sparkle:version>{code}</sparkle:version>
<sparkle:shortVersionString>{escape(version)}</sparkle:shortVersionString>
<sparkle:minimumSystemVersion>{escape(info["LSMinimumSystemVersion"])}</sparkle:minimumSystemVersion>
<description sparkle:format="plain-text">{escape(notes)}</description>
<enclosure url={quoteattr(url(name))} length="{archive.stat().st_size}" type="application/octet-stream" sparkle:edSignature={quoteattr(sig)} />
</item>
</channel>
</rss>
""")
    run(signer,"--ed-key-file",key,feed)
    run(signer,"--ed-key-file",key,"--verify",feed)
    return name, feed, version, code


def android(edition, archive, file_id, notes, scratch):
    tools = Path(os.environ.get("ANDROID_HOME", Path.home() / "Library/Android/sdk")) / "build-tools/36.0.0"
    run(tools / "apksigner","verify","--verbose",archive)
    output = run(tools / "aapt2","dump","badging",archive).decode()
    package, number, version = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'",output).groups()
    assert package == BASE + (".lite" if edition == "lite" else "")
    minimum = int(re.search(r"(?m)^(?:minS|s)dkVersion:'(\d+)'",output).group(1))
    record = dict(schema=1,app=package,version=version,code=int(number),bytes=archive.stat().st_size,
                  minApi=minimum,abi="arm64-v8a" if edition == "full" else "universal",sha256=file_id,notes=notes)
    raw = json.dumps(record,separators=(",",":"),sort_keys=True).encode()
    key = KEYS / "android.pem"
    public = run("openssl","pkey","-in",key,"-pubout","-outform","DER")
    assert base64.b64encode(public) == (KEYS / "android.pub").read_bytes().strip()
    signature = run("openssl","dgst","-sha256","-sign",key,data=raw)
    pub = scratch / "pub.pem"
    pub.write_bytes(run("openssl","pkey","-in",key,"-pubout"))
    sig = scratch / "sig"
    sig.write_bytes(signature)
    run("openssl","dgst","-sha256","-verify",pub,"-signature",sig,data=raw)
    name = f"{edition}-{number}-{file_id[:16]}.apk"
    feed = scratch / (edition + ".json")
    feed.write_text(json.dumps(dict(payload=base64.b64encode(raw).decode(),signature=base64.b64encode(signature).decode())))
    return name, feed, version, int(number)


def publish(edition, build, notes, upload):
    feed_config = json.loads((STORE / "feeds.json").read_bytes())
    account = feed_config["account"]
    role = "sift" if edition == "sift" else "apps"
    container = feed_config["prefix"] + "-" + role
    def url(name):
        return f"https://{account}.blob.core.windows.net/{container}/{name}?" + feed_config[role]

    def retrieve(name):
        # Keep read permissions out of command arguments and logs.
        return run("curl","--silent","--show-error","--fail","--max-time","180","--config","-",
                   data=('url = "' + url(name) + '"\n').encode())

    def transfer(file, name, content_type, overwrite=False):
        # Ask Azure for a narrow, short upload permission on this one object.
        # The subscription Owner need not have a permanent data-plane role.
        resource = json.loads((STORE / "host.json").read_bytes())["resource"]
        expiry = dt.datetime.now(dt.timezone.utc) + dt.timedelta(minutes=15)
        settings = dict(canonicalizedResource=f"/blob/{account}/{container}/{name}", signedResource="b",
                        signedPermission="cw" if overwrite else "c",signedProtocol="https",
                        signedExpiry=expiry.strftime("%Y-%m-%dT%H:%M:%SZ"))
        endpoint = f"https://management.azure.com{resource}/listServiceSas?api-version=2025-06-01"
        sas = json.loads(run("az","rest","-m","post","-u",endpoint,"--body",json.dumps(settings),
                             "-o","json","--only-show-errors"))["serviceSasToken"].lstrip("?")
        target = url(name).split("?")[0] + "?" + sas
        cache = "no-store" if overwrite else "private, max-age=86400"
        args = [] if overwrite else ["-H","If-None-Match: *"]
        code = run("curl","-sS","--max-time","300","--config","-","-o","/dev/null","-w","%{http_code}",
                   "-H","x-ms-blob-type: BlockBlob","-H","x-ms-version: 2023-11-03","-H","Content-Type: " + content_type,
                   "-H","x-ms-blob-cache-control: " + cache,*args,"-T",file,data=('url = "' + target + '"\n').encode())
        if code != b"201" and (overwrite or code not in (b"409",b"412")):
            raise SystemExit("Storage rejected upload with status " + code.decode())
        if hashlib.sha256(retrieve(name)).digest() != hashlib.sha256(file.read_bytes()).digest():
            raise SystemExit("Retrieved asset does not match signed local bytes. Stopping.")
        print("Read back and verified", name, flush=True)

    archive = build / NAMES[edition]
    digest = hashlib.sha256(archive.read_bytes()).hexdigest()
    with tempfile.TemporaryDirectory() as temp:
        if edition in ("sift","bar"):
            name, feed, version, number = mac(edition,archive,digest,notes,url,Path(temp))
            mime = "application/zip"
        else:
            name, feed, version, number = android(edition,archive,digest,notes,Path(temp))
            mime = "application/vnd.android.package-archive"
        print("Signed",edition,version,"build",number,"sha256",digest,flush=True)
        if upload:
            transfer(archive,name,mime)
            transfer(feed,feed.name,"application/xml" if feed.suffix == ".xml" else "application/json",True)


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser()
    parser.add_argument("edition",nargs="+",choices=NAMES.keys())
    parser.add_argument("--build",default=ROOT / "dist",type=Path)
    parser.add_argument("--notes",required=True)
    parser.add_argument("--publish",action="store_true")
    args = parser.parse_args()
    if not 1 <= len(args.notes.strip()) <= 650:
        parser.error("Use short release notes")
    for edition in args.edition:
        publish(edition,args.build,args.notes,args.publish)

if __name__ == "__main__":
    main()

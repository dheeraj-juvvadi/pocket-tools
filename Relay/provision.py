"""Create isolated containers and restricted service SASs using an existing Azure login.

Run only on the owner's Mac. The VM uses its own managed identity.
"""
import argparse
import datetime as dt
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
from urllib.parse import parse_qs

ROOT = Path.home() / ".local/share/pocket-tools"
DESK = Path.home() / "Library/Application Support/dev.dheeraj.sift/Pocket"

def save(path, value):
    path.parent.mkdir(mode=0o700, exist_ok=True, parents=True)
    tmp = path.with_suffix(".new")
    with tmp.open("x", encoding="utf-8") as out:
        json.dump(value, out, separators=(",", ":"))
    os.replace(tmp, path)

def cli(*args):
    return json.loads(subprocess.check_output(["az", *args, "--only-show-errors", "-o", "json"]))

def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser()
    parser.add_argument("account")
    args = parser.parse_args()
    account = args.account
    if not re.fullmatch("[a-z0-9]{3,24}", account):
        parser.error("Expected a storage account name")
    hostfile = ROOT / "host.json"
    resource = cli("storage", "account", "show", "-n", account, "--query", "id")
    if hostfile.exists():
        host = json.loads(hostfile.read_text())
        if host["account"] != account or host["resource"] != resource:
            parser.error("This Mac already points at another storage account")
    else:
        host = dict(account=account, prefix="pk-" + secrets.token_hex(7), resource=resource)
        save(hostfile, host)
    prefix = host["prefix"]
    expiry = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=365 * 3)).strftime("%Y-%m-%dT%H:%M:%SZ")
    issued = {}
    for role, permission in [("desk", "rcwd"), ("hub", "r"), ("apps", "r"), ("sift", "r")]:
        name = prefix + "-" + role
        cli("storage", "container", "create", "--auth-mode", "login", "--account-name", account,
            "--name", name, "--public-access", "off")
        settings = {"canonicalizedResource": f"/blob/{account}/{name}", "signedResource": "c",
                    "signedPermission": permission, "signedProtocol": "https", "signedExpiry": expiry}
        endpoint = f"https://management.azure.com{resource}/listServiceSas?api-version=2025-06-01"
        sas = cli("rest", "-m", "post", "-u", endpoint, "--body", json.dumps(settings))["serviceSasToken"].lstrip("?")
        parsed = parse_qs(sas)
        if any(parsed.get(k) != [v] for k,v in {"sp":permission, "sr":"c", "spr":"https"}.items()) or "sig" not in parsed:
            raise RuntimeError("Unexpected scope. Credentials not installed.")
        issued[role] = sas
        print("Prepared private container", role, "access", permission, flush=True)
    common = {"account": account, "prefix": prefix}
    save(DESK / "Relay.json", dict(common, owner=issued["desk"], reader=issued["hub"]))
    save(ROOT / "feeds.json", dict(common, apps=issued["apps"], sift=issued["sift"]))
    print("Installed the restricted owner configuration. Renew before", expiry)

if __name__ == "__main__":
    main()

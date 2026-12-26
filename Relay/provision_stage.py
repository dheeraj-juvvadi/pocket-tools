"""Set up the private, temporary Azure Files transfer buffer on the owner's Mac.

Only for an existing standard, pay-as-you-go StorageV2 account. No new disk,
network endpoint, public ACL, billing tier or changes to retention settings.
A dedicated 1 GiB quota is an upper bound. Normally one <=8 MiB file exists.
"""
import argparse
import datetime as dt
import json
import os
import re
import subprocess
from urllib.parse import parse_qs

from provision import ROOT, DESK, cli, save

API = "?api-version=2025-06-01"


def validate(config, host):
    if config.get("account") != host["account"] or config.get("prefix") != host["prefix"]:
        raise RuntimeError("Stage belongs to another account")
    for key, permission in (("reader", "r"), ("writer", "cwd")):
        parsed = parse_qs(config[key], strict_parsing=True)
        if any(parsed.get(k) != [v] for k, v in {"sp": permission, "sr": "s", "spr": "https"}.items()) or "sig" not in parsed:
            raise RuntimeError("Unexpected SAS scope")


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser()
    parser.add_argument("--install", action="store_true")
    parser.add_argument("--renew", action="store_true")
    args = parser.parse_args()
    host = json.loads((ROOT / "host.json").read_bytes())
    owner = json.loads((DESK / "Relay.json").read_bytes())
    account, prefix = host["account"], host["prefix"]
    if (not re.fullmatch("[a-z0-9]{3,24}", account) or not re.fullmatch("pk-[a-f0-9]{14}", prefix)
            or (account, prefix) != (owner["account"], owner["prefix"])):
        raise RuntimeError("Unknown relay")
    info = cli("storage", "account", "show", "-n", account, "--query", "{id:id,kind:kind,sku:sku.name}")
    if info != dict(id=host["resource"], kind="StorageV2", sku="Standard_LRS"):
        raise RuntimeError("Expected the existing Standard LRS account")
    endpoint = "https://management.azure.com" + info["id"]
    url = endpoint + "/fileServices/default/shares"
    name = prefix + "-stage"
    target = url + "/" + name + API
    listing = cli("rest", "-m", "get", "-u", url + API)
    share = next((s for s in listing["value"] if s["name"] == name), None)
    path = DESK / "Stage.json"
    print("Private transfer share present:", bool(share), "settings installed:", path.exists(), flush=True)
    if path.exists():
        validate(json.loads(path.read_bytes()), host)
    if share is None:
        if not args.install or path.exists() or listing.get("nextLink"):
            return
        body = {"properties": {"shareQuota": 1, "accessTier": "TransactionOptimized", "enabledProtocols": "SMB",
                               "metadata": {"usage": "pocketciphertext"}}}
        share = cli("rest", "-m", "put", "-u", target, "--headers", "If-None-Match=*", "--body", json.dumps(body))
    properties = share["properties"]
    if "metadata" not in properties:
        properties = cli("rest", "-m", "get", "-u", target)["properties"]
    if (properties["shareQuota"] != 1 or properties["accessTier"] != "TransactionOptimized"
            or properties.get("metadata", {}).get("usage") != "pocketciphertext"):
        raise RuntimeError("Unexpected transfer share configuration. No credentials issued.")
    print("Verified transaction-optimized share, quota 1 GiB.")
    if (not args.install and not args.renew) or (path.exists() and not args.renew):
        return
    expiry = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=365 * 3)).strftime("%Y-%m-%dT%H:%M:%SZ")
    config = dict(account=account, prefix=prefix)
    for role, access in (("writer", "cwd"), ("reader", "r")):
        request = dict(canonicalizedResource=f"/file/{account}/{name}", signedResource="s",
                       signedPermission=access, signedProtocol="https", signedExpiry=expiry)
        config[role] = cli("rest", "-m", "post", "-u", endpoint + "/listServiceSas" + API,
                           "--body", json.dumps(request))["serviceSasToken"].lstrip("?")
    validate(config, host)
    save(path, config)
    print("Private HTTPS transfer settings installed. Renew before", expiry)


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as exc:
        raise SystemExit(f"Azure command failed ({exc.returncode}).") from None

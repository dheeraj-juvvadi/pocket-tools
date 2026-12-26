"""Install the broker using Azure Run Command. Requires a VM with Python 3 + venv,
an existing Storage Blob Data Contributor managed identity and outbound HTTPS.
"""
from argparse import ArgumentParser
import base64
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parent

def main():
    p = ArgumentParser()
    p.add_argument("--group", required=True)
    p.add_argument("--vm", required=True)
    args = p.parse_args()
    host = json.loads((Path.home() / ".local/share/pocket-tools/host.json").read_bytes())
    account, prefix = host["account"], host["prefix"]
    if not re.fullmatch("[a-z0-9]{3,24}", account) or not re.fullmatch("pk-[a-f0-9]{14}", prefix):
        p.error("Invalid host configuration")
    vm = ["--resource-group", args.group, "--name", args.vm]
    resource = subprocess.check_output(["az", "vm", "show", *vm, "--query", "id", "-o", "tsv"]).decode()
    if resource.split("/")[2] != host["resource"].split("/")[2]:
        p.error("VM and storage subscriptions do not match")
    shell = """#!/bin/sh
set -eu
export HOME=/root
if ! id -u pocket-link >/dev/null 2>&1; then
    useradd --system --home-dir /var/lib/pocket-link --no-create-home --shell /usr/sbin/nologin pocket-link
fi
if ! id -u pocket-sort >/dev/null 2>&1; then
    useradd --system --home-dir /var/lib/pocket-sort --no-create-home --shell /usr/sbin/nologin pocket-sort
fi
install -o root -g root -m 755 -d /opt/pocket-link
if [ ! -x /opt/pocket-link/venv/bin/python ]; then python3 -m venv /opt/pocket-link/venv; fi
cd /opt/pocket-link
stage="$(mktemp -d /opt/pocket-link/.deploy.XXXXXX)"
trap 'rm -rf "$stage"' EXIT
"""
    for file in ["agent.py", "album.py", "model_policy.py", "ready.py", "ready_reader.py", "requests_index.py", "photo_index.py", "vision.py", "phone_vision.py", "pocket-link.service", "requirements.txt", "sorter.py", "pocket-sort.service"]:
        content = (ROOT / file).read_bytes()
        data = base64.b64encode(content).decode()
        check = hashlib.sha256(content).hexdigest()
        shell += f"echo '{data}' | base64 -d > \"$stage/{file}\"\n"
        shell += f"echo \"{check}  $stage/{file}\" | sha256sum -c -\n"
    shell += f"""printf 'POCKET_ACCOUNT=%s\\nPOCKET_PREFIX=%s\\n' '{account}' '{prefix}' > "$stage/pocket-link.env"
./venv/bin/python -m pip --disable-pip-version-check --no-cache-dir -q install --only-binary=:all: -r "$stage/requirements.txt"
./venv/bin/python -m pip check
./venv/bin/python -m py_compile "$stage"/*.py
for part in model_policy ready ready_reader requests_index photo_index vision phone_vision; do
    install -m 644 "$stage/$part.py" "./$part.new"
    mv "./$part.new" "./$part.py"
done
install -m 644 "$stage/album.py" ./album.new
mv album.new album.py
install -m 644 "$stage/sorter.py" ./sorter.new
mv sorter.new sorter.py
install -m 644 "$stage/pocket-sort.service" /etc/systemd/system/pocket-sort.service
install -m 644 "$stage/agent.py" ./next.py
mv next.py agent.py
install -m 600 "$stage/pocket-link.env" /etc/pocket-link.env
install -m 644 "$stage/pocket-link.service" /etc/systemd/system/pocket-link.service
systemctl daemon-reload
systemctl enable pocket-link.service pocket-sort.service
systemctl restart pocket-link.service pocket-sort.service
systemctl is-active pocket-link.service
systemctl is-active pocket-sort.service
echo POCKET_LINK_RUNNING
"""
    with tempfile.NamedTemporaryFile(mode="w", suffix=".sh") as temp:
        temp.write(shell)
        temp.flush()
        result = subprocess.check_output(["az","vm","run-command","invoke",*vm,"--command-id","RunShellScript",
            "--scripts","@" + temp.name,"--only-show-errors","--query","value[].message","-o","tsv"]).decode()
        print(result)
        if "POCKET_LINK_RUNNING" not in result:
            raise SystemExit("VM installation did not finish")

if __name__ == "__main__":
    main()

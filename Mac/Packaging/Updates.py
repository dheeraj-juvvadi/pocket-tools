"""Embed Sparkle's signed framework and the release channel, if configured."""
import base64
import json
import os
from pathlib import Path
import plistlib
import re
import subprocess
import sys

package, target = map(Path, sys.argv[1:3])
artifacts = package / ".build/artifacts"
sparkle, = artifacts.glob("*/Sparkle/Sparkle.xcframework/macos-*/Sparkle.framework")
contents = target / "Contents"
destination = contents / "Frameworks/Sparkle.framework"
destination.parent.mkdir(exist_ok=True)
subprocess.run(["ditto", "--norsrc", sparkle, destination], check=True)
subprocess.run(["codesign", "--verify", "--strict", "--deep", destination], check=True)
license_file = sparkle.parents[2] / "LICENSE"
(contents / "Resources/Sparkle-LICENSE.txt").write_bytes(license_file.read_bytes())

plist = contents / "Info.plist"
info = plistlib.loads(plist.read_bytes())
root = Path(os.environ.get("POCKET_RELEASE_HOME", Path.home() / ".local/share/pocket-tools"))
channel = root / "feeds.json"
if channel.is_file():
    feed = json.loads(channel.read_bytes())
    slug, role = {"dev.dheeraj.pocket.bar": ("bar", "apps"), "dev.dheeraj.sift": ("sift", "sift")}[info["CFBundleIdentifier"]]
    public = (root / "signing" / (slug + ".pub")).read_text().strip()
    assert len(base64.b64decode(public,validate=True)) == 32
    assert re.fullmatch("[a-z0-9]{3,24}",feed["account"]) and re.fullmatch("pk-[0-9a-f]{14}",feed["prefix"])
    url = "https://{account}.blob.core.windows.net/{prefix}-".format(**feed) + role + "/" + slug + ".xml?" + feed[role]
    info.update(SUFeedURL=url, SUPublicEDKey=public, SUEnableAutomaticChecks=True,
                SUAllowsAutomaticUpdates=False, SUAutomaticallyUpdate=False,
                SUVerifyUpdateBeforeExtraction=True, SURequireSignedFeed=True,
                SUSendProfileInfo=False, SUShowReleaseNotes=True)
    plist.write_bytes(plistlib.dumps(info))
    print("Configured signed updates for", slug)
else:
    print("Local build without a release channel")

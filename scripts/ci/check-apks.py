"""Check the actual deliverables after Android's packaging and resource shrinking."""

from pathlib import Path
from zipfile import ZipFile


def check_apk(edition: str, build: str, extractor: bytes) -> None:
    outputs = Path("app/build/outputs")
    folder = outputs / "apk" / edition / build
    pattern = "*-unsigned.apk" if build == "release" else "*.apk"
    apks = list(folder.glob(pattern))
    if len(apks) != 1:
        raise SystemExit(f"Expected one {pattern} in {folder}, found {len(apks)}")
    if build == "release":
        mapping = outputs / "mapping" / f"{edition}Release" / "mapping.txt"
        if not mapping.is_file() or not mapping.stat().st_size:
            raise SystemExit(f"Missing R8 mapping for {edition} release")

    with ZipFile(apks[0]) as apk:
        manifest = apk.read("AndroidManifest.xml")
        # AAPT can store its string pool as UTF-8 or UTF-16. Check the merged
        # manifest in the APK to catch accidental permissions from dependencies.
        for permission in ("REQUEST_INSTALL_PACKAGES", "BIND_NOTIFICATION_LISTENER_SERVICE",
                           "BIND_ACCESSIBILITY_SERVICE", "READ_SMS", "RECEIVE_SMS"):
            if any(("android.permission." + permission).encode(codec) in manifest
                   for codec in ("utf-8", "utf-16-le")):
                raise SystemExit(f"Unexpected permission in {edition} {build}: {permission}")
        libs = [
            name for name in apk.namelist()
            if name.startswith("lib/") and name.endswith(".so")
        ]
        abis = {name.split("/")[1] for name in libs}
        # R8 may shorten the path of a raw resource. Compare its contents instead.
        pinned = any(
            apk.read(entry) == extractor for entry in apk.infolist()
            if entry.file_size == len(extractor)
        )
        bundled_reader = any(name.startswith("assets/mlkit-google-ocr-models/") for name in apk.namelist())
        if bundled_reader != (edition == "full"):
            raise SystemExit(f"Wrong text recognition configuration in {edition}")
        if {"assets/colour-test.mp4", "assets/portrait-test.mp4"}.intersection(apk.namelist()):
            raise SystemExit("Test media must stay out of the app")
        if edition == "full":
            if abis != {"arm64-v8a"}:
                raise SystemExit(f"Expected only arm64-v8a in Full, found {sorted(abis)}")
            if "lib/arm64-v8a/libpython.so" not in libs or not pinned:
                raise SystemExit("Full must contain Python and the pinned yt-dlp")
        else:
            if pinned or any(name.endswith("/libpython.so") for name in libs):
                raise SystemExit("Lite unexpectedly contains the Full media runtime")
            if abis and not {"arm64-v8a", "x86_64"} <= abis:
                raise SystemExit(f"Lite does not support both arm64-v8a and x86_64: {sorted(abis)}")
    print(f"{apks[0].name}: {apks[0].stat().st_size / 1_048_576:.2f} MiB, {', '.join(sorted(abis)) or 'no native libraries'}")


if __name__ == "__main__":
    payload = Path("app/src/full/res/raw/ytdlp").read_bytes()
    check_apk("lite", "debug", payload)
    check_apk("lite", "release", payload)
    check_apk("full", "release", payload)

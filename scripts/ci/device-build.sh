#!/usr/bin/env bash
# Only retry downloads before a device is started. An assertion failure must
# always fail the job, and an emulator should never compete with a cold build.
set -euo pipefail
cd "$(dirname "$0")/../../Android"
log="$(mktemp)"
trap 'rm -f "$log"' EXIT
for attempt in 1 2 3; do
    if ./gradlew --no-daemon --no-scan --console=plain :app:assembleLiteDebug :app:assembleLiteDebugAndroidTest 2>&1 | tee "$log"; then
        exit 0
    fi
    if (( attempt == 3 )) || ! grep -Eq 'Received status code (429|502|503|504) from server' "$log"; then
        exit 1
    fi
    echo "Dependency service unavailable. Retrying the APK build after a short backoff."
    sleep "$((attempt * 20))"
done

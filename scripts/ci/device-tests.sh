#!/usr/bin/env bash
# Keep the connected-test log outside Gradle's outputs, so a runner that
# loses its emulator can be diagnosed after teardown.
set -euo pipefail
log="${RUNNER_TEMP:?}/pocket-instrumentation.log"
if [[ "$1" == check-retry ]]; then
    exec python3 "$(dirname "$0")/device_retry.py" "$log"
fi

case "$1" in
    package|notPackage) ;;
    *) exit 2 ;;
esac
cd "$(dirname "$0")/../../Android"
# APK compilation ran before the AVD booted. Limit the concurrent host
# work and compiler memory while the emulator is rendering test frames.
./gradlew --no-daemon --no-scan --console=plain --max-workers=1 \
    '-Dorg.gradle.jvmargs=-Xmx1800m -Dfile.encoding=UTF-8 -XX:MaxMetaspaceSize=640m -XX:ActiveProcessorCount=2' \
    :app:connectedLiteDebugAndroidTest \
    "-Pandroid.testInstrumentationRunnerArguments.$1=dev.dheeraj.pocket.sync" 2>&1 | tee "$log"

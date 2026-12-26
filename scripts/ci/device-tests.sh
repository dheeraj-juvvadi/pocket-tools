#!/usr/bin/env bash
# Keep the connected-test log outside Gradle's outputs, so a runner that
# loses its emulator before the first result can be diagnosed after teardown.
set -euo pipefail
log="${RUNNER_TEMP:?}/pocket-instrumentation.log"
if [[ "$1" == check-retry ]]; then
    if [[ -s "$log" ]] &&
       grep -Eq "AdbCommandRejectedException: (device offline|device 'emulator-[0-9]+' not found)" "$log" &&
       grep -Eq 'Test run failed to complete\. Expected [1-9][0-9]* tests, received 0([^0-9]|$)' "$log" &&
       ! grep -Eq 'AssertionError|AssertionFailedError|FATAL EXCEPTION|Process crashed|INSTRUMENTATION_STATUS_CODE: -2|Tests run: [1-9]|received [1-9][0-9]*$' "$log"; then
        echo 'The emulator went offline before reporting any tests. Starting a fresh AVD once.'
        exit 0
    fi
    echo 'The test failure was not an early device disconnect. See the first attempt.' >&2
    exit 1
fi

case "$1" in
    package|notPackage) ;;
    *) exit 2 ;;
esac
cd "$(dirname "$0")/../../Android"
./gradlew --no-daemon --no-scan --console=plain :app:connectedLiteDebugAndroidTest \
    "-Pandroid.testInstrumentationRunnerArguments.$1=dev.dheeraj.pocket.sync" 2>&1 | tee "$log"

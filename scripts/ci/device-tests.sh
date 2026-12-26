#!/usr/bin/env bash
# Keep the connected-test log outside Gradle's outputs, so a runner that
# loses its emulator can be diagnosed after teardown.
set -euo pipefail
log="${RUNNER_TEMP:?}/pocket-instrumentation.log"
if [[ "$1" == check-retry ]]; then
    exec python3 "$(dirname "$0")/device_retry.py" "$log"
fi

sync=dev.dheeraj.pocket.sync
ready=$sync.ReadyAgendaAndroidTest
option=-Pandroid.testInstrumentationRunnerArguments
case "$1" in
    gallery) filters=("$option.package=$sync" "$option.notClass=$ready") ;;
    ready) filters=("$option.class=$ready") ;;
    tools) filters=("$option.notPackage=$sync") ;;
    *) exit 2 ;;
esac
cd "$(dirname "$0")/../../Android"
if [[ "$1" == ready && -n "${GITHUB_ACTIONS:-}" ]]; then
    # An AVD that exits abruptly takes its device logs with it. Save only
    # diagnostics from the synthetic calendar test, never connector output.
    device_log="$RUNNER_TEMP/pocket-ready-device.log"
    adb logcat -T 1 -v brief -s ReadyTest:I AndroidRuntime:E OpenGLRenderer:E HWUI:E EGL_emulation:E libc:F >"$device_log" 2>&1 &
    reader=$!
    report_ready() {
        local status=$?
        kill "$reader" 2>/dev/null || true
        if (( status != 0 )); then
            tail -n 50 "$device_log" || true
            free -m || true
            if [[ -r /sys/fs/cgroup/memory.events ]]; then cat /sys/fs/cgroup/memory.events; fi
            df -h "$RUNNER_TEMP" || true
        fi
        return "$status"
    }
    trap report_ready EXIT
fi
# APK compilation ran before the AVD booted. Limit the concurrent host
# work and compiler memory while the emulator is rendering test frames.
./gradlew --no-daemon --no-scan --console=plain --max-workers=1 \
    '-Dorg.gradle.jvmargs=-Xmx1800m -Dfile.encoding=UTF-8 -XX:MaxMetaspaceSize=640m -XX:ActiveProcessorCount=2' \
    :app:connectedLiteDebugAndroidTest "${filters[@]}" 2>&1 | tee "$log"

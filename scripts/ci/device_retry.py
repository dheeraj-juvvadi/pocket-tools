"""Decide when Gradle lost its device without a failing test result."""

import re
import sys
from pathlib import Path

DISCONNECT = r"com\.android\.ddmlib\.AdbCommandRejectedException: device (?:offline|'emulator-\d+' not found)"


def lost_emulator(log: str) -> bool:
    log = re.sub(r"\x1b\[[0-9;]*m", "", log).replace("\r", "")
    run = re.findall(r"Test run failed to complete\. Expected (\d+) tests, received (\d+)\b", log)
    if len(run) != 1 or not re.search(DISCONNECT, log):
        return False
    expected, received = map(int, run[0])
    if received >= expected or re.search(
        r"Assertion(?:Failed)?Error|FATAL EXCEPTION|[Pp]rocess crash|ANR in |INSTRUMENTATION_STATUS_CODE: -[12]"
        r"|Tests run: [1-9]|Java heap space|OutOfMemoryError|Test timed out|TimeoutException", log
    ):
        return False
    # UTP marks the in-flight case FAILED even when it never received a
    # result. Only treat that marker as transport loss if all returned cases
    # passed, and the next diagnostic is loss of the AVD itself.
    failures = list(re.finditer(r"^.+ > .+\[.+\] FAILED[ \t]*$", log, re.MULTILINE))
    if not failures:
        return received == 0
    if len(failures) != 1:
        return False
    before, after = log[:failures[0].start()], log[failures[0].end():]
    # Gradle may reprint its task heading after the last progress report.
    # Do not ignore any other intervening lines, including application output.
    progress = re.search(rf"Tests (\d+)/{expected} completed\. \((\d+) skipped\) \(0 failed\)\s*"
                         r"(?:^> Task :app:connectedLiteDebugAndroidTest\s*)?\Z", before, re.MULTILINE)
    if not progress:
        return False
    # The incomplete-run diagnostic excludes skipped cases, while Gradle's
    # progress count includes them. Confirm every skip in the test output.
    completed, skipped = map(int, progress.groups())
    if completed >= expected or completed - skipped != received or skipped != len(
        re.findall(r"^.+ > .+\[.+\] SKIPPED[ \t]*$", before, re.MULTILINE)
    ):
        return False
    if re.search(r"\([1-9]\d* failed\)", before):
        return False
    return bool(re.match(r"\s*Failed to retrieve additional test outputs from device\.\s*" + DISCONNECT, after))


if __name__ == "__main__":
    file = Path(sys.argv[1])
    if not file.is_file() or not lost_emulator(file.read_text(errors="replace")):
        raise SystemExit("No confirmed emulator loss without a test failure. See the first attempt.")
    print("The emulator disconnected mid-run. Repeating the entire suite once on a new AVD.")

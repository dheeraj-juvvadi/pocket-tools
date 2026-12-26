import unittest
from device_retry import lost_emulator


def disconnected(count=1):
    return f"""
test(AVD) - 15 Tests {count}/48 completed. (0 skipped) (0 failed)

example.Suite > calendar[test(AVD) - 15] \x1b[31mFAILED \x1b[0m

Failed to retrieve additional test outputs from device.
com.android.ddmlib.AdbCommandRejectedException: device offline
test(AVD) - 15 Tests {count+1}/48 completed. (0 skipped) (1 failed)
Test run failed to complete. Expected 48 tests, received {count}
"""


class DisconnectTests(unittest.TestCase):
    def test_interrupted_case_never_reported_a_failure(self):
        for count in (0, 1, 12, 47):
            self.assertTrue(lost_emulator(disconnected(count)))
        self.assertTrue(lost_emulator(disconnected().replace("device offline","device 'emulator-5554' not found")))

    def test_gradle_may_repeat_only_the_current_task_heading_after_progress(self):
        heading="> Task :app:connectedLiteDebugAndroidTest"
        report=disconnected().replace("example.Suite",heading+"\n\nexample.Suite")
        self.assertTrue(lost_emulator(report))
        for other in ("Unexpected failure", heading + " FAILED", "> Task :app:assembleLiteDebug", heading + "\nError"):
            self.assertFalse(lost_emulator(report.replace(heading,other)),other)

    def test_ignored_cases_are_accounted_for_but_never_subtracted_twice(self):
        skips = "Test > api28[AVD] SKIPPED \nTest > benchmark[AVD] SKIPPED \n"
        report = disconnected(36).replace("(0 skipped)", "(2 skipped)").replace("received 36","received 34")
        self.assertTrue(lost_emulator(skips+report))
        self.assertFalse(lost_emulator(report))
        self.assertFalse(lost_emulator(skips+report.replace("received 34","received 36")))
        self.assertFalse(lost_emulator(skips+report.replace("received 34","received 33")))

    def test_real_failure_wins_even_if_the_emulator_also_disappears(self):
        for detail in ("java.lang.AssertionError", "AssertionFailedError", "FATAL EXCEPTION",
                       "Process crashed", "Test timed out", "INSTRUMENTATION_STATUS_CODE: -2",
                       "OutOfMemoryError", "ANR in example"):
            self.assertFalse(lost_emulator(disconnected()+detail),detail)
        self.assertFalse(lost_emulator(disconnected().replace("(0 failed)", "(1 failed)")))
        self.assertFalse(lost_emulator(disconnected().replace("Failed to retrieve","java.io.IOException\nFailed to retrieve")))
        self.assertFalse(lost_emulator("test.Other > previous[AVD] FAILED\n"+disconnected()))

    def test_unrelated_or_incomplete_diagnostics_are_not_retried(self):
        for text in ("", "device offline", disconnected(48), disconnected()+disconnected(),
                     disconnected().replace("received 1","received 0"),
                     disconnected().replace("device offline", "bad request"),
                     disconnected().replace("Test run failed to complete", "Test run finished")):
            self.assertFalse(lost_emulator(text))


if __name__ == "__main__":
    unittest.main()

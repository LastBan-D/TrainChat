import tempfile
import unittest
from pathlib import Path

try:
    from .check_android_test_results import result_counts, verify_results
except ImportError:
    from check_android_test_results import result_counts, verify_results


class AndroidTestResultsTests(unittest.TestCase):
    def test_accepts_nonempty_per_device_junit_report(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "TEST-api31.xml"
            path.write_text(
                '<testsuites tests="1"><testsuite tests="1" failures="0" errors="0" skipped="0">'
                '<testcase name="launches"/></testsuite></testsuites>',
                encoding="utf-8",
            )
            self.assertEqual((1, 0, 0, 0), result_counts(path))

    def test_rejects_empty_filter(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "TEST-empty.xml"
            path.write_text('<testsuites><testsuite tests="0"/></testsuites>', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "no executed test cases"):
                result_counts(path)

    def test_rejects_all_skipped_tests(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "TEST-skipped.xml"
            path.write_text(
                '<testsuite tests="1" skipped="1"><testcase name="launches"><skipped/></testcase></testsuite>',
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "no executed test cases"):
                result_counts(path)

    def test_rejects_failed_test(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "TEST-failed.xml"
            path.write_text(
                '<testsuite tests="1" failures="1"><testcase name="launches"><failure/></testcase></testsuite>',
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "contains failures=1"):
                result_counts(path)

    def test_rejects_missing_per_device_report(self):
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaisesRegex(ValueError, "No connected Android JUnit XML reports"):
                verify_results(Path(directory))


if __name__ == "__main__":
    unittest.main()

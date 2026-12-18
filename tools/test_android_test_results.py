import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
import xml.etree.ElementTree as ET

try:
    from .check_android_test_results import result_counts, verify_results
except ImportError:
    from check_android_test_results import result_counts, verify_results

TOOL = Path(__file__).resolve().parent / "check_android_test_results.py"
GRADLE_FIXTURE = Path(__file__).resolve().parent / "fixtures" / "junit" / "TEST-gradle-rust-api31.xml"


def report(body: str) -> str:
    """Wrap suite XML in a Gradle-style <testsuites> root with matching totals."""
    root = ET.fromstring(f"<testsuites>{body}</testsuites>")
    totals = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
    for child in root.findall("testsuite"):
        for attribute in totals:
            totals[attribute] += int(child.get(attribute, "0"))
    attributes = " ".join(f'{name}="{value}"' for name, value in totals.items())
    return (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        f"<testsuites {attributes}>{body}</testsuites>"
    )


def suite(
    name: str,
    tests: int,
    failures: int = 0,
    errors: int = 0,
    skipped: int = 0,
    cases: str = "",
    device: str | None = "emulator-5560",
) -> str:
    properties = (
        f'<properties><property name="device" value="{device}"/></properties>' if device is not None else ""
    )
    return (
        f'<testsuite name="{name}" tests="{tests}" failures="{failures}" errors="{errors}" '
        f'skipped="{skipped}">{properties}{cases}</testsuite>'
    )


def write(directory: str, name: str, content: str) -> Path:
    path = Path(directory) / name
    path.write_text(content, encoding="utf-8")
    return path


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

    def test_counts_only_executed_testcases_without_skips(self):
        with tempfile.TemporaryDirectory() as directory:
            path = write(
                directory,
                "TEST-mixed.xml",
                '<testsuites tests="3" failures="0" errors="0" skipped="1">'
                '<testsuite name="Suite" tests="3" failures="0" errors="0" skipped="1">'
                '<testcase name="a" classname="dev.trainchat.app.A"/>'
                '<testcase name="b" classname="dev.trainchat.app.A"/>'
                '<testcase name="c" classname="dev.trainchat.app.A"><skipped/></testcase>'
                "</testsuite></testsuites>",
            )
            self.assertEqual((2, 0, 0, 1), result_counts(path))
            self.assertEqual((1, 2), verify_results(Path(directory)))

    def test_accepts_recorded_gradle_report_with_real_shape(self):
        self.assertEqual((5, 0, 0, 0), result_counts(GRADLE_FIXTURE))
        reports, executed = verify_results(
            GRADLE_FIXTURE.parent,
            expected_serial="emulator-5560",
            expected_package="dev.trainchat.app",
        )
        self.assertEqual((1, 5), (reports, executed))

    def test_real_gradle_shape_accepts_matching_device_and_package(self):
        content = (
            '<?xml version="1.0" encoding="UTF-8"?>'
            '<testsuites tests="2" failures="0" errors="0" skipped="0" time="1.0">'
            '<testsuite name="dev.trainchat.app.LaunchTest" tests="1" failures="0" errors="0" skipped="0">'
            '<properties><property name="device" value="emulator-5560"/></properties>'
            '<testcase name="launches" classname="dev.trainchat.app.LaunchTest" time="0.5"/>'
            "</testsuite>"
            '<testsuite name="dev.trainchat.app.UiTest" tests="1" failures="0" errors="0" skipped="0">'
            '<properties><property name="device" value="emulator-5560"/></properties>'
            '<testcase name="opensHome" classname="dev.trainchat.app.UiTest" time="0.4"/>'
            "</testsuite></testsuites>"
        )
        with tempfile.TemporaryDirectory() as directory:
            write(directory, "TEST-TC_RUST_API31_20261218(AVD) - 12.xml", content)
            reports, executed = verify_results(
                Path(directory),
                expected_serial="emulator-5560",
                expected_package="dev.trainchat.app",
            )
            self.assertEqual((1, 2), (reports, executed))

    def test_rejects_root_summary_mismatch(self):
        content = (
            '<testsuites tests="2" failures="0" errors="0" skipped="0">'
            '<testsuite name="Suite" tests="1" failures="0" errors="0" skipped="0">'
            '<testcase name="a" classname="dev.trainchat.app.A"/>'
            "</testsuite></testsuites>"
        )
        with tempfile.TemporaryDirectory() as directory:
            path = write(directory, "TEST-root.xml", content)
            with self.assertRaisesRegex(ValueError, r"root declares tests=2.*show 1"):
                result_counts(path)

    def test_rejects_suite_summary_mismatch(self):
        content = report(
            suite("Suite", 2, cases='<testcase name="a" classname="dev.trainchat.app.A"/>')
        )
        with tempfile.TemporaryDirectory() as directory:
            path = write(directory, "TEST-suite.xml", content)
            with self.assertRaisesRegex(ValueError, r"testsuite 'Suite' declares tests=2.*show 1"):
                result_counts(path)

    def test_rejects_nested_failure_hidden_from_summary(self):
        content = report(
            '<testsuite name="Suite" tests="1" failures="0" errors="0" skipped="0">'
            '<testcase name="a" classname="dev.trainchat.app.A"><failure/></testcase>'
            "</testsuite>"
        )
        with tempfile.TemporaryDirectory() as directory:
            path = write(directory, "TEST-hidden-failure.xml", content)
            with self.assertRaisesRegex(ValueError, r"declares failures=0.*show 1"):
                result_counts(path)

    def test_rejects_nested_error_hidden_from_summary(self):
        content = report(
            '<testsuite name="Suite" tests="1" failures="0" errors="0" skipped="0">'
            '<testcase name="a" classname="dev.trainchat.app.A">'
            "<system-out><error>boom</error></system-out></testcase>"
            "</testsuite>"
        )
        with tempfile.TemporaryDirectory() as directory:
            path = write(directory, "TEST-hidden-error.xml", content)
            with self.assertRaisesRegex(ValueError, r"declares errors=0.*show 1"):
                result_counts(path)

    def test_rejects_wrapped_result_element_in_suite(self):
        content = report(
            '<testsuite name="Suite" tests="1" failures="0" errors="0" skipped="0">'
            '<wrapper><failure/></wrapper>'
            '<testcase name="a" classname="dev.trainchat.app.A"/>'
            "</testsuite>"
        )
        with tempfile.TemporaryDirectory() as directory:
            path = write(directory, "TEST-wrapper.xml", content)
            with self.assertRaisesRegex(ValueError, r"unexpected <wrapper>.*<failure>"):
                result_counts(path)

    def test_rejects_summary_mismatch_for_skipped(self):
        content = report(
            '<testsuite name="Suite" tests="2" failures="0" errors="0" skipped="0">'
            '<testcase name="a" classname="dev.trainchat.app.A"/>'
            '<testcase name="b" classname="dev.trainchat.app.A"><skipped/></testcase>'
            "</testsuite>"
        )
        with tempfile.TemporaryDirectory() as directory:
            path = write(directory, "TEST-hidden-skip.xml", content)
            with self.assertRaisesRegex(ValueError, r"declares skipped=0.*show 1"):
                result_counts(path)

    def test_rejects_conflicting_result_elements(self):
        content = report(
            '<testsuite name="Suite" tests="1" failures="1" errors="0" skipped="1">'
            '<testcase name="a" classname="dev.trainchat.app.A"><failure/><skipped/></testcase>'
            "</testsuite>"
        )
        with tempfile.TemporaryDirectory() as directory:
            path = write(directory, "TEST-conflict.xml", content)
            with self.assertRaisesRegex(ValueError, "conflicting result elements"):
                result_counts(path)

    def test_rejects_misplaced_result_element_outside_testcase(self):
        content = report(
            '<testsuite name="Suite" tests="1" failures="1" errors="0" skipped="0">'
            '<failure>not attached to a testcase</failure>'
            '<testcase name="a" classname="dev.trainchat.app.A"/>'
            "</testsuite>"
        )
        with tempfile.TemporaryDirectory() as directory:
            path = write(directory, "TEST-misplaced.xml", content)
            with self.assertRaisesRegex(ValueError, "misplaced <failure>"):
                result_counts(path)

    def test_rejects_unknown_root_and_unexpected_testsuites_child(self):
        with tempfile.TemporaryDirectory() as directory:
            path = write(directory, "TEST-root-tag.xml", "<report/>")
            with self.assertRaisesRegex(ValueError, "root must be <testsuites> or <testsuite>"):
                result_counts(path)
            path = write(
                directory,
                "TEST-child.xml",
                '<testsuites tests="1"><testsuite name="S" tests="1">'
                '<testcase name="a"/></testsuite><junk/></testsuites>',
            )
            with self.assertRaisesRegex(ValueError, "unexpected <junk>"):
                result_counts(path)

    def test_rejects_non_integer_or_negative_summary(self):
        with tempfile.TemporaryDirectory() as directory:
            path = write(
                directory,
                "TEST-nonint.xml",
                '<testsuites tests="1"><testsuite name="S" tests="abc">'
                '<testcase name="a"/></testsuite></testsuites>',
            )
            with self.assertRaisesRegex(ValueError, "non-integer tests='abc'"):
                result_counts(path)
            path = write(
                directory,
                "TEST-negative.xml",
                '<testsuites tests="1"><testsuite name="S" tests="1" skipped="-1">'
                '<testcase name="a"/></testsuite></testsuites>',
            )
            with self.assertRaisesRegex(ValueError, "negative skipped=-1"):
                result_counts(path)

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

    def test_rejects_foreign_device_report(self):
        with tempfile.TemporaryDirectory() as directory:
            path = write(
                directory,
                "TEST-foreign-device.xml",
                report(suite("Suite", 1, cases='<testcase name="a" classname="dev.trainchat.app.A"/>', device="emulator-5554")),
            )
            with self.assertRaisesRegex(ValueError, r"belongs to device emulator-5554 but expected emulator-5560"):
                verify_results(Path(directory), expected_serial="emulator-5560")
            self.assertEqual((1, 1), verify_results(Path(directory), expected_serial="emulator-5554"))

    def test_rejects_report_without_device_property(self):
        with tempfile.TemporaryDirectory() as directory:
            write(
                directory,
                "TEST-no-device.xml",
                report(suite("Suite", 1, cases='<testcase name="a" classname="dev.trainchat.app.A"/>', device=None)),
            )
            with self.assertRaisesRegex(ValueError, "has no device property"):
                verify_results(Path(directory), expected_serial="emulator-5560")

    def test_rejects_missing_device_property_in_one_suite_of_report(self):
        content = report(
            suite("First", 1, cases='<testcase name="a" classname="dev.trainchat.app.A"/>')
            + suite("Second", 1, cases='<testcase name="b" classname="dev.trainchat.app.B"/>', device=None)
        )
        with tempfile.TemporaryDirectory() as directory:
            write(directory, "TEST-partial-device.xml", content)
            with self.assertRaisesRegex(ValueError, r"testsuite 'Second' has no device property"):
                verify_results(Path(directory), expected_serial="emulator-5560")

    def test_rejects_missing_classname_under_expected_package(self):
        content = report(
            '<testsuite name="Suite" tests="1" failures="0" errors="0" skipped="0">'
            '<properties><property name="device" value="emulator-5560"/></properties>'
            '<testcase name="a"/></testsuite>'
        )
        with tempfile.TemporaryDirectory() as directory:
            write(directory, "TEST-no-classname.xml", content)
            with self.assertRaisesRegex(ValueError, "without classname"):
                verify_results(Path(directory), expected_package="dev.trainchat.app")

    def test_rejects_foreign_package_profile(self):
        with tempfile.TemporaryDirectory() as directory:
            write(
                directory,
                "TEST-foreign-package.xml",
                report(
                    suite(
                        "dev.trainchat.MainActivitySmokeTest",
                        1,
                        cases='<testcase name="a" classname="dev.trainchat.MainActivitySmokeTest"/>',
                    )
                ),
            )
            with self.assertRaisesRegex(ValueError, r"foreign package dev\.trainchat\.MainActivitySmokeTest"):
                verify_results(Path(directory), expected_package="dev.trainchat.app")
            self.assertEqual(
                (1, 1), verify_results(Path(directory), expected_package="dev.trainchat")
            )

    def test_rejects_stale_report_older_than_run_marker(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "run.marker"
            marker.write_text("started", encoding="utf-8")
            report_path = write(
                directory,
                "TEST-stale.xml",
                report(suite("Suite", 1, cases='<testcase name="a" classname="dev.trainchat.app.A"/>')),
            )
            stale_time = marker.stat().st_mtime - 60
            os.utime(report_path, (stale_time, stale_time))
            with self.assertRaisesRegex(ValueError, "Stale JUnit XML report"):
                verify_results(Path(directory), newer_than=marker.stat().st_mtime)
            fresh_time = marker.stat().st_mtime + 60
            os.utime(report_path, (fresh_time, fresh_time))
            self.assertEqual((1, 1), verify_results(Path(directory), newer_than=marker.stat().st_mtime))

    def test_rejects_missing_per_device_report(self):
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaisesRegex(ValueError, "No connected Android JUnit XML reports"):
                verify_results(Path(directory))

    def test_cli_accepts_valid_report_and_rejects_foreign_profile(self):
        with tempfile.TemporaryDirectory() as directory:
            write(
                directory,
                "TEST-ok.xml",
                report(suite("Suite", 1, cases='<testcase name="a" classname="dev.trainchat.app.A"/>')),
            )
            ok = subprocess.run(
                [
                    sys.executable,
                    str(TOOL),
                    directory,
                    "--serial",
                    "emulator-5560",
                    "--package",
                    "dev.trainchat.app",
                ],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            self.assertEqual(ok.returncode, 0, ok.stderr)
            self.assertIn("1 executed tests across 1 device reports", ok.stdout)
            bad = subprocess.run(
                [sys.executable, str(TOOL), directory, "--package", "other.package"],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            self.assertNotEqual(bad.returncode, 0)
            self.assertIn("foreign package", bad.stderr)


if __name__ == "__main__":
    unittest.main()

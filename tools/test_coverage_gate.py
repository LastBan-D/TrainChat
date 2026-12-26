from contextlib import redirect_stdout
from io import StringIO
import tempfile
import unittest
from pathlib import Path

from check_coverage import line_coverage, print_package_coverage


class CoverageGateTests(unittest.TestCase):
    def test_package_report_uses_package_counters(self):
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory) / "report.xml"
            report.write_text(
                '<report><package name="dev/trainchat/chat">'
                '<counter type="LINE" missed="1" covered="3"/>'
                '<counter type="BRANCH" missed="3" covered="1"/>'
                '</package><counter type="LINE" missed="0" covered="4"/></report>',
                encoding="utf-8",
            )
            output = StringIO()
            with redirect_stdout(output):
                print_package_coverage(report)
            self.assertEqual(
                "dev.trainchat.chat\t75.00%\t25.00%\tn/a\tn/a\tn/a\tn/a",
                output.getvalue().splitlines()[1],
            )

    def test_reads_jacoco_line_counter(self):
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory) / "report.xml"
            report.write_text(
                '<report><counter type="LINE" missed="3" covered="7"/></report>',
                encoding="utf-8",
            )
            self.assertEqual(70.0, line_coverage(report))

    def test_rejects_report_without_line_counter(self):
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory) / "report.xml"
            report.write_text('<report/>', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "no LINE counter"):
                line_coverage(report)

    def test_rejects_report_without_executable_lines(self):
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory) / "report.xml"
            report.write_text('<report><counter type="LINE" missed="0" covered="0"/></report>', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "no executable lines"):
                line_coverage(report)


if __name__ == "__main__":
    unittest.main()

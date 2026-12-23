import json
from pathlib import Path
import unittest

import check_l01_instrumentation
from release_report import ReportError, load_policy, parse_l01_instrumentation


class L01InstrumentationTest(unittest.TestCase):
    def setUp(self):
        self.policy = load_policy()

    def sample_payloads(self):
        phase = {"outcome": "completed", "elapsed_ms": 1000.0,
                 "initial_pss_kib": 100_000, "sampled_peak_pss_kib": 110_000, "sample_count": 2}
        workloads = [
            {"message_count": count, "photo_count": count // 10, "encrypted_bytes": 1024,
             "open": dict(phase), "write": dict(phase), "read": dict(phase),
             "messages_verified": True, "photos_verified": True}
            for count in (1000, 2500, 5000)
        ]
        migrations = [
            {"format": form, "message_count": 5000, "photo_count": 500,
             "source_bytes": 1024, "encrypted_bytes": 1024, "migration": dict(phase),
             "source_removed": True, "messages_verified": True, "photos_verified": True,
             "verify_error": None}
            for form in self.policy["history_storage"]["migration"]["formats"]
        ]
        return workloads, migrations

    def output(self, workloads=None, migrations=None):
        workloads = self.sample_payloads()[0] if workloads is None else workloads
        migrations = self.sample_payloads()[1] if migrations is None else migrations
        return ("INSTRUMENTATION_STATUS: trainchat_l01_history=" + json.dumps(workloads) + "\n"
                "INSTRUMENTATION_STATUS: trainchat_l01_migration=" + json.dumps(migrations) + "\n"
                "INSTRUMENTATION_CODE: -1\n"
                "OK (2 tests)\n")

    def parse(self, output, api=36):
        return parse_l01_instrumentation(output, api, self.policy)

    # L01-01
    def test_valid_dedicated_output_is_normalized(self):
        result = self.parse(self.output())
        self.assertEqual(result["api"], 36)
        self.assertEqual([item["message_count"] for item in result["workloads"]], [1000, 2500, 5000])
        self.assertTrue(all(item["within_storage_budget"] for item in result["workloads"]))

    # L01-02
    def test_missing_terminal_code_is_rejected(self):
        with self.assertRaisesRegex(ReportError, "exactly one terminal"):
            self.parse(self.output().replace("INSTRUMENTATION_CODE: -1\n", ""))

    # L01-03
    def test_terminal_code_zero_is_rejected(self):
        with self.assertRaisesRegex(ReportError, "INSTRUMENTATION_CODE 0"):
            self.parse(self.output().replace("INSTRUMENTATION_CODE: -1", "INSTRUMENTATION_CODE: 0"))

    # L01-04
    def test_terminal_code_with_an_error_is_rejected(self):
        with self.assertRaisesRegex(ReportError, "INSTRUMENTATION_CODE -2"):
            self.parse(self.output().replace("INSTRUMENTATION_CODE: -1", "INSTRUMENTATION_CODE: -2"))

    # L01-05
    def test_two_conflicting_terminal_codes_are_rejected(self):
        with self.assertRaisesRegex(ReportError, "exactly one terminal"):
            self.parse(self.output() + "INSTRUMENTATION_CODE: 0\n")

    # L01-06
    def test_single_test_summary_is_rejected(self):
        with self.assertRaisesRegex(ReportError, "ran 1 tests, expected 2"):
            self.parse(self.output().replace("OK (2 tests)", "OK (1 test)"))

    # L01-07
    def test_full_suite_summary_is_rejected(self):
        with self.assertRaisesRegex(ReportError, "ran 28 tests, expected 2"):
            self.parse(self.output().replace("OK (2 tests)", "OK (28 tests)"))

    # L01-08
    def test_duplicated_history_payload_is_rejected(self):
        duplicated = self.output() + "INSTRUMENTATION_STATUS: trainchat_l01_history=[]\n"
        with self.assertRaisesRegex(ReportError, "exactly one trainchat_l01_history"):
            self.parse(duplicated)

    # L01-09
    def test_duplicated_migration_payload_is_rejected(self):
        duplicated = self.output() + "INSTRUMENTATION_STATUS: trainchat_l01_migration=[]\n"
        with self.assertRaisesRegex(ReportError, "exactly one trainchat_l01_migration"):
            self.parse(duplicated)

    # L01-10
    def test_missing_payload_is_rejected(self):
        workloads, _ = self.sample_payloads()
        output = ("INSTRUMENTATION_STATUS: trainchat_l01_history=" + json.dumps(workloads) + "\n"
                  "INSTRUMENTATION_CODE: -1\nOK (2 tests)\n")
        with self.assertRaisesRegex(ReportError, "exactly one trainchat_l01_migration"):
            self.parse(output)

    # L01-11
    def test_corrupted_json_payload_is_rejected(self):
        broken = self.output().replace(
            "INSTRUMENTATION_STATUS: trainchat_l01_history=" + json.dumps(self.sample_payloads()[0]),
            "INSTRUMENTATION_STATUS: trainchat_l01_history={not json",
        )
        with self.assertRaisesRegex(ReportError, "invalid JSON"):
            self.parse(broken)

    # L01-12
    def test_valid_measurements_with_a_failed_test_are_rejected(self):
        with self.assertRaisesRegex(ReportError, "failed test"):
            self.parse(self.output() + "INSTRUMENTATION_STATUS_CODE: -2\n")
        with self.assertRaisesRegex(ReportError, "crash, abort or failure"):
            self.parse(self.output() + "INSTRUMENTATION_FAILED: dev.trainchat.data.LargeHistoryMeasurementTest\n")

    # L01-13
    def test_crlf_output_is_accepted(self):
        result = self.parse(self.output().replace("\n", "\r\n"))
        self.assertEqual(3, len(result["workloads"]))

    # L01-14
    def test_storage_budget_excess_is_rejected(self):
        workloads, _ = self.sample_payloads()
        workloads[1]["encrypted_bytes"] = int(self.policy["history_storage"]["file_mib"] * 1024 ** 2) + 1
        with self.assertRaisesRegex(ReportError, "exceeds .* MiB"):
            self.parse(self.output(workloads=workloads))

    # L01-15
    def test_pss_budget_excess_is_rejected(self):
        workloads, _ = self.sample_payloads()
        limit_kib = int(self.policy["history_storage"]["pss_delta_mib"] * 1024)
        workloads[0]["read"]["sampled_peak_pss_kib"] = workloads[0]["read"]["initial_pss_kib"] + limit_kib + 1
        with self.assertRaisesRegex(ReportError, "peak PSS exceeded"):
            self.parse(self.output(workloads=workloads))

    # L01-16
    def test_migration_budget_excess_is_rejected(self):
        _, migrations = self.sample_payloads()
        migrations[0]["migration"]["elapsed_ms"] = (
            float(self.policy["history_storage"]["migration"]["seconds"]) * 1000 + 1)
        with self.assertRaisesRegex(ReportError, "migration took"):
            self.parse(self.output(migrations=migrations))

    # L01-17
    def test_missing_verification_is_rejected(self):
        workloads, _ = self.sample_payloads()
        workloads[0]["messages_verified"] = False
        workloads[0]["read"]["messages_verified"] = False
        with self.assertRaisesRegex(ReportError, "reopened messages were not verified"):
            self.parse(self.output(workloads=workloads))

    # L01-18
    def test_unknown_legacy_format_is_rejected(self):
        _, migrations = self.sample_payloads()
        migrations[0]["format"] = "2.2-single-file"
        with self.assertRaisesRegex(ReportError, "unexpected migration workload"):
            self.parse(self.output(migrations=migrations))

    # L01-19
    def test_standalone_and_matrix_paths_share_one_parser(self):
        tools = Path(check_l01_instrumentation.__file__).parent
        checker = (tools / "check_l01_instrumentation.py").read_text(encoding="utf-8")
        matrix = (tools / "release_matrix.py").read_text(encoding="utf-8")
        self.assertIn("parse_l01_instrumentation(output, args.api", checker)
        self.assertIn("parse_l01_instrumentation(output, device.api", matrix)
        self.assertNotIn("INSTRUMENTATION_STATUS: trainchat_l01_history=", checker)
        self.assertNotIn("INSTRUMENTATION_STATUS: trainchat_l01_history=", matrix)


if __name__ == "__main__":
    unittest.main()

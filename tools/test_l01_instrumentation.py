import json
import unittest

from check_l01_instrumentation import parse_instrumentation_output
from release_report import ReportError, load_policy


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
        workloads, migrations = workloads or self.sample_payloads()[0], migrations or self.sample_payloads()[1]
        return ("INSTRUMENTATION_STATUS: trainchat_l01_history=" + json.dumps(workloads) + "\n"
                "INSTRUMENTATION_STATUS: trainchat_l01_migration=" + json.dumps(migrations) + "\n"
                "INSTRUMENTATION_CODE: -1\nOK (2 tests)\n")

    def test_valid_raw_payload_is_validated_and_normalized(self):
        result = parse_instrumentation_output(self.output(), 36, self.policy)
        self.assertEqual(result["api"], 36)
        self.assertEqual([item["message_count"] for item in result["workloads"]], [1000, 2500, 5000])
        self.assertTrue(all(item["within_storage_budget"] for item in result["workloads"]))

    def test_missing_status_and_failed_measurement_are_rejected(self):
        with self.assertRaisesRegex(ReportError, "exactly one trainchat_l01_history"):
            parse_instrumentation_output("OK (2 tests)", 31, self.policy)
        workloads, migrations = self.sample_payloads()
        workloads[-1]["read"]["outcome"] = "out_of_memory"
        with self.assertRaisesRegex(ReportError, "read.outcome"):
            parse_instrumentation_output(self.output(workloads, migrations), 31, self.policy)


if __name__ == "__main__":
    unittest.main()

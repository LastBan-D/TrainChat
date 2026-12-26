import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

TOOLS = Path(__file__).resolve().parent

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

    def test_single_sample_measurements_are_rejected(self):
        workloads, migrations = self.sample_payloads()
        workloads[0]["read"]["sample_count"] = 1
        with self.assertRaisesRegex(ReportError, "at least"):
            self.parse(self.output(workloads=workloads))
        migrations[0]["migration"]["sample_count"] = 1
        with self.assertRaisesRegex(ReportError, "at least"):
            self.parse(self.output(migrations=migrations))

    def test_bad_output_removes_stale_passing_json(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            log = directory / "bad.txt"
            log.write_text("INSTRUMENTATION_CODE: 0\nOK (2 tests)\n", encoding="utf-8")
            output = directory / "l01.json"
            output.write_text('{"stale": true}', encoding="utf-8")
            result = subprocess.run(
                [sys.executable, str(Path(check_l01_instrumentation.__file__)),
                 "--log", str(log), "--api", "36", "--output", str(output)],
                cwd=TOOLS.parent, capture_output=True, text=True)
            self.assertNotEqual(0, result.returncode)
            self.assertFalse(output.exists())

    def test_successful_output_includes_provenance(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            log = directory / "good.txt"
            text = self.output()
            log.write_text(text, encoding="utf-8")
            output = directory / "l01.json"
            commit = "b" * 40
            env = {**os.environ, "TRAINCHAT_SOURCE_COMMIT": commit}
            result = subprocess.run(
                [sys.executable, str(Path(check_l01_instrumentation.__file__)),
                 "--log", str(log), "--api", "36", "--output", str(output)],
                cwd=TOOLS.parent, capture_output=True, text=True, env=env)
            self.assertEqual(0, result.returncode, result.stderr)
            data = json.loads(output.read_text(encoding="utf-8"))
            self.assertEqual(36, data["api"])
            provenance = data["provenance"]
            self.assertEqual(commit, provenance["source_commit"])
            self.assertEqual(hashlib.sha256(log.read_bytes()).hexdigest(),
                             provenance["log_sha256"])
            self.assertEqual(log.stat().st_size, provenance["log_bytes"])
            self.assertIn("+00:00", provenance["generated_at"])

    def test_provenance_rejects_missing_full_commit(self):
        with self.assertRaisesRegex(ValueError, "source commit"):
            check_l01_instrumentation.with_provenance({}, b"log", "abc123")
        payload = check_l01_instrumentation.with_provenance({}, b"log", "c" * 40)
        self.assertEqual("c" * 40, payload["provenance"]["source_commit"])

    def test_api_choices_reject_unknown_api(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            log = directory / "good.txt"
            log.write_text(self.output(), encoding="utf-8")
            output = directory / "l01.json"
            result = subprocess.run(
                [sys.executable, str(Path(check_l01_instrumentation.__file__)),
                 "--log", str(log), "--api", "99", "--output", str(output)],
                cwd=TOOLS.parent, capture_output=True, text=True)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("invalid choice", result.stderr)
            self.assertFalse(output.exists())

    def test_provenance_verify_consumes_output_and_rejects_tampering(self):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            log = directory / "good.txt"
            log.write_text(self.output(), encoding="utf-8")
            output = directory / "l01.json"
            commit = "d" * 40
            env = {**os.environ, "TRAINCHAT_SOURCE_COMMIT": commit}
            command = [sys.executable, str(Path(check_l01_instrumentation.__file__)),
                       "--log", str(log), "--api", "36", "--output", str(output)]
            generated = subprocess.run(command, cwd=TOOLS.parent, capture_output=True, text=True, env=env)
            self.assertEqual(0, generated.returncode, generated.stderr)
            verified = subprocess.run(command + ["--verify"], cwd=TOOLS.parent,
                                      capture_output=True, text=True, env=env)
            self.assertEqual(0, verified.returncode, verified.stderr)
            self.assertIn("verified", verified.stdout)
            original = json.loads(output.read_text(encoding="utf-8"))

            mutations = (
                (lambda data: data.update(source_commit="e" * 40), "source_commit"),
                (lambda data: data["provenance"].update(log_sha256="0" * 64), "log_sha256"),
                (lambda data: data["workloads"][0].update(encrypted_bytes=2048),
                 "measurements do not match"),
                (lambda data: data["provenance"].update(generated_at="not-a-timestamp"),
                 "generated_at"),
            )
            for mutate, pattern in mutations:
                data = json.loads(json.dumps(original))
                mutate(data)
                output.write_text(json.dumps(data), encoding="utf-8")
                failed = subprocess.run(command + ["--verify"], cwd=TOOLS.parent,
                                        capture_output=True, text=True, env=env)
                with self.subTest(pattern=pattern):
                    self.assertNotEqual(0, failed.returncode)
                    self.assertIn(pattern, failed.stderr)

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

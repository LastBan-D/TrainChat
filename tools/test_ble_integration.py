import unittest

from ble_integration import EVENT, passed


class PairEvidenceTest(unittest.TestCase):
    def test_requires_result_and_remote_evidence(self):
        steps = ["ready", "socket", "verified", "done"]
        self.assertTrue(passed(".\nOK (1 test)", steps, "verified"))
        for output in ("", "OK (0 tests)", "I\nOK (1 test)", "FAILURES!!!\nOK (1 test)"):
            self.assertFalse(passed(output, steps, "verified"))
        for incomplete in ([], steps[:-1], ["ready", "done"]):
            self.assertFalse(passed("OK (1 test)", incomplete, "verified"))

    def test_log_allowlist(self):
        self.assertTrue(EVENT.fullmatch("scan_error_3"))
        self.assertFalse(EVENT.fullmatch("scan_error_3 extra details"))
        self.assertFalse(EVENT.fullmatch("room=private"))

    def test_revision_uses_sdk_metadata(self):
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from ble_integration import revision

        with TemporaryDirectory() as root:
            props = Path(root) / "source.properties"
            props.write_text("Pkg.Revision = 37.3.10\nPkg.Path=emulator")
            self.assertEqual(revision(Path(root)), "37.3.10")
            props.write_text("Pkg.Revision=9\n")
            self.assertEqual(revision(Path(root)), "9")

    def test_command_clock_and_missing_samples(self):
        from ble_integration import metrics

        result = metrics({"host": ["sent_eco_play_100", "applied_eco_guestpause_450"],
                          "guest": ["applied_eco_play_110", "sent_eco_guestpause_400",
                                    "drift_eco_10", "drift_eco_12", "sent_normal_guestpause_800"]})
        self.assertEqual(result["eco_command_ms"], {"play": 10, "guestpause": 50})
        self.assertEqual(result["eco_anchor_error_ms"]["median"], 11)
        self.assertNotIn("normal_latency_ms", result)

    def test_isolated_failures_are_not_success(self):
        from ble_integration import LIFECYCLE

        self.assertFalse(passed("OK (1 test)", ["ready", "history_connected", "done"], LIFECYCLE["history"]))
        self.assertTrue(passed("OK (1 test)", ["ready", "history_ok", "done"], LIFECYCLE["history"]))

    def test_pairing_code_never_appears_in_commands(self):
        from unittest.mock import patch
        from ble_integration import transfer_code

        with patch("ble_integration.adb", return_value="synthetic-private-code") as adb:
            transfer_code()
            self.assertEqual(adb.call_args_list[1].kwargs["data"], "synthetic-private-code")
            for call in adb.call_args_list:
                self.assertNotIn("synthetic-private-code", str(call.args))

    def test_junit_distinguishes_blocked_and_unexecuted(self):
        from ble_integration import junit

        phases = {name: {"status": name} for name in ("PASS", "FAIL", "BLOCKED", "NOT RUN")}
        suite = junit(phases).getroot()
        self.assertEqual(suite.get("tests"), "4")
        for key in ("failures", "errors", "skipped"):
            self.assertEqual(suite.get(key), "1")

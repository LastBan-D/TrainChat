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

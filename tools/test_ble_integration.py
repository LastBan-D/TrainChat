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

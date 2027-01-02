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
        self.assertEqual(result["normal_unconfirmed_commands"], ["guestpause"])
        self.assertEqual(result["eco_unconfirmed_commands"], [])
        self.assertEqual(result["eco_control_latency_ms"]["n"], 2)

    def test_loaded_clock_evidence_preserves_negative_and_ack_roundtrip(self):
        from ble_integration import metrics

        host = ["sent_ecoload_play_100", "roundtrip_ecoload_play_40", "active_ecoload_play_1",
                "sent_ecoload_text_200"]
        guest = ["applied_ecoload_play_92", "clock_bound_ecoload_play_15",
                 "applied_ecoload_text_180", "clock_bound_ecoload_text_5"]
        self.assertTrue(all(EVENT.fullmatch(event) for event in host + guest))
        result = metrics({"host": host, "guest": guest})
        self.assertEqual(result["ecoload_command_ms"], {"play": -8, "text": -20})
        self.assertEqual(result["ecoload_latency_ms"]["p90"], -8)
        self.assertEqual(result["ecoload_control_latency_ms"]["n"], 1)
        self.assertEqual(result["ecoload_text_latency_ms"], -20)
        evidence = result["ecoload_command_evidence"]
        self.assertEqual(evidence["play"]["validity"], "within_clock_bound")
        self.assertEqual(evidence["play"]["ack_roundtrip_ms"], 40)
        self.assertEqual(evidence["play"]["photo_active_at_send"], 1)
        self.assertEqual(evidence["text"]["validity"], "incompatible")

    def test_per_layer_timing_evidence_is_anonymous_and_grouped(self):
        from ble_integration import metrics

        steps = ["timing_socket_write_8032_21000", "timing_socket_write_8032_33000",
                 "timing_encode_50_10", "timing_peer_queue_0_4000"]
        self.assertTrue(all(EVENT.fullmatch(event) for event in steps))
        self.assertFalse(EVENT.fullmatch("timing_socket_write_8032_secret"))
        result = metrics({"host": steps, "guest": []})
        timings = result["host_frame_timing_us"]
        self.assertEqual(timings["socket_write_large_frame"]["median"], 27000)
        self.assertEqual(timings["encode_small_or_unsized"]["n"], 1)
        self.assertNotIn("guest_frame_timing_us", result)

    def test_pause_cycle_preserves_missing_confirmation_and_separate_clocks(self):
        from ble_integration import metrics

        host = ["cycle_host_pause_eco_0_1000", "cycle_host_play_eco_0_1052", "cycle_ok_eco_0",
                "cycle_host_pause_eco_1_2000"]
        guest = ["cycle_guest_pause_eco_0_3000", "cycle_guest_play_eco_0_3200", "cycle_ok_eco_0"]
        self.assertTrue(all(EVENT.fullmatch(event) for event in host + guest))
        cycles = metrics({"host": host, "guest": guest})["eco_pause_cycles"]
        self.assertEqual(cycles[0], {"requested_host_gap_ms": 50, "host_gap_ms": 52,
                                     "guest_pause_to_play_ms": 200, "confirmed": True})
        self.assertFalse(cycles[1]["confirmed"])
        self.assertIsNone(cycles[1]["guest_pause_to_play_ms"])

    def test_multi_and_bidirectional_photo_cases_remain_distinct(self):
        from ble_integration import metrics

        host = ["photo_case_rtt_ecomultia_480_8000", "photo_case_bytes_ecobidib_448_143926",
                "sent_ecomulti_play_100", "active_ecomulti_play_1"]
        guest = ["photo_case_bytes_ecomultia_480_180000", "photo_case_rtt_ecobidib_448_7000",
                 "applied_ecomulti_play_200"]
        self.assertTrue(all(EVENT.fullmatch(event) for event in host + guest))
        result = metrics({"host": host, "guest": guest})
        self.assertEqual(result["ecomulti_control_latency_ms"]["median"], 100)
        self.assertEqual(result["photo_cases"]["ecomultia"]["bytes"], 180000)
        self.assertEqual(result["photo_cases"]["ecobidib"]["sender"], "guest")

    def test_independent_position_alignment_preserves_error_and_clock_changes(self):
        from ble_integration import metrics

        def sample(offset):
            return {"best": {"offset_ms": offset, "bound_ms": 10, "rtt_ms": 10}}

        calibration = {"before": {"host": sample(100), "guest": sample(200)},
                       "after": {"host": sample(100), "guest": sample(200)}}
        host = ["position_eco_1000_2000_1000_1", "position_eco_1200_2200_1000_0"]
        guest = ["position_eco_910_2025_1000_1", "position_eco_1200_2500_1000_1"]
        self.assertTrue(all(EVENT.fullmatch(event) for event in host + guest))
        record = {"host": host, "guest": guest, "clock_calibration": calibration}
        result = metrics(record)["eco_simultaneous_positions"]
        self.assertEqual(result["clock_validity"], "consistent")
        self.assertEqual(result["matched"], 1)
        self.assertEqual(result["signed_error_ms"]["median"], 15)
        self.assertEqual(result["alignment_bound_ms"], 22)
        calibration["after"]["guest"] = sample(300)
        self.assertEqual(metrics(record)["eco_simultaneous_positions"]["clock_validity"], "clock_alignment_changed")
        record["guest"] = []
        self.assertIsNone(metrics(record)["eco_simultaneous_positions"]["absolute_error_ms"])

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

    def test_revocation_requires_process_exit_and_fresh_instrumentation(self):
        from unittest.mock import Mock, patch
        from ble_integration import revoke_active

        guest = Mock()
        with patch("ble_integration.adb") as adb, patch("ble_integration.events") as events, \
                patch("ble_integration.instrument") as instrument:
            events.return_value = ["ready", "revoke_ready", "terminal_denied", "done"]
            adb.return_value = "1234"
            self.assertFalse(revoke_active(guest, "marker", {}))
            instrument.assert_not_called()
            for summary, expected in (("", False), ("OK (1 test)", True)):
                adb.side_effect = ["1234", "", "", "", "", "", ""]
                instrument.return_value = (summary, None)
                self.assertEqual(revoke_active(guest, "marker", {}), expected)

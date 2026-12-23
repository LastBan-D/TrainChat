from contextlib import redirect_stdout
import io
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from playback_trace import calibration_rate, main, paired_diffs, recovery_ms, stable_diffs


class RecoveryTest(unittest.TestCase):
    def test_early_recovery_is_measured_inside_stable_exclusion_window(self):
        samples = {
            role: [
                {"t": t, "pos": t, "speed": 1.0, "state": "3",
                 "playing": True, "conn": "Connected"}
                for t in range(5000, 6700, 100)
            ]
            for role in ("host", "guest")
        }
        events = [{"t": 5000, "event": "seek"}]

        self.assertEqual(stable_diffs(samples, events), [])
        self.assertEqual(recovery_ms(paired_diffs(samples, 5000, 6700), 5000, 6700), (0, 0))

    def test_excursion_separates_first_and_final_series(self):
        diffs = [(t, 150 if t == 1100 else 0) for t in range(0, 2400, 100)]

        self.assertEqual(recovery_ms(diffs, 0, 2400), (0, 1200))

    def test_missing_pair_or_large_gap_interrupts_series(self):
        for diffs in (
            [(t, None if t == 500 else 0) for t in range(0, 1100, 100)],
            [(t, 0) for t in (0, 100, 800, 900, 1000, 1100)],
        ):
            with self.subTest(diffs=diffs):
                self.assertEqual(recovery_ms(diffs, 0, 1200), (None, None))

    def test_stability_requires_observation_until_end_of_window(self):
        diffs = [(t, 0) for t in range(0, 1100, 100)]

        self.assertEqual(recovery_ms(diffs, 0, 1600), (0, None))

    def test_empty_host_yields_unavailable_pair(self):
        self.assertEqual(paired_diffs({"host": [], "guest": [{"t": 0}]}), [(0, None)])

    def test_midpoint_adjustment_uses_both_measured_clock_rates(self):
        sample = {"speed": 1.0, "state": "3", "playing": True, "conn": "Connected"}
        samples = {
            "host": [dict(sample, t=0, pos=0)],
            "guest": [dict(sample, t=50, pos=54)],
        }

        self.assertEqual(paired_diffs(samples), [(50, 4)])
        [(timestamp, difference)] = paired_diffs(samples, clock_rates=(1.04, 1.12))
        self.assertEqual(timestamp, 50)
        self.assertAlmostEqual(difference, 0)

    def test_calibration_fits_ready_speed_one_samples_after_warmup(self):
        with TemporaryDirectory() as directory:
            path = Path(directory) / "clock.tsv"
            heading = "elapsed_realtime_ns\tposition_ms\tplayback_state\tis_playing\tspeed"
            rows = [
                f"{t * 1_000_000}\t{t * 102 // 100}\t3\ttrue\t1.0"
                for t in range(0, 10001, 100)
            ]
            path.write_text("\n".join([heading, *rows]), encoding="utf-8")
            slope, count, residual = calibration_rate(path)

        self.assertAlmostEqual(slope, 1.02)
        self.assertEqual(count, 81)
        self.assertAlmostEqual(residual, 0.0, places=8)

    def test_calibration_rejects_zero_and_negative_slopes(self):
        heading = "elapsed_realtime_ns\tposition_ms\tplayback_state\tis_playing\tspeed"
        with TemporaryDirectory() as directory:
            directory = Path(directory)
            flat = directory / "flat.tsv"
            flat.write_text("\n".join([heading] + [
                f"{t * 1_000_000}\t1000\t3\ttrue\t1.0" for t in range(0, 10001, 100)
            ]), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "slope must be positive"):
                calibration_rate(flat)
            backward = directory / "backward.tsv"
            backward.write_text("\n".join([heading] + [
                f"{t * 1_000_000}\t{10000 - t}\t3\ttrue\t1.0" for t in range(0, 10001, 100)
            ]), encoding="utf-8")
            with self.assertRaises(ValueError):
                calibration_rate(backward)

    def test_cli_exit_code_fails_on_fail_or_insufficient_data(self):
        heading = "time_from_host_play_ms\tdevice\tevent\tposition_ms\tplayer_state\tis_playing\tspeed\tconnection"
        with TemporaryDirectory() as directory:
            directory = Path(directory)
            def trace(name, guest_offset):
                rows = [heading]
                for moment in range(0, 7000, 100):
                    rows.append(f"{moment}\thost_1\tsample\t{moment}\t3\t1\t1.0\tConnected")
                    rows.append(f"{moment}\tguest_1\tsample\t{moment + guest_offset}\t3\t1\t1.0\tConnected")
                path = directory / name
                path.write_text("\n".join(rows) + "\n", encoding="utf-8")
                return path
            passing = trace("pass.tsv", 0)
            failing = trace("fail.tsv", 500)
            empty = directory / "empty.tsv"
            empty.write_text(heading + "\n", encoding="utf-8")
            with redirect_stdout(io.StringIO()):
                self.assertEqual(0, main([str(passing)]))
                self.assertEqual(1, main([str(failing)]))
                self.assertEqual(1, main([str(empty)]))

    def test_calibration_rejects_excessive_residual(self):
        heading = "elapsed_realtime_ns\tposition_ms\tplayback_state\tis_playing\tspeed"
        with TemporaryDirectory() as directory:
            path = Path(directory) / "noisy.tsv"
            rows = []
            for index, t in enumerate(range(0, 10001, 100)):
                rows.append(f"{t * 1_000_000}\t{t + (60 if index % 2 else 0)}\t3\ttrue\t1.0")
            path.write_text("\n".join([heading, *rows]), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "residual"):
                calibration_rate(path)

    def test_calibration_uses_calibrated_verdict_for_exit_code(self):
        trace_heading = ("time_from_host_play_ms\tdevice\tevent\tposition_ms\t"
                         "player_state\tis_playing\tspeed\tconnection")
        calibration_heading = "elapsed_realtime_ns\tposition_ms\tplayback_state\tis_playing\tspeed"
        with TemporaryDirectory() as directory:
            directory = Path(directory)
            trace_rows = [trace_heading]
            for moment in range(0, 8001, 100):
                trace_rows.append(f"{moment}\thost_1\tsample\t{moment}\t3\t1\t1.0\tConnected")
                trace_rows.append(
                    f"{moment + 50}\tguest_1\tsample\t{moment + 160}\t3\t1\t1.0\tConnected")
            trace = directory / "trace.tsv"
            trace.write_text("\n".join(trace_rows) + "\n", encoding="utf-8")
            host_calibration = directory / "host.tsv"
            host_calibration.write_text("\n".join([calibration_heading] + [
                f"{t * 1_000_000}\t{t}\t3\ttrue\t1.0" for t in range(0, 10001, 100)
            ]), encoding="utf-8")
            guest_calibration = directory / "guest.tsv"
            guest_calibration.write_text("\n".join([calibration_heading] + [
                f"{t * 1_000_000}\t{3 * t}\t3\ttrue\t1.0" for t in range(0, 10001, 100)
            ]), encoding="utf-8")
            with redirect_stdout(io.StringIO()):
                self.assertEqual(1, main([str(trace)]))
                self.assertEqual(0, main([str(trace), "--calibration",
                                          str(host_calibration), str(guest_calibration)]))


if __name__ == "__main__":
    unittest.main()

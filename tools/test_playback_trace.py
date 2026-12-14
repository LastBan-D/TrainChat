from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from playback_trace import calibration_rate, paired_diffs, recovery_ms, stable_diffs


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


if __name__ == "__main__":
    unittest.main()

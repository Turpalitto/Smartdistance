import unittest
from android_present import timestamps, summarize, NS


class DisplayTiming(unittest.TestCase):
    def test_selects_actual_and_skips_pending_and_duplicates(self):
        dump = "16666667\n1 22 3\n2 22 5\n0 0 0\n1 9223372036854775807 8\n"
        self.assertEqual(timestamps(dump), {22})

    def test_exact_cadence_excludes_warmup_and_tail(self):
        events = [NS * i // 60 for i in range(240)]
        report = summarize(events, NS, 2)
        self.assertEqual(report["frames_per_second"], [60, 60])
        self.assertEqual(report["p95_gap_ms"], 16.667)

    def test_does_not_hide_stall(self):
        report = summarize([NS//2, NS, NS], 0, 3)
        self.assertEqual(report["frames_per_second"], [2, 0, 0])
        self.assertEqual(report["max_gap_ms"], 2000)

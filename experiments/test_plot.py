import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


class PlotTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.csv = Path(directory.name) / "results.csv"

    def report(self, *rows):
        header = "dataset,seed,limit_seconds,solver,status,wall_ms,U,P,hard_violations"
        self.csv.write_text("\n".join((header, *rows)), encoding="utf-8")
        return subprocess.run(
            [sys.executable, str(Path(__file__).with_name("plot.py")), str(self.csv), "--table-only"],
            capture_output=True, text=True,
        )

    def test_infeasible_result_cannot_win(self):
        result = self.report("S,1,10,greedy,FEASIBLE,5,0,10,1", "S,1,10,CP-SAT,FEASIBLE,6,1,20,0")
        self.assertEqual(result.returncode, 0, result.stderr)
        report = self.csv.with_name("quality.md").read_text(encoding="utf-8")
        self.assertIn("| S | 10 | greedy | 0/1 |", report)
        self.assertIn("| S | 1 | 10 | Нарушены жёсткие ограничения | 1, 20 | CP-SAT |", report)

    def test_duplicate_run_stops_report(self):
        result = self.report("S,1,10,greedy,FEASIBLE,5,0,10,0", "S,1,10,greedy,FEASIBLE,6,0,90,0")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("dataset=S, seed=1, limit_seconds=10, solver=greedy", result.stderr)
        self.assertFalse(self.csv.with_name("quality.md").exists())

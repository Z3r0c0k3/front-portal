"""Synthetic scores only. No participant data or production thresholds."""

import io
import math
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import patch

import evaluate

HEADER = "task,model,split,subject,session,trial,label,score\n"
VERIFY = """verify,MockA,cal,owner,batch1,a,genuine,0.7
verify,MockA,cal,guest,batch1,b,impostor,0.4
verify,MockA,test,owner,batch2,a,genuine,0.65
verify,MockA,test,guest,batch2,b,impostor,0.7
"""
DETECT = """detect,MockD,cal,owner,batch1,a,face,0.8
detect,MockD,cal,room,batch1,b,background,0.8
detect,MockD,cal,room,batch1,c,background,none
detect,MockD,test,owner,batch2,a,face,none
detect,MockD,test,room,batch2,b,background,0.1
"""


def output(data):
    scores = evaluate.load(io.StringIO(HEADER + data))
    return "\n".join(evaluate.report(scores, 0.01, 0.5))


class SyntheticTests(unittest.TestCase):
    def test_model_specific_cutoffs_and_held_out_equal_score(self):
        other = VERIFY.replace("MockA", "MockB").replace("0.7\n", "0.6\n", 1)
        report = output(VERIFY + other)
        self.assertIn("임계값 0.7", report)
        self.assertIn("임계값 0.6", report)
        self.assertIn("독립 평가  FRR 1/1 (100.00%)  FAR 1/1", report)
        self.assertIn("독립 평가  FRR 0/1", report)
        self.assertIn("표본 또는 다양성 부족", report)
        self.assertIn("독립 평가 FAR 목표 초과", report)
        for private in ("owner", "guest", "batch1", "batch2"):
            self.assertNotIn(private, report)

    def test_detector_budget_and_missing_boxes(self):
        report = output(VERIFY + DETECT)
        self.assertIn("임계값 0.8", report)
        self.assertIn("독립 평가  미검출 1/1 (100.00%)  오검출 0/1", report)
        self.assertIn("보정 목표 FAR ≤ 1.000%", report)

    def test_ties_and_no_acceptable_threshold(self):
        self.assertEqual(evaluate.calibrate([(True, 0.8), (False, 0.8)], 0), math.inf)
        self.assertIn("모두 거부", output(VERIFY.replace("0.4", "0.7")))

    def test_malformed_or_leaking_data_rejected(self):
        for data in (
            "",
            VERIFY + VERIFY,
            VERIFY.replace("batch2", "batch1"),
            VERIFY + DETECT.replace("batch2", "batch1"),
            VERIFY.replace("MockA", ""),
            VERIFY.replace("genuine", "impostor"),
            VERIFY.replace("0.7", "nan"),
            VERIFY.replace("0.7", "1.01"),
            DETECT.replace("0.1", "-0.1"),
            VERIFY + VERIFY.replace("MockA", "MockB").replace("batch2,a", "batch2,c"),
            VERIFY + VERIFY.replace("MockA", "MockB").replace("owner", "someone"),
        ):
            with self.subTest(data=data), self.assertRaises(ValueError):
                output(data)

    def test_cli_writes_no_files_and_does_not_echo_private_records(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "local.csv"
            with patch.object(sys, "argv", ["evaluate.py", str(path)]):
                path.write_text(HEADER + VERIFY, "utf-8-sig")
                with redirect_stdout(io.StringIO()) as out:
                    evaluate.main()
                self.assertIn("임계값 0.7", out.getvalue())
                path.write_text(HEADER + VERIFY.replace("0.65", "private"), "utf-8")
                with (
                    redirect_stderr(io.StringIO()) as err,
                    self.assertRaises(SystemExit),
                ):
                    evaluate.main()
                self.assertNotIn("private", err.getvalue())
                self.assertNotIn("owner", err.getvalue())
                self.assertEqual(list(Path(tmp).iterdir()), [path])

import json
import tempfile
import unittest
from pathlib import Path

from self_improve_flywheel import (
    evaluate_promotion_gate,
    merge_and_dedupe_dpo,
    traces_to_dpo_pairs,
)


class TestSelfImproveFlywheel(unittest.TestCase):
    def test_traces_to_dpo_pairs_refusal_and_bold_digit_repair(self) -> None:
        traces = [
            {
                "rawQuery": "What is my passport number?",
                "preCallDecision": "REFUSE_T2_BELOW_FLOOR",
                "groundingDisposition": "NONE",
                "feedback": "NEGATIVE_THUMBS_DOWN",
                "responsePreview": "Your passport number is 123456.",
            },
            {
                "rawQuery": "When is Hamizan birthday?",
                "preCallDecision": "PROCEED",
                "groundingDisposition": "UNVERIFIED",
                "feedback": "NEGATIVE_THUMBS_DOWN",
                "responsePreview": "- **Muhammad Hamizan**: **3 May 2008** [1]",
            },
        ]
        pairs = traces_to_dpo_pairs(traces)
        self.assertEqual(len(pairs), 2)
        self.assertEqual(pairs[0]["category"], "refusal_and_partial")
        self.assertIn("don't have information", pairs[0]["chosen"][0]["content"])
        self.assertEqual(pairs[1]["chosen"][0]["content"], "- **Muhammad Hamizan**: 3 May 2008 [1]")

    def test_merge_and_dedupe_dpo(self) -> None:
        base = [
            {
                "category": "refusal_and_partial",
                "prompt": [{"role": "user", "content": "What is my tax ID?"}],
                "chosen": [{"role": "assistant", "content": "Based on your notes, I don't have information about tax ID."}],
                "rejected": [{"role": "assistant", "content": "It is 999."}],
            }
        ]
        dup = list(base)
        merged = merge_and_dedupe_dpo(base, dup)
        self.assertEqual(len(merged), 1)

    def test_promotion_gate_blocks_regression(self) -> None:
        baseline = {
            "summary": {
                "overall_pass_rate": 0.97,
                "by_category": {"verbatim_numeric": {"pass_rate": 1.0}},
                "ship_gates": {"all_passed": True},
            }
        }
        regressed = {
            "summary": {
                "overall_pass_rate": 0.94,
                "by_category": {"verbatim_numeric": {"pass_rate": 0.8}},
                "ship_gates": {"all_passed": True},
            }
        }
        ok, reasons = evaluate_promotion_gate(regressed, baseline)
        self.assertFalse(ok)
        self.assertGreaterEqual(len(reasons), 2)

        improved = {
            "summary": {
                "overall_pass_rate": 0.98,
                "by_category": {"verbatim_numeric": {"pass_rate": 1.0}},
                "ship_gates": {"all_passed": True},
            }
        }
        ok2, reasons2 = evaluate_promotion_gate(improved, baseline)
        self.assertTrue(ok2)
        self.assertEqual(reasons2, [])


if __name__ == "__main__":
    unittest.main()

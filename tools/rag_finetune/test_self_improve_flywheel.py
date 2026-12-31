import json
import tempfile
import unittest
from pathlib import Path

from self_improve_flywheel import (
    eval_failures_to_dpo_pairs,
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

    def test_promotion_gate_handles_real_grader_schema(self) -> None:
        passing = {
            "summary": {
                "overall_pass_rate": 0.98,
                "by_category": {"verbatim_numeric": {"pass_rate": 1.0}},
                "ship_gates": {
                    "verbatim_exact_ge_95pct": True,
                    "refusal_recall_ge_90pct": True,
                    "false_refusal_le_5pct": True,
                    "citations_in_bounds_100pct": True,
                    "required_citations_ge_85pct": True,
                    "protocol_parse_ge_95pct": True,
                },
                "all_ship_gates_passed": True,
            }
        }
        ok, reasons = evaluate_promotion_gate(passing)
        self.assertTrue(ok)
        self.assertEqual(reasons, [])

        failing = {
            "summary": {
                "overall_pass_rate": 0.85,
                "ship_gates": {
                    "verbatim_exact_ge_95pct": True,
                    "refusal_recall_ge_90pct": False,
                },
                "all_ship_gates_passed": False,
            }
        }
        ok_fail, reasons_fail = evaluate_promotion_gate(failing)
        self.assertFalse(ok_fail)
        self.assertTrue(any("refusal_recall_ge_90pct" in r for r in reasons_fail))

    def test_eval_failures_to_dpo_pairs_reads_results_key(self) -> None:
        report = {
            "summary": {"all_ship_gates_passed": False},
            "results": [
                {
                    "id": "num_01",
                    "category": "verbatim_numeric",
                    "passed": False,
                    "failures": ["Bold digits detected"],
                    "user": "When is launch?",
                    "system": "Answer from notes.",
                    "response": "Launch is **15 May 2026** [1]",
                },
                {
                    "id": "num_02",
                    "category": "verbatim_numeric",
                    "passed": True,
                    "user": "When is review?",
                    "response": "Review is 16 May 2026 [1]",
                },
            ],
        }
        pairs = eval_failures_to_dpo_pairs(report)
        self.assertEqual(len(pairs), 1)
        self.assertEqual(pairs[0]["chosen"][0]["content"], "Launch is 15 May 2026 [1]")
        self.assertEqual(pairs[0]["rejected"][0]["content"], "Launch is **15 May 2026** [1]")


if __name__ == "__main__":
    unittest.main()

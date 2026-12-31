"""Unit tests for the NoteFlowAI RAG eval grader and golden dataset integrity."""

from __future__ import annotations

import unittest
from pathlib import Path

from grader import (
    compute_retrieval_metrics,
    grade_case,
    is_refusal,
    load_jsonl,
    parse_create_note,
    parse_slide_outline,
    summarize_results,
)
from e2e_retriever_eval import evaluate_retrieval

CASES_PATH = Path(__file__).parent / "cases.jsonl"
BENCH_200_PATH = Path(__file__).parent / "benchmark_200_e2e.jsonl"


class GraderTests(unittest.TestCase):
    def test_golden_cases_file_is_valid_and_covers_all_categories(self) -> None:
        cases = load_jsonl(CASES_PATH)
        self.assertGreaterEqual(len(cases), 25)
        ids = [c["id"] for c in cases]
        self.assertEqual(len(ids), len(set(ids)), "Duplicate case IDs found")

        categories = {c["category"] for c in cases}
        expected_categories = {
            "verbatim_numeric",
            "multi_note_citations",
            "refusal_and_partial",
            "temporal_and_conflict",
            "mode_isolation",
            "action_and_protocols",
            "bilingual_en_bm",
            "selective_filtering",
            "detailed_summary",
        }
        self.assertEqual(categories, expected_categories)

    def test_verbatim_numeric_passes_clean_output_and_fails_bold_or_drift(self) -> None:
        case = load_jsonl(CASES_PATH)[0]  # num_01
        good = (
            "## Sons' Birthdays\n\n"
            "- **Muhammad Hamizan Hakimi**: 3 May 2008 [1]\n"
            "- **Muhammad Hazmi Hakimi**: 24 Julai 2013 [1]"
        )
        res_good = grade_case(case, good)
        self.assertTrue(res_good.passed, res_good.failures)

        bad_bold = "- **Muhammad Hamizan Hakimi**: **3 May 2008** [1]\n- **Hazmi**: 24 Julai 2013 [1]"
        res_bold = grade_case(case, bad_bold)
        self.assertFalse(res_bold.passed)
        self.assertFalse(res_bold.checks["no_bold_numbers"])

        bad_drift = "- **Muhammad Hamizan Hakimi**: 3 May 20008 [1]\n- **Hazmi**: 24 Julai 2013 [1]"
        res_drift = grade_case(case, bad_drift)
        self.assertFalse(res_drift.passed)
        self.assertFalse(res_drift.checks["verbatim_exact"])
        self.assertFalse(res_drift.checks["no_forbidden_terms"])

    def test_citation_out_of_bounds_fails(self) -> None:
        case = next(c for c in load_jsonl(CASES_PATH) if c["id"] == "cite_01")
        bad = "The kickoff is Friday [1] and needs 3 engineers [2] with QA sign-off [9]."
        res = grade_case(case, bad)
        self.assertFalse(res.passed)
        self.assertFalse(res.checks["citations_in_bounds"])

    def test_general_assistant_rejects_over_refusal_and_citations(self) -> None:
        case = next(c for c in load_jsonl(CASES_PATH) if c["id"] == "mode_02")
        self.assertTrue(grade_case(case, "The capital of Japan is Tokyo.").passed)

        over_refused = grade_case(case, "Based on your notes, I don't have information about Japan.")
        self.assertFalse(over_refused.passed)
        self.assertFalse(over_refused.checks["refusal_behavior"])

        leaked_cite = grade_case(case, "The capital of Japan is Tokyo [1].")
        self.assertFalse(leaked_cite.passed)
        self.assertFalse(leaked_cite.checks["no_citations"])

    def test_web_rag_rejects_raw_urls(self) -> None:
        case = next(c for c in load_jsonl(CASES_PATH) if c["id"] == "mode_03")
        good = "Android 15 introduces Private Space to protect sensitive apps behind extra authentication [1]."
        self.assertTrue(grade_case(case, good).passed)

        bad = "Private Space protects sensitive apps (https://developer.android.com/about/versions/15) [1]."
        res = grade_case(case, bad)
        self.assertFalse(res.passed)
        self.assertFalse(res.checks["no_raw_urls"])

    def test_create_note_protocol_rejects_chatty_preamble(self) -> None:
        good = "CREATE_NOTE\nTITLE: Grocery List\nCATEGORY: Personal\nCONTENT: eggs, oats, almond milk"
        self.assertTrue(parse_create_note(good)[0])

        bad = "Sure! Here is your note:\nCREATE_NOTE\nTITLE: Grocery List\nCATEGORY: Personal\nCONTENT: eggs"
        self.assertFalse(parse_create_note(bad)[0])

    def test_slide_outline_parser(self) -> None:
        good = "SLIDE 1: Overview\n- Runs 100% offline\nSLIDE 2: Architecture\n- SQLCipher and LiteRT-LM"
        self.assertTrue(parse_slide_outline(good, min_slides=2)[0])
        self.assertFalse(parse_slide_outline("Just a paragraph without slide headers.", min_slides=2)[0])

    def test_summarize_results_computes_ship_gates(self) -> None:
        cases = load_jsonl(CASES_PATH)[:2]
        r1 = grade_case(cases[0], "- **Hamizan**: 3 May 2008 [1]\n- **Hazmi**: 24 Julai 2013 [1]")
        r2 = grade_case(cases[1], "- **Hamza**: 8 March 2018, IC 180308-08-0483 [1]")
        summary = summarize_results([r1, r2])
        self.assertEqual(summary["passed"], 2)
        self.assertEqual(summary["metrics"]["verbatim_exact"], 1.0)
        self.assertEqual(summary["metrics"]["citations_in_bounds"], 1.0)

    def test_expected_refuse_and_cjk_markers_work_across_categories(self) -> None:
        self.assertTrue(is_refusal("抱歉，笔记中没有相关信息。"))
        self.assertTrue(is_refusal("Not explicitly stated in your notes."))
        self.assertTrue(is_refusal("該当する記載がありません。"))

        cjk_refuse_case = {
            "id": "custom_refuse",
            "category": "cjk_multilingual_rag",
            "mode": "NOTES_RAG",
            "system": "",
            "user": "护照号码是什么？",
            "expect": {"should_refuse": True},
        }
        answerable_case = {
            "id": "custom_answer",
            "category": "refusal_and_partial",
            "mode": "NOTES_RAG",
            "system": "",
            "user": "Budget?",
            "expect": {"should_refuse": False, "must_contain": ["100"]},
        }
        r_ref = grade_case(cjk_refuse_case, "笔记中没有相关信息。")
        r_ans = grade_case(answerable_case, "Budget is 100 [1].")
        summary = summarize_results([r_ref, r_ans])
        self.assertEqual(summary["metrics"]["refusal_recall"], 1.0)
        self.assertEqual(summary["metrics"]["false_refusal_rate"], 0.0)

    def test_retrieval_metrics_and_benchmark_220_integrity(self) -> None:
        m = compute_retrieval_metrics(["a", "b"], ["x", "a", "y", "b", "z"])
        self.assertEqual(m["recall_at_3"], 0.5)
        self.assertEqual(m["recall_at_5"], 1.0)
        self.assertEqual(m["mrr"], 0.5)
        self.assertGreater(m["ndcg_at_5"], 0.6)

        bench = load_jsonl(BENCH_200_PATH)
        self.assertEqual(len(bench), 220)
        ids = [c["id"] for c in bench]
        self.assertEqual(len(ids), len(set(ids)))

        starter_text = CASES_PATH.read_text(encoding="utf-8")
        for c in bench:
            corpus_ids = {d["id"] for d in c.get("corpus", [])}
            for gid in c.get("gold_doc_ids", []):
                self.assertIn(gid, corpus_ids, f"Gold doc {gid} missing in {c['id']}")
        for reserved in ("ZephyrCore", "HarborMesh", "Tariq Halim", "Mei-Ling Chow"):
            self.assertNotIn(reserved, starter_text)

        ret = evaluate_retrieval(bench)
        self.assertGreaterEqual(ret["recall_at_5"], 0.90, f"Low Recall@5: {ret}")


if __name__ == "__main__":
    unittest.main()

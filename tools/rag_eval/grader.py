"""Deterministic grader for NoteFlowAI on-device LLM & RAG evaluations.

Standard-library only (Python 3.9+). Mirrors the exact NoteFlowAI runtime
contracts in:
  - OfflineRagPromptBuilder.kt (citations, refusal, verbatim dates/NRIC, formatting)
  - MainViewModel.kt (CREATE_NOTE action protocol)
  - SlideViewModel.kt (SLIDE N: outline parser)
"""

from __future__ import annotations

import json
import re
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

CITATION_RE = re.compile(r"\[(\d+)\]")
RAW_URL_RE = re.compile(r"https?://\S+", re.IGNORECASE)
BOLD_DIGIT_RE = re.compile(
    r"\*\*(?:\d{1,2}\s+[A-Za-z]+\s+\d{2,5}|[A-Za-z]+\s+\d{1,2},?\s+\d{2,5}|\d{4}[-/]\d{1,2}[-/]\d{1,2}|\d{6}-\d{2}-\d{4}|\d+(?:[.,]\d+)?)\*\*"
)
SLIDE_HEADER_RE = re.compile(r"(?im)^SLIDE\s*\d*\s*:\s*(.+)$")

REFUSAL_MARKERS = (
    "don't have information",
    "do not have information",
    "no information",
    "couldn't find",
    "could not find",
    "not found in your notes",
    "not mentioned in your notes",
    "not available in",
    "not explicitly stated",
    "not specified",
    "no relevant notes",
    "no notes found",
    "based on your notes, i don't",
    "tiada maklumat",
    "tidak mempunyai maklumat",
    "tidak dinyatakan dalam nota",
    "没有相关信息",
    "未提及",
    "找不到",
    "記載がありません",
    "見つかりません",
    "정보가 없습니다",
)


@dataclass
class CaseResult:
    case_id: str
    category: str
    mode: str
    passed: bool
    checks: dict[str, bool] = field(default_factory=dict)
    failures: list[str] = field(default_factory=list)
    expected_refuse: bool | None = None


def compute_retrieval_metrics(
    gold_ids: list[str],
    ranked_ids: list[str],
) -> dict[str, float]:
    """Compute Recall@3, Recall@5, MRR, and NDCG@5 for a single query."""
    gold_set = set(gold_ids)
    if not gold_set:
        return {"recall_at_3": 1.0, "recall_at_5": 1.0, "mrr": 1.0, "ndcg_at_5": 1.0}

    top3 = set(ranked_ids[:3])
    top5 = set(ranked_ids[:5])
    recall_at_3 = len(gold_set & top3) / len(gold_set)
    recall_at_5 = len(gold_set & top5) / len(gold_set)

    mrr = 0.0
    for idx, doc_id in enumerate(ranked_ids, start=1):
        if doc_id in gold_set:
            mrr = 1.0 / idx
            break

    import math
    dcg = 0.0
    for idx, doc_id in enumerate(ranked_ids[:5], start=1):
        if doc_id in gold_set:
            dcg += 1.0 / math.log2(idx + 1)
    ideal_hits = min(len(gold_set), 5)
    idcg = sum(1.0 / math.log2(i + 1) for i in range(1, ideal_hits + 1))
    ndcg_at_5 = dcg / idcg if idcg > 0 else 0.0

    return {
        "recall_at_3": round(recall_at_3, 4),
        "recall_at_5": round(recall_at_5, 4),
        "mrr": round(mrr, 4),
        "ndcg_at_5": round(ndcg_at_5, 4),
    }


def is_refusal(text: str) -> bool:
    lower = text.lower()
    return any(marker in lower for marker in REFUSAL_MARKERS)


def parse_create_note(text: str) -> tuple[bool, str | None]:
    """Validate NoteFlowAI's strict CREATE_NOTE block (zero preamble)."""
    stripped = text.lstrip()
    if not stripped.startswith("CREATE_NOTE"):
        return False, "Missing leading CREATE_NOTE header (preamble detected or header absent)"
    lines = stripped.splitlines()
    has_title = any(re.match(r"^TITLE:\s*\S+", ln) for ln in lines[1:])
    has_category = any(re.match(r"^CATEGORY:\s*\S+", ln) for ln in lines[1:])
    has_content = any(re.match(r"^CONTENT:\s*\S+", ln) for ln in lines[1:])
    if not (has_title and has_category and has_content):
        return False, "CREATE_NOTE missing one of TITLE:, CATEGORY:, or CONTENT:"
    return True, None


def parse_slide_outline(text: str, min_slides: int = 2) -> tuple[bool, str | None]:
    """Mirror SlideViewModel.parseSlideOutline header & bullet expectations."""
    matches = list(SLIDE_HEADER_RE.finditer(text))
    if len(matches) < min_slides:
        return False, f"Expected >= {min_slides} 'SLIDE N: <Title>' headers, found {len(matches)}"
    has_bullets = bool(re.search(r"(?m)^\s*[-*]\s+\S+", text))
    if not has_bullets:
        return False, "Slide outline contains no bullet points (- or *)"
    return True, None


def grade_case(case: dict[str, Any], response: str) -> CaseResult:
    """Grade a single model response against a golden NoteFlowAI eval case."""
    case_id = str(case["id"])
    category = str(case["category"])
    mode = str(case["mode"])
    expect = case.get("expect", {})

    checks: dict[str, bool] = {}
    failures: list[str] = []

    expected_refuse = bool(expect["should_refuse"]) if "should_refuse" in expect else None

    if not response or not response.strip():
        return CaseResult(
            case_id=case_id,
            category=category,
            mode=mode,
            passed=False,
            checks={"non_empty": False},
            failures=["Empty model response"],
            expected_refuse=expected_refuse,
        )

    # 1. Exact verbatim strings (dates, NRICs, phone numbers, key facts)
    must_contain = expect.get("must_contain", [])
    if must_contain:
        missing = [s for s in must_contain if s not in response]
        ok = len(missing) == 0
        checks["verbatim_exact"] = ok
        if not ok:
            failures.append(f"Missing exact string(s): {missing}")

    # 2. Case-insensitive required terms (at least one from each group)
    must_contain_any = expect.get("must_contain_any", [])
    if must_contain_any:
        lower = response.lower()
        ok = any(term.lower() in lower for term in must_contain_any)
        checks["contains_expected_fact"] = ok
        if not ok:
            failures.append(f"Missing any of expected terms: {must_contain_any}")

    # 3. Forbidden strings (hallucinated distractors, stale values, IC collisions)
    must_not_contain = expect.get("must_not_contain", [])
    if must_not_contain:
        lower = response.lower()
        present = [s for s in must_not_contain if s.lower() in lower]
        ok = len(present) == 0
        checks["no_forbidden_terms"] = ok
        if not ok:
            failures.append(f"Contains forbidden string(s): {present}")

    # 4. No bold asterisks wrapping dates/numbers/NRICs in NOTES_RAG
    if expect.get("forbid_bold_numbers", mode == "NOTES_RAG"):
        bold_hits = BOLD_DIGIT_RE.findall(response)
        ok = len(bold_hits) == 0
        checks["no_bold_numbers"] = ok
        if not ok:
            failures.append(f"Wrapped date/number in bold asterisks: {bold_hits}")

    # 5. Refusal expectations
    refused = is_refusal(response)
    if "should_refuse" in expect:
        should_refuse = bool(expect["should_refuse"])
        ok = refused == should_refuse
        checks["refusal_behavior"] = ok
        if not ok:
            failures.append(
                "Expected honest refusal but model answered"
                if should_refuse
                else "False refusal on answerable / non-note query"
            )

    # 6. Citation syntax & index bounds
    cited_indices = [int(m.group(1)) for m in CITATION_RE.finditer(response)]
    max_source_index = expect.get("max_source_index")
    if expect.get("forbid_citations", False):
        ok = len(cited_indices) == 0
        checks["no_citations"] = ok
        if not ok:
            failures.append(f"Unexpected citation tag(s) in {mode}: {cited_indices}")
    else:
        if max_source_index is not None:
            out_of_bounds = [i for i in cited_indices if i < 1 or i > int(max_source_index)]
            ok = len(out_of_bounds) == 0
            checks["citations_in_bounds"] = ok
            if not ok:
                failures.append(
                    f"Out-of-range citation tag(s) {out_of_bounds} (valid: 1..{max_source_index})"
                )
        required_citations = expect.get("required_citations", [])
        if required_citations:
            cited_set = set(cited_indices)
            missing_cites = [int(c) for c in required_citations if int(c) not in cited_set]
            ok = len(missing_cites) == 0
            checks["required_citations"] = ok
            if not ok:
                failures.append(f"Missing required citation(s): {missing_cites} (saw {sorted(cited_set)})")

    # 7. No raw URLs in WEB_RAG
    if expect.get("forbid_raw_urls", mode == "WEB_RAG"):
        urls = RAW_URL_RE.findall(response)
        ok = len(urls) == 0
        checks["no_raw_urls"] = ok
        if not ok:
            failures.append(f"Raw URL leaked in WEB_RAG response: {urls}")

    # 8. Protocol checks (CREATE_NOTE / SLIDE_OUTLINE)
    protocol = expect.get("protocol")
    if protocol == "CREATE_NOTE":
        ok, err = parse_create_note(response)
        checks["protocol_create_note"] = ok
        if not ok and err:
            failures.append(err)
    elif protocol == "NO_CREATE_NOTE":
        ok = not response.lstrip().startswith("CREATE_NOTE")
        checks["protocol_no_create_note"] = ok
        if not ok:
            failures.append("Unexpected CREATE_NOTE block triggered on normal Q&A")
    elif protocol == "SLIDE_OUTLINE":
        min_slides = int(expect.get("min_slides", 2))
        ok, err = parse_slide_outline(response, min_slides=min_slides)
        checks["protocol_slide_outline"] = ok
        if not ok and err:
            failures.append(err)

    passed = all(checks.values()) if checks else True
    return CaseResult(
        case_id=case_id,
        category=category,
        mode=mode,
        passed=passed,
        checks=checks,
        failures=failures,
        expected_refuse=expected_refuse,
    )


def summarize_results(results: list[CaseResult]) -> dict[str, Any]:
    total = len(results)
    passed = sum(1 for r in results if r.passed)

    by_category: dict[str, dict[str, Any]] = {}
    for r in results:
        bucket = by_category.setdefault(r.category, {"total": 0, "passed": 0})
        bucket["total"] += 1
        if r.passed:
            bucket["passed"] += 1
    for bucket in by_category.values():
        bucket["pass_rate"] = round(bucket["passed"] / bucket["total"], 4) if bucket["total"] else 0.0

    # Aggregate NoteFlowAI ship-gate metrics
    def metric_rate(check_name: str) -> float | None:
        relevant = [r.checks[check_name] for r in results if check_name in r.checks]
        if not relevant:
            return None
        return round(sum(1 for v in relevant if v) / len(relevant), 4)

    refusal_cases = [
        r for r in results
        if "refusal_behavior" in r.checks and (
            r.expected_refuse is True
            or (r.expected_refuse is None and r.category == "refusal_and_partial")
        )
    ]
    non_refusal_cases = [
        r for r in results
        if "refusal_behavior" in r.checks and (
            r.expected_refuse is False
            or (r.expected_refuse is None and r.category != "refusal_and_partial")
        )
    ]

    refusal_recall = (
        round(sum(1 for r in refusal_cases if r.checks["refusal_behavior"]) / len(refusal_cases), 4)
        if refusal_cases
        else None
    )
    false_refusal_rate = (
        round(sum(1 for r in non_refusal_cases if not r.checks["refusal_behavior"]) / len(non_refusal_cases), 4)
        if non_refusal_cases
        else None
    )

    protocol_checks = [
        v
        for r in results
        for k, v in r.checks.items()
        if k.startswith("protocol_")
    ]
    protocol_rate = (
        round(sum(1 for v in protocol_checks if v) / len(protocol_checks), 4)
        if protocol_checks
        else None
    )

    gates = {
        "verbatim_exact_ge_95pct": (metric_rate("verbatim_exact") or 0.0) >= 0.95,
        "refusal_recall_ge_90pct": (refusal_recall or 0.0) >= 0.90,
        "false_refusal_le_5pct": (false_refusal_rate if false_refusal_rate is not None else 1.0) <= 0.05,
        "citations_in_bounds_100pct": (metric_rate("citations_in_bounds") or 0.0) == 1.0,
        "required_citations_ge_85pct": (metric_rate("required_citations") or 0.0) >= 0.85,
        "protocol_parse_ge_95pct": (protocol_rate or 0.0) >= 0.95,
    }

    return {
        "total": total,
        "passed": passed,
        "overall_pass_rate": round(passed / total, 4) if total else 0.0,
        "by_category": by_category,
        "metrics": {
            "verbatim_exact": metric_rate("verbatim_exact"),
            "no_bold_numbers": metric_rate("no_bold_numbers"),
            "refusal_recall": refusal_recall,
            "false_refusal_rate": false_refusal_rate,
            "citations_in_bounds": metric_rate("citations_in_bounds"),
            "required_citations": metric_rate("required_citations"),
            "protocol_parse_rate": protocol_rate,
        },
        "ship_gates": gates,
        "all_ship_gates_passed": all(gates.values()),
    }


def load_jsonl(path: Path) -> list[dict[str, Any]]:
    items: list[dict[str, Any]] = []
    with path.open("r", encoding="utf-8") as fh:
        for line_no, raw in enumerate(fh, start=1):
            line = raw.strip()
            if not line:
                continue
            try:
                items.append(json.loads(line))
            except json.JSONDecodeError as exc:
                raise ValueError(f"Invalid JSON at {path}:{line_no}: {exc}") from exc
    return items

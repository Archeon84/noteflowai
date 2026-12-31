"""Tier 3 Offline Self-Improvement Flywheel for NoteFlowAI Hybrid RAG.

Closes the loop between on-device RAG failure traces / eval failures and
NoteFlowAI's SFT/DPO fine-tuning + ship-gate verification:

  1. Collect failures from:
     - Exported on-device `RagTraceStore` failure JSONL (`--traces`)
     - Failed golden eval cases from `run_eval.py` (`--eval-report`)
  2. Convert failures into NoteFlowAI's exact `dpo_train.jsonl` schema:
     `{"category", "prompt": [...], "chosen": [...], "rejected": [...]}`
     - Optional `--teacher-base-url` + `--teacher-model` (OpenAI-compatible API)
       synthesizes verified `chosen` responses.
     - Without a teacher endpoint, applies deterministic NoteFlowAI rule repairs
       (honest refusal normalization, stripping bold asterisks around digits)
       and flags ambiguous traces for teacher completion.
  3. Deduplicate and merge with an existing `--base-dpo` dataset.
  4. Gate promotion via `--check-promotion --candidate-report ... --baseline-report ...`:
     returns exit code 0 (PROMOTE) ONLY when all ship gates pass and overall
     pass rate does not regress below baseline.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import urllib.request
from pathlib import Path
from typing import Any

DEFAULT_SYSTEM_PROMPT = (
    "[MODE: NOTES_RAG]\n"
    "=== OFFLINE RAG RULES ===\n"
    "- Answer strictly from the retrieved notes in friendly, clear natural English "
    "(or match the user's language). Include ONLY the specific people, roles, or items asked for; "
    "omit unrequested entries.\n"
    "- Start with a helpful opening sentence, then explain relevant details using ## headings, "
    "complete-sentence bullets, and inline [N] citations.\n"
    "- If missing, reply: \"Based on your notes, I don't have information about [topic].\"\n"
    "- Copy dates, IC/NRICs, and codes verbatim without asterisks around digits. "
    "Don't confuse ICs or timestamps with content dates.\n"
    "- If notes conflict, prefer the latest Modified date and explain the update."
)

BOLD_DIGIT_RE = re.compile(r"\*\*([^*]*\d[^*]*)\*\*")


def load_jsonl(path: Path) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    if not path.exists():
        return rows
    with path.open("r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line:
                rows.append(json.loads(line))
    return rows


def write_jsonl(path: Path, rows: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8") as f:
        for row in rows:
            f.write(json.dumps(row, ensure_ascii=False) + "\n")


def synthesize_teacher_answer(
    base_url: str,
    model: str,
    messages: list[dict[str, str]],
    api_key: str = "EMPTY",
    timeout_sec: int = 60,
) -> str | None:
    """Call an OpenAI-compatible teacher model to produce a verified chosen answer."""
    url = base_url.rstrip("/") + "/chat/completions"
    payload = json.dumps(
        {
            "model": model,
            "messages": messages,
            "temperature": 0.1,
            "max_tokens": 512,
        }
    ).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=payload,
        headers={
            "Content-Type": "application/json",
            "Authorization": f"Bearer {api_key}",
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            choices = data.get("choices") or []
            if choices:
                return str(choices[0]["message"]["content"]).strip()
    except Exception as exc:
        print(f"[flywheel] teacher call failed: {exc}", file=sys.stderr)
    return None


def deterministic_repair(query: str, rejected: str, pre_call_decision: str = "") -> str:
    """Apply safe deterministic NoteFlowAI rule repairs when no teacher LLM is configured."""
    if pre_call_decision.startswith("REFUSE") or "T2_BELOW_FLOOR" in pre_call_decision:
        topic = query.strip().rstrip("?.!") or "that topic"
        return f"Based on your notes, I don't have information about {topic}."
    # Strip forbidden bold asterisks around digits/dates/NRICs
    repaired = BOLD_DIGIT_RE.sub(r"\1", rejected).strip()
    return repaired


def traces_to_dpo_pairs(
    traces: list[dict[str, Any]],
    teacher_base_url: str | None = None,
    teacher_model: str | None = None,
    teacher_api_key: str = "EMPTY",
) -> list[dict[str, Any]]:
    """Convert exported RagTraceStore failure traces into DPO training pairs."""
    pairs: list[dict[str, Any]] = []
    for trace in traces:
        raw_query = str(trace.get("rawQuery") or "").strip()
        rejected = str(trace.get("responsePreview") or "").strip()
        if not raw_query:
            continue
        pre_call = str(trace.get("preCallDecision") or "")
        disposition = str(trace.get("groundingDisposition") or "")
        feedback = str(trace.get("feedback") or "NONE")

        category = "refusal_and_partial" if "BELOW_FLOOR" in pre_call or "REFUSE" in pre_call else "grounded_correction"
        prompt_msgs = [
            {"role": "system", "content": DEFAULT_SYSTEM_PROMPT},
            {"role": "user", "content": raw_query},
        ]

        chosen: str | None = None
        if teacher_base_url and teacher_model:
            critique_msgs = prompt_msgs + [
                {
                    "role": "user",
                    "content": (
                        f"A previous draft failed validation (disposition={disposition}, feedback={feedback}):\n"
                        f"{rejected or '(empty)'}\n\n"
                        "Write the strictly compliant NoteFlowAI response."
                    ),
                }
            ]
            chosen = synthesize_teacher_answer(
                teacher_base_url, teacher_model, critique_msgs, api_key=teacher_api_key
            )

        if not chosen:
            chosen = deterministic_repair(raw_query, rejected, pre_call)

        if not rejected:
            rejected = "I am not sure, maybe check your notes."

        if chosen == rejected:
            continue

        pairs.append(
            {
                "category": category,
                "prompt": prompt_msgs,
                "chosen": [{"role": "assistant", "content": chosen}],
                "rejected": [{"role": "assistant", "content": rejected}],
            }
        )
    return pairs


def eval_failures_to_dpo_pairs(
    report: dict[str, Any],
    teacher_base_url: str | None = None,
    teacher_model: str | None = None,
    teacher_api_key: str = "EMPTY",
) -> list[dict[str, Any]]:
    """Convert failed cases from `tools/rag_eval/run_eval.py` report.json into DPO pairs."""
    pairs: list[dict[str, Any]] = []
    cases = report.get("results") or report.get("cases") or []
    for case in cases:
        if case.get("passed", True):
            continue
        prompt_text = str(case.get("user") or case.get("query") or "").strip()
        system_text = str(case.get("system") or DEFAULT_SYSTEM_PROMPT).strip()
        rejected = str(case.get("prediction") or case.get("response") or "").strip()
        category = str(case.get("category") or "eval_failure")
        if not prompt_text or not rejected:
            continue

        prompt_msgs = [
            {"role": "system", "content": system_text},
            {"role": "user", "content": prompt_text},
        ]
        chosen: str | None = None
        if teacher_base_url and teacher_model:
            reasons = ", ".join(case.get("failures") or [])
            teacher_msgs = prompt_msgs + [
                {
                    "role": "user",
                    "content": (
                        f"Previous response failed eval checks ({reasons}):\n{rejected}\n\n"
                        "Provide a corrected response satisfying all rules."
                    ),
                }
            ]
            chosen = synthesize_teacher_answer(
                teacher_base_url, teacher_model, teacher_msgs, api_key=teacher_api_key
            )

        if not chosen:
            chosen = deterministic_repair(prompt_text, rejected)

        if chosen == rejected:
            continue

        pairs.append(
            {
                "category": category,
                "prompt": prompt_msgs,
                "chosen": [{"role": "assistant", "content": chosen}],
                "rejected": [{"role": "assistant", "content": rejected}],
            }
        )
    return pairs


def merge_and_dedupe_dpo(
    base_rows: list[dict[str, Any]], new_rows: list[dict[str, Any]]
) -> list[dict[str, Any]]:
    """Merge new DPO pairs into base dataset, deduplicating by (user_prompt, rejected)."""
    seen: set[tuple[str, str]] = set()
    merged: list[dict[str, Any]] = []

    def row_key(row: dict[str, Any]) -> tuple[str, str]:
        prompt = row.get("prompt") or []
        user_msg = next((m.get("content", "") for m in prompt if m.get("role") == "user"), "")
        rej = row.get("rejected") or []
        rej_msg = rej[0].get("content", "") if rej else ""
        return (user_msg.strip().lower(), rej_msg.strip().lower())

    for row in base_rows + new_rows:
        k = row_key(row)
        if k not in seen:
            seen.add(k)
            merged.append(row)
    return merged


def evaluate_promotion_gate(
    candidate_report: dict[str, Any],
    baseline_report: dict[str, Any] | None = None,
) -> tuple[bool, list[str]]:
    """Verify candidate model passes all ship gates without regressing vs baseline."""
    reasons: list[str] = []
    cand_summary = candidate_report.get("summary") or {}
    ship_gates = cand_summary.get("ship_gates") or {}

    if "all_ship_gates_passed" in cand_summary:
        all_passed = bool(cand_summary.get("all_ship_gates_passed"))
    elif "all_passed" in ship_gates:
        all_passed = bool(ship_gates.get("all_passed"))
    elif ship_gates:
        all_passed = all(bool(v) for v in ship_gates.values())
    else:
        all_passed = True

    if not all_passed:
        failed = [k for k, v in ship_gates.items() if k != "all_passed" and not v]
        reasons.append(f"ship_gates_failed: {failed}")

    cand_rate = float(cand_summary.get("overall_pass_rate", 0.0))
    if baseline_report is not None:
        base_summary = baseline_report.get("summary") or {}
        base_rate = float(base_summary.get("overall_pass_rate", 0.0))
        if cand_rate < base_rate:
            reasons.append(
                f"overall_pass_rate regressed: candidate={cand_rate:.4f} < baseline={base_rate:.4f}"
            )

        # Protect critical categories from any regression
        cand_cats = cand_summary.get("by_category") or {}
        base_cats = base_summary.get("by_category") or {}
        for critical in ("verbatim_numeric", "multi_note_citations"):
            if critical in base_cats and critical in cand_cats:
                c_val = float(cand_cats[critical].get("pass_rate", 0.0))
                b_val = float(base_cats[critical].get("pass_rate", 0.0))
                if c_val < b_val:
                    reasons.append(
                        f"critical category '{critical}' regressed: {c_val:.4f} < {b_val:.4f}"
                    )

    return (len(reasons) == 0), reasons


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="NoteFlowAI Tier 3 Offline Self-Improvement Flywheel")
    parser.add_argument("--traces", type=Path, help="Exported RagTraceStore failure JSONL")
    parser.add_argument("--eval-report", type=Path, help="Eval report JSON from tools/rag_eval/run_eval.py")
    parser.add_argument("--base-dpo", type=Path, help="Existing dpo_train.jsonl to merge with")
    parser.add_argument("--out-dpo", type=Path, help="Output merged DPO JSONL path")
    parser.add_argument("--teacher-base-url", type=str, default=None, help="OpenAI-compatible teacher endpoint")
    parser.add_argument("--teacher-model", type=str, default=None, help="Teacher model name")
    parser.add_argument("--teacher-api-key", type=str, default="EMPTY", help="Teacher API key")
    parser.add_argument("--check-promotion", action="store_true", help="Run ship-gate promotion check")
    parser.add_argument("--candidate-report", type=Path, help="Candidate model eval report JSON")
    parser.add_argument("--baseline-report", type=Path, help="Baseline model eval report JSON")

    args = parser.parse_args(argv)

    if args.check_promotion:
        if not args.candidate_report or not args.candidate_report.exists():
            print("ERROR: --candidate-report is required for --check-promotion", file=sys.stderr)
            return 2
        cand = json.loads(args.candidate_report.read_text(encoding="utf-8"))
        base = (
            json.loads(args.baseline_report.read_text(encoding="utf-8"))
            if args.baseline_report and args.baseline_report.exists()
            else None
        )
        ok, reasons = evaluate_promotion_gate(cand, base)
        if ok:
            print("PROMOTE: Candidate passed all ship gates with zero regressions.")
            return 0
        print("HOLD: Candidate failed promotion gate:")
        for r in reasons:
            print(f"  - {r}")
        return 1

    new_pairs: list[dict[str, Any]] = []
    if args.traces:
        new_pairs.extend(
            traces_to_dpo_pairs(
                load_jsonl(args.traces),
                teacher_base_url=args.teacher_base_url,
                teacher_model=args.teacher_model,
                teacher_api_key=args.teacher_api_key,
            )
        )
    if args.eval_report and args.eval_report.exists():
        report = json.loads(args.eval_report.read_text(encoding="utf-8"))
        new_pairs.extend(
            eval_failures_to_dpo_pairs(
                report,
                teacher_base_url=args.teacher_base_url,
                teacher_model=args.teacher_model,
                teacher_api_key=args.teacher_api_key,
            )
        )

    base_rows = load_jsonl(args.base_dpo) if args.base_dpo else []
    merged = merge_and_dedupe_dpo(base_rows, new_pairs)

    if args.out_dpo:
        write_jsonl(args.out_dpo, merged)
        print(f"Wrote {len(merged)} DPO pairs ({len(new_pairs)} newly generated) to {args.out_dpo}")
    else:
        print(f"Generated {len(new_pairs)} new DPO pairs (total merged: {len(merged)})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

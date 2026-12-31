"""Run and grade NoteFlowAI's golden RAG & protocol eval suite.

Supports four execution modes:
  1. Grade existing predictions:
       python tools/rag_eval/run_eval.py --predictions preds.jsonl
  2. Run a local .litertlm model in-process via `litert_lm` Python API (fastest, loads once):
       <litert-lm-python> tools/rag_eval/run_eval.py --backend litert-py --model ./model.litertlm
  3. Run a local .litertlm model via the `litert-lm` CLI:
       python tools/rag_eval/run_eval.py --backend litert-lm --model ./model.litertlm
  4. Run any OpenAI-compatible endpoint (Ollama, LM Studio, vLLM, etc.):
       python tools/rag_eval/run_eval.py --backend openai --base-url http://localhost:11434/v1 --model qwen2.5:1.5b
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
import urllib.request
from pathlib import Path
from typing import Any

from grader import CaseResult, grade_case, load_jsonl, summarize_results

DEFAULT_CASES_PATH = Path(__file__).parent / "cases.jsonl"


def _extract_litert_message_text(msg: Any) -> str:
    """Extract plain text from a litert_lm Message (dict-like or object)."""
    if isinstance(msg, str):
        return msg.strip()
    if isinstance(msg, dict):
        content = msg.get("content", "")
        if isinstance(content, str):
            return content.strip()
        if isinstance(content, list):
            parts: list[str] = []
            for item in content:
                if isinstance(item, str):
                    parts.append(item)
                elif isinstance(item, dict) and item.get("type") == "text":
                    parts.append(str(item.get("text", "")))
                elif hasattr(item, "text"):
                    parts.append(str(item.text))
            return "".join(parts).strip()
    if hasattr(msg, "to_json"):
        return _extract_litert_message_text(msg.to_json())
    return str(msg).strip()


def run_litert_py_batch(
    model_path: str,
    cases: list[dict[str, Any]],
    device_backend: str = "auto",
    max_num_tokens: int = 4096,
    max_output_tokens: int = 768,
) -> list[dict[str, Any]]:
    """Load a .litertlm model ONCE via litert_lm Python API and run all eval cases."""
    import litert_lm  # Imported lazily so stdlib-only usage needs no deps

    litert_lm.set_min_log_severity(litert_lm.LogSeverity.ERROR)

    engine = None
    active_backend = "none"
    if device_backend in ("auto", "gpu"):
        try:
            engine = litert_lm.Engine(
                model_path,
                backend=litert_lm.Backend.GPU(),
                max_num_tokens=max_num_tokens,
            )
            active_backend = "GPU"
        except Exception as exc:
            if device_backend == "gpu":
                raise
            print(f"[litert-py] GPU init failed ({exc}); falling back to CPU", file=sys.stderr)

    if engine is None:
        engine = litert_lm.Engine(
            model_path,
            backend=litert_lm.Backend.CPU(),
            max_num_tokens=max_num_tokens,
        )
        active_backend = "CPU"

    print(f"[litert-py] Loaded {Path(model_path).name} on {active_backend}", file=sys.stderr)

    rows: list[dict[str, Any]] = []
    sampler = litert_lm.SamplerConfig(top_k=1, top_p=0.1, temperature=0.01, seed=0)
    thinking = litert_lm.ThinkingConfig(enable_thinking=False)
    rep_penalty = litert_lm.RepetitionPenaltyConfig(repetition_penalty=1.08)

    with engine:
        for idx, case in enumerate(cases, start=1):
            t0 = time.perf_counter()
            conv = engine.create_conversation(
                system_message=case.get("system") or None,
                sampler_config=sampler,
                thinking_config=thinking,
                max_output_tokens=max_output_tokens,
            )
            try:
                msg = conv.send_message(
                    case["user"],
                    repetition_penalty_config=rep_penalty,
                    max_output_tokens=max_output_tokens,
                    thinking_config=thinking,
                )
                response = _extract_litert_message_text(msg)
            finally:
                close_fn = getattr(conv, "close", None)
                if callable(close_fn):
                    close_fn()
            elapsed_ms = round((time.perf_counter() - t0) * 1000, 1)
            rows.append(
                {
                    "id": case["id"],
                    "response": response,
                    "latency_ms": elapsed_ms,
                    "backend": active_backend,
                }
            )
            print(f"[{idx}/{len(cases)}] {case['id']} ({elapsed_ms} ms)", file=sys.stderr)

    return rows


def infer_litert_lm(model_path: str, system: str, user: str, timeout_sec: int) -> str:
    combined_prompt = f"{system}\n\nUser Query: {user}" if system else user
    cmd = ["litert-lm", "run", model_path, "--prompt", combined_prompt]
    proc = subprocess.run(
        cmd,
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=timeout_sec,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"litert-lm failed (exit {proc.returncode}): {proc.stderr.strip()}")
    return proc.stdout.strip()


def infer_openai_compat(
    base_url: str,
    model: str,
    system: str,
    user: str,
    api_key: str,
    timeout_sec: int,
) -> str:
    url = base_url.rstrip("/") + "/chat/completions"
    payload = {
        "model": model,
        "temperature": 0.01,
        "max_tokens": 768,
        "messages": [
            {"role": "system", "content": system},
            {"role": "user", "content": user},
        ],
    }
    headers = {"Content-Type": "application/json"}
    if api_key:
        headers["Authorization"] = f"Bearer {api_key}"

    req = urllib.request.Request(
        url,
        data=json.dumps(payload).encode("utf-8"),
        headers=headers,
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
        body = json.loads(resp.read().decode("utf-8"))
    return body["choices"][0]["message"]["content"].strip()


def format_report(summary: dict[str, Any], results: list[CaseResult]) -> str:
    lines = [
        f"Overall: {summary['passed']}/{summary['total']} ({summary['overall_pass_rate'] * 100:.1f}%)",
        "",
        "By Category:",
    ]
    for cat, stats in sorted(summary["by_category"].items()):
        lines.append(
            f"  - {cat:<24} {stats['passed']:>2}/{stats['total']:<2} ({stats['pass_rate'] * 100:5.1f}%)"
        )

    lines.append("")
    lines.append("Ship Gates:")
    for gate, ok in summary["ship_gates"].items():
        status = "PASS" if ok else "FAIL"
        lines.append(f"  [{status}] {gate}")

    failed = [r for r in results if not r.passed]
    if failed:
        lines.append("")
        lines.append(f"Failed Cases ({len(failed)}):")
        for r in failed:
            lines.append(f"  - {r.case_id} ({r.category}): " + "; ".join(r.failures))

    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="NoteFlowAI RAG & protocol eval runner")
    parser.add_argument("--cases", type=Path, default=DEFAULT_CASES_PATH, help="Path to golden cases JSONL")
    parser.add_argument("--predictions", type=Path, help="Pre-generated JSONL with {id, response} rows")
    parser.add_argument("--backend", choices=["litert-py", "litert-lm", "openai"], help="Live inference backend")
    parser.add_argument("--device", choices=["auto", "gpu", "cpu"], default="auto", help="LiteRT-LM device backend")
    parser.add_argument("--max-num-tokens", type=int, default=4096, help="KV cache max_num_tokens for litert-py")
    parser.add_argument("--model", type=str, help="Model path (.litertlm) or model ID (openai backend)")
    parser.add_argument("--base-url", type=str, default="http://localhost:11434/v1", help="OpenAI-compatible base URL")
    parser.add_argument("--api-key", type=str, default=os.environ.get("OPENAI_API_KEY", ""), help="Optional API key")
    parser.add_argument("--timeout", type=int, default=120, help="Per-case inference timeout in seconds")
    parser.add_argument("--save-predictions", type=Path, help="Write raw {id, response, latency_ms} JSONL")
    parser.add_argument("--report-json", type=Path, help="Write structured JSON report")
    args = parser.parse_args(argv)

    if not args.predictions and not args.backend:
        parser.error("Provide either --predictions <file> or --backend <litert-lm|openai> --model <model>.")
    if args.backend and not args.model:
        parser.error("--model is required when --backend is set.")

    cases = load_jsonl(args.cases)
    pred_map: dict[str, str] = {}
    pred_rows: list[dict[str, Any]] = []

    if args.predictions:
        for row in load_jsonl(args.predictions):
            pred_map[str(row["id"])] = str(row.get("response", ""))
    elif args.backend == "litert-py":
        pred_rows = run_litert_py_batch(
            model_path=args.model,
            cases=cases,
            device_backend=args.device,
            max_num_tokens=args.max_num_tokens,
        )
        for row in pred_rows:
            pred_map[str(row["id"])] = str(row["response"])
    else:
        for idx, case in enumerate(cases, start=1):
            t0 = time.perf_counter()
            if args.backend == "litert-lm":
                response = infer_litert_lm(args.model, case["system"], case["user"], args.timeout)
            else:
                response = infer_openai_compat(
                    args.base_url, args.model, case["system"], case["user"], args.api_key, args.timeout
                )
            elapsed_ms = round((time.perf_counter() - t0) * 1000, 1)
            pred_map[case["id"]] = response
            pred_rows.append({"id": case["id"], "response": response, "latency_ms": elapsed_ms})
            print(f"[{idx}/{len(cases)}] {case['id']} ({elapsed_ms} ms)", file=sys.stderr)

    if pred_rows and args.save_predictions:
        args.save_predictions.parent.mkdir(parents=True, exist_ok=True)
        with args.save_predictions.open("w", encoding="utf-8") as fh:
            for row in pred_rows:
                fh.write(json.dumps(row, ensure_ascii=False) + "\n")

    results = [grade_case(case, pred_map.get(str(case["id"]), "")) for case in cases]
    summary = summarize_results(results)

    print(format_report(summary, results))

    if args.report_json:
        args.report_json.parent.mkdir(parents=True, exist_ok=True)
        payload = {
            "summary": summary,
            "results": [
                {
                    "id": r.case_id,
                    "category": r.category,
                    "mode": r.mode,
                    "passed": r.passed,
                    "checks": r.checks,
                    "failures": r.failures,
                    "user": case.get("user", ""),
                    "system": case.get("system", ""),
                    "response": pred_map.get(str(r.case_id), ""),
                }
                for case, r in zip(cases, results)
            ],
        }
        args.report_json.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")

    return 0 if summary["all_ship_gates_passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

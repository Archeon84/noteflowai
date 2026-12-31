"""Evaluate any local/HF Qwen3.5 checkpoint directly on NoteFlowAI's 29-case eval suite."""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
from pathlib import Path

import torch
from transformers import AutoModelForImageTextToText, AutoTokenizer

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "rag_eval"))
from grader import grade_case, load_jsonl, summarize_results  # noqa: E402
from run_eval import format_report  # noqa: E402


def main() -> int:
    parser = argparse.ArgumentParser(description="Evaluate HF Qwen3.5 checkpoint on NoteFlowAI golden eval")
    parser.add_argument("--model", required=True, help="Local merged HF directory or HF repo ID")
    parser.add_argument("--cases", type=Path, default=REPO_ROOT / "tools" / "rag_eval" / "cases.jsonl")
    parser.add_argument("--save-predictions", type=Path)
    parser.add_argument("--report-json", type=Path)
    parser.add_argument("--max-new-tokens", type=int, default=512)
    args = parser.parse_args()

    os.environ.setdefault("HF_HOME", str((REPO_ROOT / "tools" / "rag_finetune" / "outputs" / "_hf_cache").resolve()))
    os.environ.setdefault("HF_HUB_DISABLE_XET", "1")

    torch.backends.cuda.enable_flash_sdp(False)
    torch.backends.cuda.enable_mem_efficient_sdp(False)
    torch.backends.cuda.enable_math_sdp(True)

    tokenizer = AutoTokenizer.from_pretrained(args.model)
    model = AutoModelForImageTextToText.from_pretrained(
        args.model,
        dtype=torch.float32,
        attn_implementation="eager",
        device_map={"": 0},
    )
    model.eval()

    cases = load_jsonl(args.cases)
    pred_rows = []
    results = []

    for idx, case in enumerate(cases, start=1):
        prompt = tokenizer.apply_chat_template(
            [
                {"role": "system", "content": case["system"]},
                {"role": "user", "content": case["user"]},
            ],
            tokenize=False,
            add_generation_prompt=True,
            enable_thinking=False,
        )
        inputs = tokenizer(prompt, return_tensors="pt").to(model.device)
        t0 = time.perf_counter()
        with torch.no_grad():
            out_ids = model.generate(
                **inputs,
                max_new_tokens=args.max_new_tokens,
                do_sample=False,
                repetition_penalty=1.08,
                pad_token_id=tokenizer.eos_token_id,
            )
        gen_ids = out_ids[0][inputs["input_ids"].shape[1]:]
        response = tokenizer.decode(gen_ids, skip_special_tokens=True).strip()
        elapsed_ms = round((time.perf_counter() - t0) * 1000, 1)

        pred_rows.append({"id": case["id"], "response": response, "latency_ms": elapsed_ms, "backend": "PyTorch-CUDA"})
        results.append(grade_case(case, response))
        print(f"[{idx}/{len(cases)}] {case['id']} ({elapsed_ms} ms)", file=sys.stderr)

    if args.save_predictions:
        args.save_predictions.parent.mkdir(parents=True, exist_ok=True)
        with args.save_predictions.open("w", encoding="utf-8") as fh:
            for row in pred_rows:
                fh.write(json.dumps(row, ensure_ascii=False) + "\n")

    summary = summarize_results(results)
    print(format_report(summary, results))

    if args.report_json:
        args.report_json.parent.mkdir(parents=True, exist_ok=True)
        args.report_json.write_text(
            json.dumps(
                {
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
                            "response": pred["response"],
                        }
                        for case, pred, r in zip(cases, pred_rows, results)
                    ],
                },
                indent=2,
                ensure_ascii=False,
            ),
            encoding="utf-8",
        )

    return 0 if summary["all_ship_gates_passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

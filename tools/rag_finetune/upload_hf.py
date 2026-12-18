"""Upload an exported NoteFlowAI .litertlm model + model card to Hugging Face."""

from __future__ import annotations

import argparse
import os
from pathlib import Path

os.environ.setdefault("HF_HUB_DISABLE_XET", "1")
from huggingface_hub import HfApi

MODEL_CARD = """---
license: apache-2.0
base_model: Qwen/Qwen3.5-0.8B
tags:
  - litert-lm
  - litert
  - on-device
  - rag
  - qwen3_5
  - noteflowai
---

# NoteFlow Qwen3.5-0.8B RAG (LiteRT-LM INT8)

Fine-tuned variant of **Qwen/Qwen3.5-0.8B** (LoRA SFT + DPO) exported to **Google LiteRT-LM (`.litertlm`)** with `dynamic_wi8_afp32` quantization and GPU composites for on-device Android RAG in [NoteFlow AI](https://github.com/Archeon84/noteflowai).

## Held-Out Benchmark Results (`litert-lm 0.20.1`)

Evaluated on NoteFlowAI's 36-case held-out RAG, selective role-filtering, detailed explanation, & protocol suite (greedy decoding, thinking disabled):

| Metric | Stock Qwen3.5-0.8B | Stock Gemma 4 E2B | **NoteFlow Qwen3.5-0.8B v4 (`.litertlm`)** |
| :--- | :---: | :---: | :---: |
| Overall Pass Rate | 44.8% (13/29) | 62.1% (18/29) | **97.2% (35/36) GPU / 94.4% (34/36) CPU** |
| Detailed Friendly Explanations | — | — | **100.0% (2/2) GPU / 50.0% (1/2) CPU** |
| Selective Role/Subset Filtering | — | — | **100.0% (5/5)** |
| Verbatim Dates / NRIC / Numbers | 89.5% | 84.2% | **100.0% (5/5)** |
| Inline `[N]` Citations | 21.1% | 57.9% | **100.0% (4/4)** |
| Temporal & Conflict Resolution | 0.0% | 0.0% | **100.0% (4/4)** |
| Bilingual EN / Bahasa Melayu | 0.0% | 0.0% | **100.0% (2/2)** |
| Mode Isolation (No Over-Refusal / No `[N]` Leaks) | 50.0% | 100.0% | **100.0% (4/4)** |
| Protocol Parse (`CREATE_NOTE` / `SLIDE`) | 100.0% | 75.0% | **100.0% (5/5)** |
| Refusal & Partial Refusal | — | — | **80.0% (4/5)** |
| File Size | 791 MB | 2,588 MB | **754 MB** (`790,626,304` bytes) |

## Artifacts
- `noteflow-qwen3.5-0.8b-rag-v4.litertlm` (latest) — Warm, detailed natural English explanations with complete-sentence bullets, `##` headings, 100% selective filtering, citations, temporal conflict, mode isolation, and protocol parsing; INT8 dynamic weights (`dynamic_wi8_afp32`), `cpu_gpu` target, `apply_gpu_composites=True`, `max_num_tokens=4096`.
- `noteflow-qwen3.5-0.8b-rag-v3.litertlm` — Adds selective role/subset filtering (EN/BM family roles, invoices, team/task filters).
- `noteflow-qwen3.5-0.8b-rag-v2.litertlm` — Previous release.
"""


def main() -> None:
    parser = argparse.ArgumentParser(description="Upload .litertlm bundle to Hugging Face")
    parser.add_argument(
        "--model-file",
        type=Path,
        default=Path("tools/rag_finetune/outputs_v4b/litertlm_export/model.litertlm"),
    )
    parser.add_argument("--repo-name", default="noteflow-qwen3.5-0.8b-litertlm")
    parser.add_argument("--remote-file", default="noteflow-qwen3.5-0.8b-rag-v4.litertlm")
    args = parser.parse_args()

    api = HfApi()
    who = api.whoami()
    repo_id = f"{who['name']}/{args.repo_name}" if "/" not in args.repo_name else args.repo_name
    print(f"[HF] Authenticated as {who['name']} -> target repo: {repo_id}", flush=True)

    url = api.create_repo(repo_id=repo_id, repo_type="model", private=False, exist_ok=True)
    print(f"[HF] Repo ready: {url}", flush=True)

    api.upload_file(
        path_or_fileobj=MODEL_CARD.encode("utf-8"),
        path_in_repo="README.md",
        repo_id=repo_id,
        commit_message="Update NoteFlow Qwen3.5-0.8B RAG v4 model card",
    )
    print("[HF] Uploaded README.md", flush=True)

    size_mb = args.model_file.stat().st_size / 1e6
    print(f"[HF] Uploading {args.model_file} ({size_mb:.1f} MB) -> {args.remote_file}...", flush=True)
    api.upload_file(
        path_or_fileobj=str(args.model_file),
        path_in_repo=args.remote_file,
        repo_id=repo_id,
        commit_message=f"Upload {args.remote_file}",
    )
    print(
        f"[HF] UPLOAD COMPLETE: https://huggingface.co/{repo_id}/resolve/main/{args.remote_file}",
        flush=True,
    )


if __name__ == "__main__":
    main()

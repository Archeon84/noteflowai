"""Gemma 4 E2B RAG fine-tuning pipeline (BF16 or 4-bit QLoRA, text-decoder-only LoRA).

Protects Gemma 4 E2B's multimodal vision/audio towers and per-layer embeddings by
strictly targeting ONLY language-model attention/MLP projection linears.

Supports `--dry-run` for CI / CPU validation without GPU weights.
"""

from __future__ import annotations

import argparse
import inspect
import json
from pathlib import Path
from typing import Any, Iterable

DEFAULT_BASE_MODEL = "google/gemma-4-E2B-it"

ALLOWED_LINEAR_SUFFIXES = (
    "q_proj", "k_proj", "v_proj", "o_proj",
    "gate_proj", "up_proj", "down_proj",
)

EXCLUDED_PATH_SUBSTRINGS = (
    "vision_tower",
    "audio_tower",
    "embed_vision",
    "embed_audio",
    "multi_modal_projector",
    "embed_tokens_per_layer",
    "per_layer_model_projection",
    "lm_head",
    "visual",
    "norm",
)


def find_gemma4_text_lora_targets(named_module_paths: Iterable[str]) -> list[str]:
    """Return sorted unique text-decoder projection module names safe for LoRA."""
    targets: set[str] = set()
    for path in named_module_paths:
        lower = path.lower()
        if any(bad in lower for bad in EXCLUDED_PATH_SUBSTRINGS):
            continue
        leaf = path.split(".")[-1]
        if leaf in ALLOWED_LINEAR_SUFFIXES:
            targets.add(path)
    return sorted(targets)


def format_gemma4_prompt(tokenizer: Any, system: str, user: str) -> str:
    """Format a prompt dynamically for Gemma 4 chat templates with safe thinking kwarg probing."""
    messages = []
    if system:
        messages.append({"role": "system", "content": system})
    messages.append({"role": "user", "content": user})

    kwargs: dict[str, Any] = {
        "tokenize": False,
        "add_generation_prompt": True,
    }
    try:
        sig = inspect.signature(tokenizer.apply_chat_template)
        if "enable_thinking" in sig.parameters:
            kwargs["enable_thinking"] = False
    except (TypeError, ValueError):
        pass

    return tokenizer.apply_chat_template(messages, **kwargs)


def resolve_eos_token(tokenizer: Any) -> str:
    """Return tokenizer EOS token dynamically (never hardcodes Qwen <|im_end|>)."""
    eos = getattr(tokenizer, "eos_token", None)
    if isinstance(eos, str) and eos:
        return eos
    return "<eos>"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="NoteFlowAI Gemma 4 E2B RAG fine-tuning pipeline")
    parser.add_argument("--base-model", default=DEFAULT_BASE_MODEL)
    parser.add_argument("--sft-data", type=Path, required=True)
    parser.add_argument("--dpo-data", type=Path)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--bf16", action="store_true", help="Use BF16 + gradient checkpointing (24GB+ GPUs)")
    parser.add_argument("--qlora-4bit", action="store_true", help="Use 4-bit NF4 QLoRA (11-16GB GPUs)")
    parser.add_argument("--lora-r", type=int, default=16)
    parser.add_argument("--lora-alpha", type=int, default=32)
    parser.add_argument("--epochs", type=int, default=2)
    parser.add_argument("--lr", type=float, default=1.5e-4)
    parser.add_argument("--dry-run", action="store_true", help="Validate config & datasets without loading weights")
    args = parser.parse_args(argv)

    if not args.sft_data.exists():
        raise FileNotFoundError(f"SFT dataset not found: {args.sft_data}")

    sft_rows = sum(1 for line in args.sft_data.open("r", encoding="utf-8") if line.strip())
    dpo_rows = (
        sum(1 for line in args.dpo_data.open("r", encoding="utf-8") if line.strip())
        if args.dpo_data and args.dpo_data.exists()
        else 0
    )

    plan = {
        "base_model": args.base_model,
        "precision": "qlora_4bit" if args.qlora_4bit else ("bf16" if args.bf16 else "fp16"),
        "sft_rows": sft_rows,
        "dpo_rows": dpo_rows,
        "lora_r": args.lora_r,
        "lora_alpha": args.lora_alpha,
        "epochs": args.epochs,
        "lr": args.lr,
        "allowed_projection_suffixes": list(ALLOWED_LINEAR_SUFFIXES),
        "excluded_substrings": list(EXCLUDED_PATH_SUBSTRINGS),
    }

    if args.dry_run:
        print(json.dumps(plan, indent=2))
        return 0

    import torch
    from peft import LoraConfig, get_peft_model
    from transformers import AutoModelForCausalLM, AutoTokenizer, BitsAndBytesConfig

    tokenizer = AutoTokenizer.from_pretrained(args.base_model)
    eos = resolve_eos_token(tokenizer)

    load_kwargs: dict[str, Any] = {"device_map": "auto"}
    if args.qlora_4bit:
        load_kwargs["quantization_config"] = BitsAndBytesConfig(
            load_in_4bit=True,
            bnb_4bit_quant_type="nf4",
            bnb_4bit_use_double_quant=True,
            bnb_4bit_compute_dtype=torch.bfloat16,
        )
    elif args.bf16:
        load_kwargs["torch_dtype"] = torch.bfloat16
    else:
        load_kwargs["torch_dtype"] = torch.float16

    model = AutoModelForCausalLM.from_pretrained(args.base_model, **load_kwargs)
    model.gradient_checkpointing_enable()

    linear_paths = [
        name for name, mod in model.named_modules()
        if isinstance(mod, torch.nn.Linear) or mod.__class__.__name__.endswith("Linear4bit")
    ]
    targets = find_gemma4_text_lora_targets(linear_paths)
    if not targets:
        raise RuntimeError("No safe Gemma 4 text-decoder LoRA targets found.")

    lora_cfg = LoraConfig(
        r=args.lora_r,
        lora_alpha=args.lora_alpha,
        target_modules=targets,
        lora_dropout=0.05,
        bias="none",
        task_type="CAUSAL_LM",
    )
    model = get_peft_model(model, lora_cfg)
    model.print_trainable_parameters()

    args.output_dir.mkdir(parents=True, exist_ok=True)
    meta = {**plan, "eos_token": eos, "lora_target_count": len(targets)}
    (args.output_dir / "gemma4_train_plan.json").write_text(
        json.dumps(meta, indent=2), encoding="utf-8"
    )
    print(f"Prepared Gemma 4 E2B LoRA model ({len(targets)} target modules). Save dir: {args.output_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

"""Validate a merged Gemma 4 E2B checkpoint and prepare LiteRT-LM INT4 export."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
from typing import Any


def validate_checkpoint_dir(ckpt_dir: Path) -> dict[str, Any]:
    """Check required HuggingFace config, tokenizer, and safetensors artifacts."""
    errors: list[str] = []
    config_path = ckpt_dir / "config.json"
    if not config_path.exists():
        errors.append("Missing config.json")
        arch = ""
    else:
        cfg = json.loads(config_path.read_text(encoding="utf-8"))
        archs = cfg.get("architectures") or []
        arch = archs[0] if archs else ""
        if "gemma" not in arch.lower() and "gemma" not in str(cfg.get("model_type", "")).lower():
            errors.append(f"Unexpected non-Gemma architecture: {arch or cfg.get('model_type')}")

    safetensors = sorted(p.name for p in ckpt_dir.glob("*.safetensors"))
    if not safetensors:
        errors.append("No .safetensors weight files found")

    has_tokenizer = (ckpt_dir / "tokenizer.json").exists() or (ckpt_dir / "tokenizer.model").exists()
    if not has_tokenizer:
        errors.append("Missing tokenizer.json / tokenizer.model")

    return {
        "valid": len(errors) == 0,
        "architecture": arch,
        "safetensors_count": len(safetensors),
        "has_tokenizer": has_tokenizer,
        "errors": errors,
    }


def build_export_command(
    checkpoint_dir: Path,
    output_dir: Path,
    quantize: str = "dynamic_int4_block32",
    preserve_multimodal: bool = True,
) -> list[str]:
    cmd = [
        "litert-torch",
        "export_hf",
        "--hf_model", str(checkpoint_dir),
        "--output_dir", str(output_dir),
        "--quantization_recipe", quantize,
        "--kv_cache_max_len", "4096",
        "--bundle_litert_lm",
    ]
    if not preserve_multimodal:
        cmd.append("--text_only")
    return cmd


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Prepare Gemma 4 E2B LiteRT-LM export manifest")
    parser.add_argument("--checkpoint", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--quantize", default="dynamic_int4_block32")
    parser.add_argument("--text-only", action="store_true")
    parser.add_argument("--manifest-out", type=Path)
    args = parser.parse_args(argv)

    validation = validate_checkpoint_dir(args.checkpoint)
    cmd = build_export_command(
        checkpoint_dir=args.checkpoint,
        output_dir=args.output_dir,
        quantize=args.quantize,
        preserve_multimodal=not args.text_only,
    )
    eval_cmd = [
        "python", "tools/rag_eval/run_eval.py",
        "--backend", "litert-py",
        "--model", str(args.output_dir / "gemma-4-E2B-it.litertlm"),
        "--cases", "tools/rag_eval/benchmark_200_e2e.jsonl",
    ]

    manifest = {
        "validation": validation,
        "export_command": cmd,
        "eval_gate_command": eval_cmd,
        "preserve_multimodal": not args.text_only,
    }
    print(json.dumps(manifest, indent=2))

    if args.manifest_out:
        args.manifest_out.parent.mkdir(parents=True, exist_ok=True)
        args.manifest_out.write_text(json.dumps(manifest, indent=2), encoding="utf-8")

    return 0 if validation["valid"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

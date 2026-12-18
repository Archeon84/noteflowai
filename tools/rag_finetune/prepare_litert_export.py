"""Convert a merged Qwen3_5ForConditionalGeneration checkpoint into a clean
text-only Qwen3_5ForCausalLM checkpoint for `litert-torch export_hf`.

Strips vision weights and unwraps `model.language_model.*` -> `model.*` so
`transformers>=5.27`'s `Qwen3_5ForCausalLM` loads 100% of weights with zero
MISSING or UNEXPECTED keys before MLIR/LiteRT conversion.
"""

from __future__ import annotations

import argparse
import json
import shutil
from pathlib import Path

from safetensors.torch import load_file, save_file
from transformers import AutoModelForCausalLM


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--src", type=Path, required=True)
    parser.add_argument("--dst", type=Path, required=True)
    args = parser.parse_args()

    args.dst.mkdir(parents=True, exist_ok=True)
    tensors = load_file(str(args.src / "model.safetensors"))
    print(f"[Prep] Loaded {len(tensors)} tensors from {args.src / 'model.safetensors'}")

    clean = {}
    dropped = 0
    for k, v in tensors.items():
        if ".visual." in k or k.startswith("visual."):
            dropped += 1
            continue
        while k.startswith("model.language_model."):
            k = "model." + k[len("model.language_model.") :]
        clean[k] = v

    # Ensure lm_head.weight is present if tied to embed_tokens
    if "lm_head.weight" not in clean and "model.embed_tokens.weight" in clean:
        clean["lm_head.weight"] = clean["model.embed_tokens.weight"].clone()

    print(f"[Prep] Kept {len(clean)} text tensors, dropped {dropped} vision tensors")
    print(f"[Prep] Sample clean keys: {list(clean.keys())[:5]}")
    save_file(clean, str(args.dst / "model.safetensors"))

    cfg = json.loads((args.src / "config.json").read_text(encoding="utf-8"))
    text_cfg = dict(cfg.get("text_config", cfg))
    text_cfg["architectures"] = ["Qwen3_5ForCausalLM"]
    text_cfg["model_type"] = "qwen3_5_text"
    text_cfg["tie_word_embeddings"] = cfg.get("tie_word_embeddings", True)
    (args.dst / "config.json").write_text(json.dumps(text_cfg, indent=2), encoding="utf-8")

    for fname in (
        "tokenizer.json",
        "tokenizer_config.json",
        "chat_template.jinja",
        "special_tokens_map.json",
        "generation_config.json",
    ):
        f = args.src / fname
        if f.exists():
            shutil.copy2(f, args.dst / fname)

    # Verify zero MISSING / UNEXPECTED keys with AutoModelForCausalLM
    model = AutoModelForCausalLM.from_pretrained(str(args.dst), dtype="auto")
    print(
        f"[Verify] Loaded cleanly as {type(model).__name__} "
        f"({sum(p.numel() for p in model.parameters()):,} params)"
    )


if __name__ == "__main__":
    main()

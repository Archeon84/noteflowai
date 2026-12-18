"""Two-stage SFT + DPO LoRA fine-tuning for Qwen/Qwen3.5-0.8B on NoteFlowAI RAG tasks.

Pure PyTorch + transformers + PEFT implementation optimized for Pascal / GTX 1080 Ti:
  - Uses native FP32 + eager attention (Pascal sm_61 lacks FP16 Tensor Cores and hits
    illegal-address errors with cu126 Flash/Mem-Efficient SDPA).
  - Length-bucketed mini-batching (bsz=4 for SFT, bsz=2 for DPO) for high GPU throughput.
  - Stage 1 (SFT): Exact assistant-only token loss masking, cosine LR schedule.
  - Stage 2 (DPO): Merges SFT LoRA into base weights (exact SFT reference policy),
    precomputes reference log-probs once, and trains a fresh DPO LoRA (beta=0.1).
  - Stage 3 (Merge): Saves merged FP16 Hugging Face checkpoint ready for eval_hf.py
    and litert-torch export_hf.
"""

from __future__ import annotations

import argparse
import gc
import json
import math
import os
import random
import re
import time
from pathlib import Path
from typing import Any

import torch
import torch.nn.functional as F
from peft import LoraConfig, PeftModel, get_peft_model
from transformers import AutoModelForImageTextToText, AutoTokenizer


def load_jsonl(path: Path) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    with path.open("r", encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if line:
                rows.append(json.loads(line))
    return rows


def format_prompt_no_think(tokenizer: Any, system: str, user: str) -> str:
    return tokenizer.apply_chat_template(
        [
            {"role": "system", "content": system},
            {"role": "user", "content": user},
        ],
        tokenize=False,
        add_generation_prompt=True,
        enable_thinking=False,
    )


def find_language_model_linear_targets(model: torch.nn.Module) -> str:
    """Return a regex matching Linear layers strictly inside the text language_model."""
    suffixes: set[str] = set()
    for name, module in model.named_modules():
        if not isinstance(module, torch.nn.Linear):
            continue
        if "visual" in name or "vision" in name or "lm_head" in name:
            continue
        if "language_model" in name:
            suffixes.add(name.split(".")[-1])
    if not suffixes:
        return r".*\.(q_proj|k_proj|v_proj|o_proj|gate_proj|up_proj|down_proj|in_proj_qkv|in_proj_z|out_proj)$"
    escaped = "|".join(sorted(re.escape(s) for s in suffixes))
    print(f"[LoRA] Targeting language_model linear suffixes: {sorted(suffixes)}", flush=True)
    return rf".*language_model.*\.({escaped})$"


def tokenize_pair(
    tokenizer: Any, prompt: str, completion: str, max_length: int
) -> tuple[list[int], int]:
    """Encode prompt + completion with exact boundary index for assistant-only loss."""
    p_ids = tokenizer.encode(prompt, add_special_tokens=False)
    c_ids = tokenizer.encode(completion, add_special_tokens=False)
    if len(p_ids) + len(c_ids) > max_length:
        keep_p = max(64, max_length - len(c_ids))
        p_ids = p_ids[:keep_p]
        c_ids = c_ids[: max_length - len(p_ids)]
    return p_ids + c_ids, len(p_ids)


def cosine_lr(step: int, total_steps: int, base_lr: float, warmup_steps: int) -> float:
    if step < warmup_steps:
        return base_lr * float(step + 1) / float(max(1, warmup_steps))
    progress = float(step - warmup_steps) / float(max(1, total_steps - warmup_steps))
    return base_lr * 0.5 * (1.0 + math.cos(math.pi * min(1.0, progress)))


def sequence_completion_logprob_batch(
    model: torch.nn.Module,
    batch: list[tuple[list[int], int]],
    pad_id: int,
) -> torch.Tensor:
    """Per-example sum of log-probabilities strictly over completion tokens [prompt_len:]."""
    max_len = max(len(ids) for ids, _ in batch)
    bsz = len(batch)
    input_ids = torch.full((bsz, max_len), pad_id, dtype=torch.long, device="cuda")
    attention_mask = torch.zeros((bsz, max_len), dtype=torch.long, device="cuda")
    for i, (ids, _) in enumerate(batch):
        input_ids[i, : len(ids)] = torch.tensor(ids, dtype=torch.long, device="cuda")
        attention_mask[i, : len(ids)] = 1

    logits = model(input_ids=input_ids, attention_mask=attention_mask).logits
    log_probs = F.log_softmax(logits[:, :-1, :].float(), dim=-1)
    targets = input_ids[:, 1:]
    token_lp = log_probs.gather(dim=-1, index=targets.unsqueeze(-1)).squeeze(-1)

    sums = []
    for i, (ids, plen) in enumerate(batch):
        sums.append(token_lp[i, plen - 1 : len(ids) - 1].sum())
    res = torch.stack(sums)
    torch.cuda.synchronize()
    return res


def run_sft(
    model: torch.nn.Module,
    tokenizer: Any,
    sft_rows: list[dict[str, Any]],
    epochs: float,
    lr: float,
    batch_size: int,
    grad_accum: int,
    max_length: int,
    seed: int,
) -> None:
    eos = tokenizer.eos_token or "<|im_end|>"
    pad_id = tokenizer.pad_token_id if tokenizer.pad_token_id is not None else tokenizer.eos_token_id
    encoded: list[tuple[list[int], int]] = []
    for row in sft_rows:
        msgs = row["messages"]
        prompt = format_prompt_no_think(tokenizer, msgs[0]["content"], msgs[1]["content"])
        completion = msgs[2]["content"].strip() + eos + "\n"
        encoded.append(tokenize_pair(tokenizer, prompt, completion, max_length))

    rng = random.Random(seed)
    trainable = [p for p in model.parameters() if p.requires_grad]
    optimizer = torch.optim.AdamW(trainable, lr=lr, weight_decay=0.01)

    total_samples = int(len(encoded) * epochs)
    micro_batches_total = math.ceil(total_samples / batch_size)
    total_opt_steps = max(1, math.ceil(micro_batches_total / grad_accum))
    warmup_steps = max(4, int(total_opt_steps * 0.08))

    model.train()
    optimizer.zero_grad(set_to_none=True)
    opt_step = 0
    micro_step = 0
    running_loss = 0.0
    loss_count = 0
    t0 = time.perf_counter()

    print(
        f"[SFT] {len(encoded)} examples x {epochs} epochs = {total_samples} samples "
        f"({total_opt_steps} opt steps, bsz={batch_size}, grad_accum={grad_accum})",
        flush=True,
    )

    seen_samples = 0
    full_epochs = int(math.ceil(epochs))
    for _ep in range(full_epochs):
        indices = list(range(len(encoded)))
        rng.shuffle(indices)
        indices = indices[: total_samples - seen_samples]
        mega = batch_size * 16
        batches: list[list[int]] = []
        for start in range(0, len(indices), mega):
            chunk = sorted(indices[start : start + mega], key=lambda i: len(encoded[i][0]))
            for b_start in range(0, len(chunk), batch_size):
                batches.append(chunk[b_start : b_start + batch_size])
        rng.shuffle(batches)

        for b_idx_list in batches:
            batch = [encoded[i] for i in b_idx_list]
            max_len = max(len(ids) for ids, _ in batch)
            bsz = len(batch)
            input_ids = torch.full((bsz, max_len), pad_id, dtype=torch.long, device="cuda")
            attention_mask = torch.zeros((bsz, max_len), dtype=torch.long, device="cuda")
            labels = torch.full((bsz, max_len), -100, dtype=torch.long, device="cuda")
            for i, (ids, plen) in enumerate(batch):
                seq_t = torch.tensor(ids, dtype=torch.long, device="cuda")
                input_ids[i, : len(ids)] = seq_t
                attention_mask[i, : len(ids)] = 1
                labels[i, plen : len(ids)] = seq_t[plen:]

            out = model(input_ids=input_ids, attention_mask=attention_mask, labels=labels)
            loss = out.loss / grad_accum
            loss.backward()
            # Prevent Windows WDDM TDR queue pileup across GatedDeltaNet chunk loops
            torch.cuda.synchronize()

            running_loss += float(out.loss.detach().item())
            loss_count += 1
            micro_step += 1
            seen_samples += bsz

            if micro_step % grad_accum == 0 or seen_samples >= total_samples:
                torch.nn.utils.clip_grad_norm_(trainable, 1.0)
                cur_lr = cosine_lr(opt_step, total_opt_steps, lr, warmup_steps)
                for pg in optimizer.param_groups:
                    pg["lr"] = cur_lr
                optimizer.step()
                optimizer.zero_grad(set_to_none=True)
                torch.cuda.synchronize()
                opt_step += 1

                if opt_step % 5 == 0 or opt_step == 1 or opt_step == total_opt_steps:
                    avg_loss = running_loss / max(1, loss_count)
                    elapsed = time.perf_counter() - t0
                    print(
                        f"[SFT] step {opt_step}/{total_opt_steps} | "
                        f"loss={avg_loss:.4f} | lr={cur_lr:.2e} | elapsed={elapsed:.1f}s",
                        flush=True,
                    )
                    running_loss = 0.0
                    loss_count = 0


def run_dpo(
    model: torch.nn.Module,
    tokenizer: Any,
    dpo_rows: list[dict[str, Any]],
    epochs: float,
    lr: float,
    beta: float,
    batch_size: int,
    grad_accum: int,
    max_length: int,
    seed: int,
) -> None:
    eos = tokenizer.eos_token or "<|im_end|>"
    pad_id = tokenizer.pad_token_id if tokenizer.pad_token_id is not None else tokenizer.eos_token_id
    encoded: list[tuple[list[int], int, list[int], int]] = []
    for row in dpo_rows:
        p_msgs = row["prompt"]
        prompt = format_prompt_no_think(tokenizer, p_msgs[0]["content"], p_msgs[1]["content"])
        chosen = row["chosen"][0]["content"].strip() + eos + "\n"
        rejected = row["rejected"][0]["content"].strip() + eos + "\n"
        c_ids, c_plen = tokenize_pair(tokenizer, prompt, chosen, max_length)
        r_ids, r_plen = tokenize_pair(tokenizer, prompt, rejected, max_length)
        encoded.append((c_ids, c_plen, r_ids, r_plen))

    print(f"[DPO] Precomputing SFT reference log-probs for {len(encoded)} pairs...", flush=True)
    ref_diffs: list[float] = [0.0] * len(encoded)
    model.eval()
    t_ref = time.perf_counter()
    with model.disable_adapter():
        with torch.no_grad():
            for start in range(0, len(encoded), batch_size):
                chunk = encoded[start : start + batch_size]
                c_batch = [(x[0], x[1]) for x in chunk]
                r_batch = [(x[2], x[3]) for x in chunk]
                ref_c = sequence_completion_logprob_batch(model, c_batch, pad_id)
                ref_r = sequence_completion_logprob_batch(model, r_batch, pad_id)
                for offset, d in enumerate((ref_c - ref_r).tolist()):
                    ref_diffs[start + offset] = float(d)
    print(f"[DPO] Reference log-probs ready in {time.perf_counter() - t_ref:.1f}s", flush=True)

    rng = random.Random(seed + 1)
    trainable = [p for p in model.parameters() if p.requires_grad]
    optimizer = torch.optim.AdamW(trainable, lr=lr, weight_decay=0.01)

    total_samples = int(len(encoded) * epochs)
    micro_batches_total = math.ceil(total_samples / batch_size)
    total_opt_steps = max(1, math.ceil(micro_batches_total / grad_accum))
    warmup_steps = max(3, int(total_opt_steps * 0.10))

    model.train()
    optimizer.zero_grad(set_to_none=True)
    opt_step = 0
    micro_step = 0
    running_loss = 0.0
    running_margin = 0.0
    running_acc = 0.0
    count = 0
    t0 = time.perf_counter()

    print(
        f"[DPO] {len(encoded)} pairs x {epochs} epochs = {total_samples} samples "
        f"({total_opt_steps} opt steps, bsz={batch_size}, grad_accum={grad_accum}, beta={beta})",
        flush=True,
    )

    seen_samples = 0
    full_epochs = int(math.ceil(epochs))
    for _ep in range(full_epochs):
        order = list(range(len(encoded)))
        rng.shuffle(order)
        order = order[: total_samples - seen_samples]
        for start in range(0, len(order), batch_size):
            b_idx_list = order[start : start + batch_size]
            c_batch = [(encoded[i][0], encoded[i][1]) for i in b_idx_list]
            r_batch = [(encoded[i][2], encoded[i][3]) for i in b_idx_list]
            ref_t = torch.tensor([ref_diffs[i] for i in b_idx_list], dtype=torch.float32, device="cuda")

            # Two-pass exact DPO gradient: avoids holding both chosen & rejected
            # autograd graphs in VRAM simultaneously (exact same gradient as single-pass).
            with torch.no_grad():
                pi_c_val = sequence_completion_logprob_batch(model, c_batch, pad_id)
                pi_r_val = sequence_completion_logprob_batch(model, r_batch, pad_id)
                margins = beta * ((pi_c_val - pi_r_val) - ref_t)
                loss_raw = -F.logsigmoid(margins).mean()
                # d(-logsigmoid(m))/dm = -sigmoid(-m); scale by beta / (bsz * grad_accum)
                weights = (-beta * torch.sigmoid(-margins)) / (len(b_idx_list) * grad_accum)

            pi_c = sequence_completion_logprob_batch(model, c_batch, pad_id)
            (pi_c * weights).sum().backward()
            del pi_c
            torch.cuda.synchronize()

            pi_r = sequence_completion_logprob_batch(model, r_batch, pad_id)
            (pi_r * (-weights)).sum().backward()
            del pi_r
            torch.cuda.synchronize()

            bsz = len(b_idx_list)
            running_loss += float(loss_raw.item()) * bsz
            running_margin += float(margins.sum().item())
            running_acc += float((margins > 0).float().sum().item())
            count += bsz
            micro_step += 1
            seen_samples += bsz

            if micro_step % grad_accum == 0 or seen_samples >= total_samples:
                torch.nn.utils.clip_grad_norm_(trainable, 1.0)
                cur_lr = cosine_lr(opt_step, total_opt_steps, lr, warmup_steps)
                for pg in optimizer.param_groups:
                    pg["lr"] = cur_lr
                optimizer.step()
                optimizer.zero_grad(set_to_none=True)
                torch.cuda.synchronize()
                opt_step += 1

                if opt_step % 5 == 0 or opt_step == 1 or opt_step == total_opt_steps:
                    elapsed = time.perf_counter() - t0
                    print(
                        f"[DPO] step {opt_step}/{total_opt_steps} | "
                        f"loss={running_loss / count:.4f} | "
                        f"margin={running_margin / count:.3f} | "
                        f"acc={100.0 * running_acc / count:.1f}% | "
                        f"elapsed={elapsed:.1f}s",
                        flush=True,
                    )
                    running_loss = 0.0
                    running_margin = 0.0
                    running_acc = 0.0
                    count = 0


def main() -> None:
    parser = argparse.ArgumentParser(description="SFT + DPO fine-tuning for Qwen3.5-0.8B")
    parser.add_argument("--base-model", default="Qwen/Qwen3.5-0.8B")
    parser.add_argument("--data-dir", type=Path, default=Path(__file__).parent / "data")
    parser.add_argument("--out-dir", type=Path, default=Path(__file__).parent / "outputs")
    parser.add_argument("--sft-epochs", type=float, default=1.0)
    parser.add_argument("--dpo-epochs", type=float, default=1.0)
    parser.add_argument("--sft-limit", type=int, default=1100)
    parser.add_argument("--dpo-limit", type=int, default=360)
    parser.add_argument("--sft-batch-size", type=int, default=4)
    parser.add_argument("--dpo-batch-size", type=int, default=2)
    parser.add_argument("--sft-lr", type=float, default=2e-4)
    parser.add_argument("--dpo-lr", type=float, default=2e-5)
    parser.add_argument("--dpo-beta", type=float, default=0.1)
    parser.add_argument("--lora-r", type=int, default=32)
    parser.add_argument("--max-length", type=int, default=1024)
    parser.add_argument("--resume-sft-adapter", type=Path, help="Skip Stage 1 SFT and resume from saved SFT LoRA adapter")
    parser.add_argument("--skip-dpo", action="store_true")
    args = parser.parse_args()

    args.out_dir.mkdir(parents=True, exist_ok=True)
    os.environ.setdefault("HF_HOME", str((args.out_dir / "_hf_cache").resolve()))
    os.environ.setdefault("HF_HUB_DISABLE_XET", "1")
    os.environ["TOKENIZERS_PARALLELISM"] = "false"

    torch.manual_seed(42)
    torch.backends.cuda.enable_flash_sdp(False)
    torch.backends.cuda.enable_mem_efficient_sdp(False)
    torch.backends.cuda.enable_math_sdp(True)

    print(f"[Setup] Loading tokenizer and base model {args.base_model} (FP32 eager)...", flush=True)
    tokenizer = AutoTokenizer.from_pretrained(args.base_model)
    if tokenizer.pad_token is None:
        tokenizer.pad_token = tokenizer.eos_token

    base_model = AutoModelForImageTextToText.from_pretrained(
        args.base_model,
        dtype=torch.float32,
        attn_implementation="eager",
        device_map={"": 0},
    )
    base_model.config.use_cache = False

    target_regex = find_language_model_linear_targets(base_model)
    if args.resume_sft_adapter:
        print(f"[Stage 1/3] Resuming from saved SFT LoRA adapter -> {args.resume_sft_adapter}", flush=True)
        sft_model = PeftModel.from_pretrained(base_model, str(args.resume_sft_adapter))
    else:
        sft_lora = LoraConfig(
            r=args.lora_r,
            lora_alpha=args.lora_r * 2,
            lora_dropout=0.05,
            bias="none",
            task_type="CAUSAL_LM",
            target_modules=target_regex,
        )
        sft_model = get_peft_model(base_model, sft_lora)
        sft_model.print_trainable_parameters()

        sft_rows = load_jsonl(args.data_dir / "sft_train.jsonl")[: args.sft_limit]
        run_sft(
            model=sft_model,
            tokenizer=tokenizer,
            sft_rows=sft_rows,
            epochs=args.sft_epochs,
            lr=args.sft_lr,
            batch_size=args.sft_batch_size,
            grad_accum=max(1, 16 // args.sft_batch_size),
            max_length=args.max_length,
            seed=42,
        )

        sft_out = args.out_dir / "sft_adapter"
        sft_model.save_pretrained(str(sft_out))
        tokenizer.save_pretrained(str(sft_out))
        print(f"[Stage 1/3] Saved SFT LoRA adapter -> {sft_out}", flush=True)

    merged_sft = sft_model.merge_and_unload()
    del sft_model
    gc.collect()
    torch.cuda.empty_cache()
    if hasattr(merged_sft, "peft_config"):
        delattr(merged_sft, "peft_config")

    if not args.skip_dpo:
        merged_sft.config.use_cache = False
        dpo_lora = LoraConfig(
            r=16,
            lora_alpha=32,
            lora_dropout=0.05,
            bias="none",
            task_type="CAUSAL_LM",
            target_modules=target_regex,
        )
        dpo_model = get_peft_model(merged_sft, dpo_lora)
        dpo_model.print_trainable_parameters()

        dpo_rows = load_jsonl(args.data_dir / "dpo_train.jsonl")[: args.dpo_limit]
        run_dpo(
            model=dpo_model,
            tokenizer=tokenizer,
            dpo_rows=dpo_rows,
            epochs=args.dpo_epochs,
            lr=args.dpo_lr,
            beta=args.dpo_beta,
            batch_size=args.dpo_batch_size,
            grad_accum=max(1, 8 // args.dpo_batch_size),
            max_length=args.max_length,
            seed=42,
        )

        dpo_out = args.out_dir / "dpo_adapter"
        dpo_model.save_pretrained(str(dpo_out))
        tokenizer.save_pretrained(str(dpo_out))
        print(f"[Stage 2/3] Saved DPO LoRA adapter -> {dpo_out}", flush=True)

        merged_final = dpo_model.merge_and_unload()
        del dpo_model
        gc.collect()
        torch.cuda.empty_cache()
    else:
        merged_final = merged_sft

    merged_dir = args.out_dir / "noteflow-qwen35-08b-merged"
    merged_dir.mkdir(parents=True, exist_ok=True)
    print(f"[Stage 3/3] Saving merged FP16 checkpoint -> {merged_dir}", flush=True)
    merged_final.to(torch.float16).save_pretrained(str(merged_dir), safe_serialization=True)
    tokenizer.save_pretrained(str(merged_dir))
    print("[Done] SFT + DPO training & merge complete!", flush=True)


if __name__ == "__main__":
    main()

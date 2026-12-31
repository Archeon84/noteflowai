from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import prepare_gemma4_litert_export as export_mod  # noqa: E402
import train_gemma4_e2b as train_mod  # noqa: E402


class TestGemma4Pipeline(unittest.TestCase):
    def test_lora_targets_exclude_multimodal_and_ple(self) -> None:
        modules = [
            "model.language_model.layers.0.self_attn.q_proj",
            "model.language_model.layers.0.self_attn.k_proj",
            "model.language_model.layers.0.mlp.gate_proj",
            "model.language_model.layers.0.input_layernorm",
            "model.vision_tower.layers.0.self_attn.q_proj",
            "model.audio_tower.layers.0.self_attn.v_proj",
            "model.multi_modal_projector.linear.q_proj",
            "model.embed_tokens_per_layer.weight",
            "model.per_layer_model_projection.o_proj",
            "lm_head",
        ]
        targets = train_mod.find_gemma4_text_lora_targets(modules)
        self.assertEqual(
            targets,
            [
                "model.language_model.layers.0.mlp.gate_proj",
                "model.language_model.layers.0.self_attn.k_proj",
                "model.language_model.layers.0.self_attn.q_proj",
            ],
        )

    def test_format_gemma4_prompt_handles_optional_enable_thinking(self) -> None:
        class TokWithThinking:
            eos_token = "<eos>"

            def apply_chat_template(self, messages, tokenize=False, add_generation_prompt=True, enable_thinking=None):
                return f"think={enable_thinking}|{len(messages)}"

        class TokWithoutThinking:
            eos_token = "<turn|>"

            def apply_chat_template(self, messages, tokenize=False, add_generation_prompt=True):
                return f"plain|{len(messages)}"

        self.assertEqual(train_mod.format_gemma4_prompt(TokWithThinking(), "sys", "hi"), "think=False|2")
        self.assertEqual(train_mod.format_gemma4_prompt(TokWithoutThinking(), "sys", "hi"), "plain|2")
        self.assertEqual(train_mod.resolve_eos_token(TokWithoutThinking()), "<turn|>")

    def test_validate_checkpoint_and_export_command(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ckpt = Path(tmp) / "ckpt"
            ckpt.mkdir()
            (ckpt / "config.json").write_text(json.dumps({"architectures": ["Gemma4ForConditionalGeneration"]}), encoding="utf-8")
            (ckpt / "model.safetensors").write_bytes(b"weights")
            (ckpt / "tokenizer.json").write_text("{}", encoding="utf-8")

            report = export_mod.validate_checkpoint_dir(ckpt)
            self.assertTrue(report["valid"])
            cmd = export_mod.build_export_command(ckpt, Path(tmp) / "out", preserve_multimodal=True)
            self.assertIn("litert-torch", cmd)
            self.assertNotIn("--text_only", cmd)


if __name__ == "__main__":
    unittest.main()

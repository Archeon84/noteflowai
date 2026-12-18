# NoteFlowAI On-Device RAG & Protocol Eval Harness

Zero-dependency Python 3 benchmark suite for comparing stock and fine-tuned on-device models (e.g., `Qwen 2.5 0.5B`, `Gemma 3 1B IT`, `Qwen 2.5 1.5B`, `Gemma 4 E2B`, and custom `.litertlm` fine-tunes) against NoteFlowAI's exact runtime contracts.

## What It Tests (`cases.jsonl`)
29 starter cases spanning all 7 NoteFlowAI categories:
1. `verbatim_numeric` — exact EN/BM dates, Malaysian NRICs (`XXXXXX-XX-XXXX`), phone numbers, leading zeros, no bold asterisks around digits
2. `multi_note_citations` — `[1]`..`[N]` attribution and index-bounds enforcement
3. `refusal_and_partial` — honest refusal on missing facts + partial answers
4. `temporal_and_conflict` — newer `Modified:` note overrides older note; relative date resolution; metadata vs. content date separation
5. `mode_isolation` — `GENERAL_ASSISTANT` (no over-refusal, no `[N]`) and `WEB_RAG` (valid `[N]`, no raw URLs)
6. `action_and_protocols` — strict `CREATE_NOTE` block (zero preamble), near-miss non-triggers, `SLIDE N:` outline syntax, OCR attachment Q&A
7. `bilingual_en_bm` — English + Bahasa Melayu notes and code-switched queries

## Quick Usage

### 1. Run grader unit tests
```powershell
python -m unittest discover -s tools/rag_eval -p "test_*.py" -v
```

### 2. Benchmark a `.litertlm` model directly via `litert-lm` CLI
```powershell
python tools/rag_eval/run_eval.py `
  --backend litert-lm `
  --model .\out_litertlm\model.litertlm `
  --save-predictions .\tools\rag_eval\preds_litert.jsonl `
  --report-json .\tools\rag_eval\report_litert.json
```

### 3. Benchmark a PyTorch/Ollama/vLLM model before `.litertlm` export
```powershell
python tools/rag_eval/run_eval.py `
  --backend openai `
  --base-url http://localhost:11434/v1 `
  --model qwen2.5:1.5b `
  --save-predictions .\tools\rag_eval\preds_qwen15b.jsonl `
  --report-json .\tools\rag_eval\report_qwen15b.json
```

### 4. Re-grade saved predictions offline
```powershell
python tools/rag_eval/run_eval.py --predictions .\tools\rag_eval\preds_litert.jsonl
```

## Ship Gates
`run_eval.py` exits `0` only if all NoteFlowAI ship gates pass:
- Verbatim numeric/date/ID exact match `>= 95%`
- Unanswerable refusal recall `>= 90%`
- False refusal rate on answerable/Assistant queries `<= 5%`
- Out-of-range citation index rate `= 0%`
- Required citation attribution `>= 85%`
- Protocol parse rate (`CREATE_NOTE` / `SLIDE N:`) `>= 95%`

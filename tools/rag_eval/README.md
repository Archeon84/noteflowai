# NoteFlowAI RAG & Protocol Evaluation Suite

Standard-library Python evaluation harness mirroring NoteFlowAI's runtime grounding, citation, refusal, and protocol contracts.

## Suites

1. **Quick Smoke Suite (`cases.jsonl`)** — 36 targeted cases across 9 categories for fast regression checks.
2. **220-Case End-to-End Benchmark (`benchmark_200_e2e.jsonl`)** — Entity-disjoint multi-document benchmark across 10 categories:
   - `verbatim_numeric_dates` (25)
   - `multi_doc_synthesis_citations` (25)
   - `temporal_override_conflicts` (25)
   - `refusal_and_partial_abstention` (25)
   - `cjk_multilingual_rag` (25)
   - `bilingual_en_bm_code_switch` (20)
   - `markdown_tables_and_minutes` (20)
   - `long_meeting_transcript_qa` (20)
   - `prompt_injection_defense` (20)
   - `multi_turn_coreference_and_protocols` (15)

## Commands

```bash
# Regenerate the 220-case E2E benchmark
python tools/rag_eval/build_benchmark_200.py

# Run E2E BM25+CJK retrieval benchmark (Recall@3, Recall@5, MRR, NDCG@5)
python tools/rag_eval/e2e_retriever_eval.py --cases tools/rag_eval/benchmark_200_e2e.jsonl

# Run generation eval on a LiteRT-LM model
python tools/rag_eval/run_eval.py --backend litert-py --model path/to/model.litertlm --cases tools/rag_eval/benchmark_200_e2e.jsonl

# Run Python unit tests
python -m unittest discover -s tools/rag_eval -p "test_*.py" -v
```

## Ship Gates (`grader.py`)

- `verbatim_exact_ge_95pct`: `>= 0.95`
- `refusal_recall_ge_90pct`: `>= 0.90` (computed strictly from `expect.should_refuse == true`)
- `false_refusal_le_5pct`: `<= 0.05` (computed strictly from `expect.should_refuse == false`)
- `citations_in_bounds_100pct`: `== 1.0`
- `required_citations_ge_85pct`: `>= 0.85`
- `protocol_parse_ge_95pct`: `>= 0.95`

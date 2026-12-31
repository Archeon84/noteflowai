"""End-to-end retriever + optional LLM evaluation harness for benchmark_200_e2e.jsonl.

Mirrors NoteFlowAI's NoteSearchIndex BM25 + Unicode/CJK unigram+bigram tokenization
using Python standard library only.
"""

from __future__ import annotations

import argparse
import json
import math
import re
import sys
from collections import Counter
from pathlib import Path
from typing import Any

from grader import compute_retrieval_metrics, grade_case, load_jsonl, summarize_results

DEFAULT_BENCHMARK_PATH = Path(__file__).parent / "benchmark_200_e2e.jsonl"

_CJK_RE = re.compile(r"[\u4E00-\u9FFF\u3040-\u30FF\uAC00-\uD7AF]+")
_ALNUM_RE = re.compile(r"[a-z0-9]+(?:-[a-z0-9]+)*")
_STOP_WORDS = {
    "the", "and", "for", "with", "from", "that", "this", "what", "when", "where",
    "who", "how", "are", "was", "were", "your", "according", "into", "about", "our",
}


def tokenize_unicode_cjk(text: str) -> list[str]:
    lower = text.lower()
    tokens: list[str] = []
    for m in _ALNUM_RE.finditer(lower):
        tok = m.group(0)
        if len(tok) >= 2 and tok not in _STOP_WORDS:
            tokens.append(tok)
            if "-" in tok:
                for sub in tok.split("-"):
                    if len(sub) >= 2:
                        tokens.append(sub)
    for m in _CJK_RE.finditer(lower):
        run = m.group(0)
        for ch in run:
            tokens.append(ch)
        for i in range(len(run) - 1):
            tokens.append(run[i : i + 2])
    return tokens


def rank_corpus_bm25(corpus: list[dict[str, str]], query: str, top_k: int = 5) -> list[str]:
    if not corpus or not query.strip():
        return []
    q_tokens = tokenize_unicode_cjk(query)
    if not q_tokens:
        return []

    doc_tfs: list[Counter[str]] = []
    doc_lens: list[int] = []
    df: Counter[str] = Counter()

    for doc in corpus:
        title_toks = tokenize_unicode_cjk(doc.get("title", "")) * 3  # 3x title boost
        body_toks = tokenize_unicode_cjk(doc.get("content", ""))
        all_toks = title_toks + body_toks
        tf = Counter(all_toks)
        doc_tfs.append(tf)
        doc_lens.append(len(all_toks))
        for term in tf:
            df[term] += 1

    n_docs = len(corpus)
    avg_dl = max(sum(doc_lens) / n_docs, 1.0)
    k1 = 1.2
    b = 0.75

    scored: list[tuple[float, str]] = []
    for doc, tf, dl in zip(corpus, doc_tfs, doc_lens):
        score = 0.0
        for term in q_tokens:
            raw_tf = tf.get(term, 0)
            if raw_tf <= 0:
                continue
            doc_freq = df[term]
            idf = math.log((n_docs - doc_freq + 0.5) / (doc_freq + 0.5) + 1.0)
            denom = raw_tf + k1 * (1.0 - b + b * dl / avg_dl)
            score += idf * (raw_tf * (k1 + 1.0)) / denom
        if score > 0.0:
            scored.append((score, doc["id"]))

    scored.sort(key=lambda pair: (-pair[0], pair[1]))
    return [doc_id for _, doc_id in scored[:top_k]]


def evaluate_retrieval(cases: list[dict[str, Any]]) -> dict[str, Any]:
    rows = []
    by_cat: dict[str, list[dict[str, float]]] = {}

    for case in cases:
        gold = case.get("gold_doc_ids") or []
        corpus = case.get("corpus") or []
        if not gold or not corpus:
            continue
        ranked = rank_corpus_bm25(corpus, case["user"], top_k=5)
        metrics = compute_retrieval_metrics(gold, ranked)
        rows.append(metrics)
        by_cat.setdefault(case["category"], []).append(metrics)

    def avg(items: list[dict[str, float]], key: str) -> float:
        return round(sum(x[key] for x in items) / len(items), 4) if items else 0.0

    return {
        "evaluated_cases": len(rows),
        "recall_at_3": avg(rows, "recall_at_3"),
        "recall_at_5": avg(rows, "recall_at_5"),
        "mrr": avg(rows, "mrr"),
        "ndcg_at_5": avg(rows, "ndcg_at_5"),
        "by_category": {
            cat: {
                "count": len(vals),
                "recall_at_3": avg(vals, "recall_at_3"),
                "recall_at_5": avg(vals, "recall_at_5"),
                "mrr": avg(vals, "mrr"),
                "ndcg_at_5": avg(vals, "ndcg_at_5"),
            }
            for cat, vals in sorted(by_cat.items())
        },
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="NoteFlowAI 220-case E2E retriever & RAG eval")
    parser.add_argument("--cases", type=Path, default=DEFAULT_BENCHMARK_PATH)
    parser.add_argument("--min-recall-at-5", type=float, default=0.90)
    parser.add_argument("--report-json", type=Path)
    args = parser.parse_args(argv)

    cases = load_jsonl(args.cases)
    retrieval_summary = evaluate_retrieval(cases)

    print(
        f"Retrieval ({retrieval_summary['evaluated_cases']} retrieval cases): "
        f"R@3={retrieval_summary['recall_at_3']:.4f} "
        f"R@5={retrieval_summary['recall_at_5']:.4f} "
        f"MRR={retrieval_summary['mrr']:.4f} "
        f"NDCG@5={retrieval_summary['ndcg_at_5']:.4f}"
    )
    for cat, stats in retrieval_summary["by_category"].items():
        print(
            f"  - {cat:<34} n={stats['count']:>2} "
            f"R@3={stats['recall_at_3']:.3f} R@5={stats['recall_at_5']:.3f} MRR={stats['mrr']:.3f}"
        )

    if args.report_json:
        args.report_json.parent.mkdir(parents=True, exist_ok=True)
        args.report_json.write_text(json.dumps(retrieval_summary, indent=2), encoding="utf-8")

    ok = retrieval_summary["recall_at_5"] >= args.min_recall_at_5
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())

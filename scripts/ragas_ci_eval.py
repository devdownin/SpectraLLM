#!/usr/bin/env python3
"""CI-executable RAGAS-style evaluation harness for Spectra RAG.

Measures three core RAG quality metrics without external Python dependencies:
  - faithfulness: sentence-level key-term grounding against retrieved contexts
    plus strict `[n]` citation bounds validation.
  - context_relevance: fraction of retrieved contexts aligned with the question
    (penalises noisy / off-topic chunks).
  - context_recall: coverage of expected sources (or reference answer terms).

Supports two modes:
  - ``--mode offline``: evaluates a pre-recorded JSONL dataset (ideal for CI
    regression gates without a live LLM).
  - ``--mode live``: queries a running Spectra backend (``POST /api/query``)
    for each question in the JSONL dataset and evaluates the live responses.

Exits with code 0 when all thresholds and optional baseline regression gates
pass, and code 1 otherwise.
"""

from __future__ import annotations

import argparse
import json
import math
import re
import sys
import unicodedata
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

# Common French and English stopwords excluded from lexical grounding checks.
STOPWORDS = frozenset(
    {
        # French
        "a", "ai", "ainsi", "apres", "au", "aucun", "aussi", "autre", "autres",
        "aux", "avec", "avoir", "car", "ce", "cela", "celle", "celles", "celui",
        "ces", "cet", "cette", "ceux", "comme", "comment", "dans", "de", "des",
        "donc", "dont", "du", "elle", "elles", "en", "encore", "entre", "est",
        "et", "etaient", "etais", "etait", "ete", "etre", "fait", "ici", "il",
        "ils", "je", "la", "le", "les", "leur", "leurs", "lui", "mais", "me",
        "meme", "mes", "moi", "mon", "ne", "nos", "notre", "nous", "on", "ont",
        "ou", "par", "pas", "peut", "plus", "pour", "qu", "que", "quel",
        "quelle", "quelles", "quels", "qui", "quoi", "sa", "sans", "se", "ses",
        "si", "son", "sont", "sous", "sur", "ta", "te", "tes", "toi", "ton",
        "tous", "tout", "toute", "toutes", "tres", "tu", "un", "une", "vos",
        "votre", "vous", "y",
        # English
        "about", "after", "all", "also", "an", "and", "any", "are", "as", "at",
        "be", "been", "being", "between", "both", "but", "by", "can", "could",
        "did", "do", "does", "for", "from", "had", "has", "have", "he", "her",
        "here", "him", "his", "how", "if", "in", "into", "is", "it", "its",
        "may", "more", "most", "no", "not", "of", "on", "only", "or", "other",
        "our", "out", "over", "should", "so", "some", "such", "than", "that",
        "the", "their", "them", "then", "there", "these", "they", "this", "to",
        "too", "under", "up", "was", "we", "were", "what", "when", "where",
        "which", "while", "who", "will", "with", "would", "you", "your",
    }
)

_TOKEN_RE = re.compile(r"[a-z0-9]{2,}")
_CITATION_RE = re.compile(r"\[(\d+)\]")
_SENTENCE_SPLIT_RE = re.compile(r"(?<=[.!?])\s+|\n+")
_NEGATION_RE = re.compile(
    r"(?:^|\b)(?:n['’]|ne|pas|non|jamais|aucun|aucune|rien|sans|interdit|interdite|"
    r"no|not|never|none|without|forbidden|cannot|can't|don't|doesn't|isn't|aren't)\b"
)


def has_negation(text: str) -> bool:
    """Detect explicit French or English negation/prohibition polarity."""
    return bool(_NEGATION_RE.search(normalize_text(text)))


def normalize_text(text: str) -> str:
    """Lowercase and strip diacritics for accent-insensitive matching."""
    decomposed = unicodedata.normalize("NFD", text or "")
    stripped = "".join(ch for ch in decomposed if unicodedata.category(ch) != "Mn")
    return stripped.lower()


def key_terms(text: str) -> set[str]:
    """Extract informative lexical tokens (excluding stopwords)."""
    norm = normalize_text(text)
    return {
        tok
        for tok in _TOKEN_RE.findall(norm)
        if tok not in STOPWORDS and (len(tok) >= 3 or tok.isdigit())
    }


def _term_matches(term: str, context_terms: set[str]) -> bool:
    """Exact or 4-char prefix stem match (handles French plural/conjugation)."""
    if term in context_terms:
        return True
    if len(term) >= 5:
        stem = term[: max(4, len(term) - 2)]
        return any(ct.startswith(stem) or term.startswith(ct[: max(4, len(ct) - 2)]) for ct in context_terms if len(ct) >= 4)
    return False


def score_context_recall(
    expected_sources: list[str] | None,
    retrieved_sources: list[str] | None,
    contexts: list[str] | None = None,
    reference_answer: str | None = None,
) -> float:
    """Compute context recall in [0.0, 1.0].

    When ``expected_sources`` is provided, measures the fraction of expected
    source names matched in ``retrieved_sources`` (case-insensitive substring).
    Otherwise falls back to lexical coverage of ``reference_answer`` by
    ``contexts``.
    """
    expected = [normalize_text(s).strip() for s in (expected_sources or []) if s and s.strip()]
    if expected:
        retrieved = [normalize_text(s).strip() for s in (retrieved_sources or []) if s and s.strip()]
        if not retrieved:
            return 0.0
        hits = sum(
            1
            for exp in expected
            if any(exp == ret or exp in ret or ret in exp for ret in retrieved)
        )
        return hits / len(expected)

    ref_terms = key_terms(reference_answer or "")
    if not ref_terms:
        return 1.0 if (contexts or []) else 0.0
    ctx_terms = key_terms(" ".join(contexts or []))
    if not ctx_terms:
        return 0.0
    covered = sum(1 for t in ref_terms if _term_matches(t, ctx_terms))
    return covered / len(ref_terms)


def score_context_relevance(question: str, contexts: list[str] | None) -> float:
    """Compute context relevance in [0.0, 1.0].

    Each retrieved chunk is scored on its lexical overlap with the question's
    key terms. Irrelevant/noisy chunks pull the average down.
    """
    ctxs = [c for c in (contexts or []) if c and c.strip()]
    if not ctxs:
        return 0.0
    q_terms = key_terms(question)
    if not q_terms:
        return 1.0

    chunk_scores: list[float] = []
    for ctx in ctxs:
        c_terms = key_terms(ctx)
        if not c_terms:
            chunk_scores.append(0.0)
            continue
        matched = sum(1 for t in q_terms if _term_matches(t, c_terms))
        # A chunk matching >= 40% of question key terms is considered fully relevant.
        ratio = matched / len(q_terms)
        chunk_scores.append(min(1.0, ratio / 0.4))
    return sum(chunk_scores) / len(chunk_scores)


def score_faithfulness(answer: str, contexts: list[str] | None) -> float:
    """Compute answer faithfulness in [0.0, 1.0].

    Splits the answer into sentences and evaluates each sentence:
      - If it contains `[n]` citations where any `n` is out of range
        (`n < 1` or `n > len(contexts)`), the sentence scores 0.0.
      - Otherwise computes the fraction of the sentence's key terms grounded
        in the cited contexts (or all contexts when no `[n]` citation appears).
    """
    text = (answer or "").strip()
    ctxs = [c for c in (contexts or []) if c and c.strip()]
    if not text:
        return 0.0
    if not ctxs:
        return 0.0

    all_ctx_terms = key_terms(" ".join(ctxs))
    per_ctx_terms = [key_terms(c) for c in ctxs]

    sentences = [s.strip() for s in _SENTENCE_SPLIT_RE.split(text) if s.strip()]
    if not sentences:
        return 0.0

    scores: list[float] = []
    for sent in sentences:
        citations = [int(m.group(1)) for m in _CITATION_RE.finditer(sent)]
        if any(c < 1 or c > len(ctxs) for c in citations):
            scores.append(0.0)
            continue

        clean_sent = _CITATION_RE.sub("", sent)
        s_terms = key_terms(clean_sent)
        if not s_terms:
            scores.append(1.0)
            continue

        if citations:
            target_terms: set[str] = set()
            target_text_parts: list[str] = []
            for idx in citations:
                target_terms |= per_ctx_terms[idx - 1]
                target_text_parts.append(ctxs[idx - 1])
            target_text = " ".join(target_text_parts)
        else:
            target_terms = all_ctx_terms
            target_text = " ".join(ctxs)

        grounded = sum(1 for t in s_terms if _term_matches(t, target_terms))
        sent_score = grounded / len(s_terms)
        # Penalise direct polarity/negation contradictions (e.g. "ne doit pas" vs "doit").
        if has_negation(clean_sent) != has_negation(target_text):
            sent_score *= 0.2
        scores.append(sent_score)

    return sum(scores) / len(scores)


def judge_faithfulness_llm(
    question: str,
    answer: str,
    contexts: list[str],
    *,
    judge_url: str,
    judge_model: str = "default",
    judge_api_key: str | None = None,
    timeout: float = 60.0,
) -> float:
    """Optional semantic faithfulness judge via an OpenAI-compatible local LLM endpoint."""
    endpoint = judge_url.rstrip("/") + "/v1/chat/completions"
    numbered = "\n".join(f"[{i + 1}] {c}" for i, c in enumerate(contexts))
    prompt = (
        "Evaluate whether the ANSWER is strictly faithful to the CONTEXTS (no contradictions, "
        "no negations reversing facts, no unsupported claims). Reply ONLY with JSON "
        '{"score": <float between 0.0 and 1.0>, "reason": "<short>"}.\n\n'
        f"QUESTION: {question}\n\nCONTEXTS:\n{numbered}\n\nANSWER: {answer}"
    )
    payload = {
        "model": judge_model,
        "temperature": 0.0,
        "messages": [
            {"role": "system", "content": "You are a strict RAG faithfulness evaluator. Output JSON only."},
            {"role": "user", "content": prompt},
        ],
    }
    headers = {"Content-Type": "application/json", "Accept": "application/json"}
    if judge_api_key:
        headers["Authorization"] = f"Bearer {judge_api_key}"
    req = urllib.request.Request(
        endpoint,
        data=json.dumps(payload).encode("utf-8"),
        headers=headers,
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        body = json.loads(resp.read().decode("utf-8"))
    content = str(body["choices"][0]["message"]["content"]).strip()
    match = re.search(r"\{.*\}", content, re.DOTALL)
    parsed = json.loads(match.group(0) if match else content)
    raw = float(parsed["score"])
    return max(0.0, min(1.0, raw))


def evaluate_records(
    records: list[dict[str, Any]],
    *,
    judge_url: str | None = None,
    judge_model: str = "default",
    judge_api_key: str | None = None,
    timeout: float = 60.0,
) -> dict[str, Any]:
    """Evaluate a list of RAG records and return aggregate + per-item metrics."""
    items: list[dict[str, Any]] = []
    for idx, rec in enumerate(records):
        question = str(rec.get("question", ""))
        answer = str(rec.get("answer", ""))
        contexts = list(rec.get("contexts") or [])
        sources = list(rec.get("sources") or [])
        expected_sources = list(rec.get("expected_sources") or [])
        reference_answer = rec.get("reference_answer")

        lexical_f = score_faithfulness(answer, contexts)
        if judge_url:
            llm_f = judge_faithfulness_llm(
                question,
                answer,
                contexts,
                judge_url=judge_url,
                judge_model=judge_model,
                judge_api_key=judge_api_key,
                timeout=timeout,
            )
            f_score = round(min(lexical_f, llm_f) if lexical_f == 0.0 else llm_f, 4)
        else:
            f_score = round(lexical_f, 4)
        rel_score = round(score_context_relevance(question, contexts), 4)
        rec_score = round(
            score_context_recall(expected_sources, sources, contexts, reference_answer),
            4,
        )
        items.append(
            {
                "id": rec.get("id", f"item-{idx + 1}"),
                "question": question,
                "faithfulness": f_score,
                "context_relevance": rel_score,
                "context_recall": rec_score,
            }
        )

    n = len(items)
    if n == 0:
        summary = {"faithfulness": 0.0, "context_relevance": 0.0, "context_recall": 0.0}
    else:
        summary = {
            "faithfulness": round(sum(i["faithfulness"] for i in items) / n, 4),
            "context_relevance": round(sum(i["context_relevance"] for i in items) / n, 4),
            "context_recall": round(sum(i["context_recall"] for i in items) / n, 4),
        }

    return {
        "count": n,
        "summary": summary,
        "items": items,
    }


def check_gates(
    report: dict[str, Any],
    *,
    min_faithfulness: float = 0.70,
    min_context_relevance: float = 0.60,
    min_context_recall: float = 0.70,
    baseline: dict[str, Any] | None = None,
    max_regression: float = 0.05,
) -> tuple[bool, list[str]]:
    """Validate aggregate metrics against absolute thresholds and baseline."""
    failures: list[str] = []
    summary = report.get("summary") or {}
    if report.get("count", 0) == 0:
        failures.append("No evaluation records were provided.")
        return False, failures

    thresholds = {
        "faithfulness": min_faithfulness,
        "context_relevance": min_context_relevance,
        "context_recall": min_context_recall,
    }
    for metric, minimum in thresholds.items():
        val = float(summary.get(metric, 0.0))
        if not math.isfinite(val) or val < minimum:
            failures.append(f"{metric}={val:.4f} < min {minimum:.4f}")

    if baseline:
        base_summary = baseline.get("summary") if "summary" in baseline else baseline
        for metric in ("faithfulness", "context_relevance", "context_recall"):
            if metric in base_summary:
                base_val = float(base_summary[metric])
                cur_val = float(summary.get(metric, 0.0))
                drop = base_val - cur_val
                if drop > max_regression + 1e-9:
                    failures.append(
                        f"{metric} regressed by {drop:.4f} "
                        f"(baseline {base_val:.4f} -> current {cur_val:.4f}, "
                        f"max allowed {max_regression:.4f})"
                    )

    return len(failures) == 0, failures


def run_live(
    records: list[dict[str, Any]],
    *,
    base_url: str,
    api_key: str | None = None,
    collection: str | None = None,
    timeout: float = 60.0,
) -> list[dict[str, Any]]:
    """Query a live Spectra backend for each record and populate RAG outputs."""
    endpoint = base_url.rstrip("/") + "/api/query"
    enriched: list[dict[str, Any]] = []
    for rec in records:
        payload: dict[str, Any] = {"question": rec["question"]}
        col = rec.get("collection") or collection
        if col:
            payload["collection"] = col
        data = json.dumps(payload).encode("utf-8")
        headers = {"Content-Type": "application/json", "Accept": "application/json"}
        if api_key:
            headers["X-API-Key"] = api_key
        req = urllib.request.Request(endpoint, data=data, headers=headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                body = json.loads(resp.read().decode("utf-8"))
        except urllib.error.URLError as exc:
            raise RuntimeError(f"Failed to query {endpoint}: {exc}") from exc

        raw_sources = body.get("sources") or []
        contexts = [
            str(s.get("content") or s.get("excerpt") or s.get("text") or "")
            for s in raw_sources
            if isinstance(s, dict)
        ]
        source_names = [
            str(s.get("sourceFile") or s.get("source") or s.get("document") or "")
            for s in raw_sources
            if isinstance(s, dict)
        ]
        merged = dict(rec)
        merged["answer"] = str(body.get("answer") or "")
        merged["contexts"] = contexts
        merged["sources"] = source_names
        enriched.append(merged)
    return enriched


def load_jsonl(path: Path) -> list[dict[str, Any]]:
    records: list[dict[str, Any]] = []
    with path.open("r", encoding="utf-8") as fh:
        for line_no, raw in enumerate(fh, start=1):
            stripped = raw.strip()
            if not stripped or stripped.startswith("#"):
                continue
            try:
                records.append(json.loads(stripped))
            except json.JSONDecodeError as exc:
                raise ValueError(f"Invalid JSON at {path}:{line_no}: {exc}") from exc
    return records


def format_markdown_summary(
    report: dict[str, Any], passed: bool, failures: list[str]
) -> str:
    summary = report["summary"]
    status = "PASS" if passed else "FAIL"
    lines = [
        f"## RAGAS CI Evaluation — {status} ({report['count']} items)",
        "",
        "| Metric | Score |",
        "| --- | ---: |",
        f"| faithfulness | {summary['faithfulness']:.4f} |",
        f"| context_relevance | {summary['context_relevance']:.4f} |",
        f"| context_recall | {summary['context_recall']:.4f} |",
    ]
    if failures:
        lines.append("")
        lines.append("### Gate failures")
        for fail in failures:
            lines.append(f"- {fail}")
    return "\n".join(lines)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="CI-executable RAGAS-style evaluation harness for Spectra RAG."
    )
    parser.add_argument(
        "--mode",
        choices=("offline", "live"),
        default="offline",
        help="Evaluation mode: offline (pre-recorded JSONL) or live (POST /api/query).",
    )
    parser.add_argument(
        "--input",
        required=True,
        type=Path,
        help="Path to the JSONL evaluation dataset.",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=None,
        help="Optional path to write the JSON evaluation report.",
    )
    parser.add_argument(
        "--baseline",
        type=Path,
        default=None,
        help="Optional path to a previous JSON report to guard against regressions.",
    )
    parser.add_argument(
        "--max-regression",
        type=float,
        default=0.05,
        help="Maximum allowed drop from baseline per metric (default: 0.05).",
    )
    parser.add_argument("--min-faithfulness", type=float, default=0.70)
    parser.add_argument("--min-context-relevance", type=float, default=0.60)
    parser.add_argument("--min-context-recall", type=float, default=0.70)
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--api-key", default=None)
    parser.add_argument("--collection", default=None)
    parser.add_argument("--timeout", type=float, default=60.0)
    parser.add_argument(
        "--judge-url",
        default=None,
        help="Optional OpenAI-compatible local LLM base URL for semantic faithfulness judging.",
    )
    parser.add_argument("--judge-model", default="default")
    parser.add_argument("--judge-api-key", default=None)
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    records = load_jsonl(args.input)
    if args.mode == "live":
        records = run_live(
            records,
            base_url=args.base_url,
            api_key=args.api_key,
            collection=args.collection,
            timeout=args.timeout,
        )

    report = evaluate_records(
        records,
        judge_url=args.judge_url,
        judge_model=args.judge_model,
        judge_api_key=args.judge_api_key,
        timeout=args.timeout,
    )
    baseline = None
    if args.baseline is not None:
        baseline = json.loads(args.baseline.read_text(encoding="utf-8"))

    passed, failures = check_gates(
        report,
        min_faithfulness=args.min_faithfulness,
        min_context_relevance=args.min_context_relevance,
        min_context_recall=args.min_context_recall,
        baseline=baseline,
        max_regression=args.max_regression,
    )
    report["passed"] = passed
    report["failures"] = failures

    if args.output is not None:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(
            json.dumps(report, indent=2, ensure_ascii=False) + "\n",
            encoding="utf-8",
        )

    print(format_markdown_summary(report, passed, failures))
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())

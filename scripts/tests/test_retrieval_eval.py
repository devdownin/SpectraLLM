"""Tests de scripts/retrieval_eval.py (sans réseau : le retriever est simulé)."""
import json
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import retrieval_eval as ev  # noqa: E402


def test_first_hit_rank_matches_file_name_case_insensitively():
    assert ev.first_hit_rank(["a.pdf", "docs/Contrat.PDF"], ["contrat.pdf"]) == 2
    assert ev.first_hit_rank(["a.pdf"], ["b.pdf"]) is None


def test_summarize_recall_mrr_and_latency():
    summary = ev.summarize([1, 3, None, 6], [10, 20, 30, 40], [1, 5])
    assert summary["recall@1"] == 0.25
    assert summary["recall@5"] == 0.5
    assert summary["mrr"] == round((1 + 1 / 3 + 1 / 6) / 4, 4)
    assert summary["p50_ms"] == 20 and summary["p95_ms"] == 40


def test_split_is_stable_and_partitions_the_set():
    questions = [{"question": f"q{i}", "expected": ["x"]} for i in range(40)]
    tune = ev.select_split(questions, "tune")
    holdout = ev.select_split(questions, "holdout")
    assert len(tune) + len(holdout) == 40 and tune and holdout
    assert ev.split_of("Q1 ") == ev.split_of("q1")


def test_load_questions_validates_and_accepts_single_expected(tmp_path):
    path = tmp_path / "q.jsonl"
    path.write_text('# commentaire\n{"question": "a", "expected": "x.pdf"}\n\n', encoding="utf-8")
    assert ev.load_questions(path) == [{"question": "a", "expected": ["x.pdf"]}]
    path.write_text('{"question": "a"}\n', encoding="utf-8")
    with pytest.raises(ValueError):
        ev.load_questions(path)


def test_evaluate_sends_overrides_per_variant():
    payloads = []

    def retrieve(payload):
        payloads.append(payload)
        return ["bon.pdf"] if payload.get("overrides", {}).get("rerank") is not False else ["autre.pdf", "bon.pdf"]

    ticks = iter(range(100))
    results = ev.evaluate([{"question": "q", "expected": ["bon.pdf"]}],
                          {"base": {}, "sans-rerank": {"rerank": False}}, retrieve,
                          k=5, top_candidates=20, collection=None, ks=[1, 5],
                          clock=lambda: next(ticks) / 1000)
    assert results["base"]["summary"]["recall@1"] == 1.0
    assert results["sans-rerank"]["summary"]["recall@1"] == 0.0
    assert results["sans-rerank"]["summary"]["mrr"] == 0.5
    assert "overrides" not in payloads[0] and payloads[1]["overrides"] == {"rerank": False}
    assert payloads[0]["topCandidates"] == 20 and payloads[0]["maxContextChunks"] == 5


def test_compare_reports_deltas_and_gained_questions(tmp_path):
    def run(label, rank):
        return {"label": label, "results": {"v": {
            "summary": {"questions": 1, "recall@5": 1.0 if rank else 0.0, "mrr": 1 / rank if rank else 0.0},
            "details": [{"question": "q", "rank": rank}]}}}

    a, b = tmp_path / "a.json", tmp_path / "b.json"
    a.write_text(json.dumps(run("rrf-1-1", None)))
    b.write_text(json.dumps(run("rrf-2-1", 2)))
    out = ev.compare(json.loads(a.read_text()), json.loads(b.read_text()))
    assert "rrf-1-1 → rrf-2-1" in out and "gagnées : 1, perdues : 0" in out
    assert "(+0.5)" in out


def test_parse_variant_rejects_malformed_specs():
    assert ev.parse_variant('x={"hybrid": true}') == ("x", {"hybrid": True})
    import argparse
    with pytest.raises(argparse.ArgumentTypeError):
        ev.parse_variant("sans-egal")

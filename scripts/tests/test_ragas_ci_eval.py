"""Unit and CLI regression tests for scripts/ragas_ci_eval.py."""

from __future__ import annotations

import json
import sys
from pathlib import Path

SCRIPTS_DIR = Path(__file__).resolve().parents[1]
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import ragas_ci_eval as harness  # noqa: E402

FIXTURE_PATH = Path(__file__).resolve().parent / "fixtures" / "ragas_golden.jsonl"


def test_golden_fixture_passes_ci_gates(tmp_path: Path) -> None:
    report_path = tmp_path / "report.json"
    exit_code = harness.main(
        [
            "--mode",
            "offline",
            "--input",
            str(FIXTURE_PATH),
            "--output",
            str(report_path),
        ]
    )
    assert exit_code == 0
    report = json.loads(report_path.read_text(encoding="utf-8"))
    assert report["passed"] is True
    assert report["count"] == 3
    assert report["summary"]["faithfulness"] >= 0.70
    assert report["summary"]["context_relevance"] >= 0.60
    assert report["summary"]["context_recall"] == 1.0


def test_out_of_range_citation_fails_faithfulness_gate(tmp_path: Path) -> None:
    bad_dataset = tmp_path / "hallucinated.jsonl"
    record = {
        "id": "bad-citation",
        "question": "Quel est le délai de signalement d'un incident critique ?",
        "answer": "Le délai est de 48 heures selon une directive inventée [9].",
        "contexts": [
            "Tout incident critique doit être signalé au poste central sous 15 minutes."
        ],
        "sources": ["procedure.pdf"],
        "expected_sources": ["procedure.pdf"],
    }
    bad_dataset.write_text(json.dumps(record, ensure_ascii=False) + "\n", encoding="utf-8")

    assert harness.score_faithfulness(record["answer"], record["contexts"]) == 0.0
    exit_code = harness.main(["--mode", "offline", "--input", str(bad_dataset)])
    assert exit_code == 1


def test_missing_expected_sources_and_noisy_contexts_fail(tmp_path: Path) -> None:
    noisy_dataset = tmp_path / "noisy.jsonl"
    record = {
        "id": "noisy-recall",
        "question": "Quelle procédure applique-t-on pour l'évacuation d'un tunnel autoroutier ?",
        "answer": "La procédure d'évacuation est décrite dans le manuel [1].",
        "contexts": [
            "Menu de la cantine du mardi : purée de carottes et tarte aux pommes.",
            "Catalogue des fournitures de bureau : agrafeuses, classeurs et stylos bleus.",
        ],
        "sources": ["menu-cantine.pdf", "fournitures.pdf"],
        "expected_sources": ["procedure-evacuation-tunnel.pdf"],
    }
    noisy_dataset.write_text(json.dumps(record, ensure_ascii=False) + "\n", encoding="utf-8")

    assert harness.score_context_recall(record["expected_sources"], record["sources"]) == 0.0
    assert harness.score_context_relevance(record["question"], record["contexts"]) == 0.0
    exit_code = harness.main(["--mode", "offline", "--input", str(noisy_dataset)])
    assert exit_code == 1


def test_baseline_regression_gate_fails_on_drop(tmp_path: Path) -> None:
    baseline_path = tmp_path / "baseline.json"
    baseline_path.write_text(
        json.dumps(
            {
                "summary": {
                    "faithfulness": 0.99,
                    "context_relevance": 0.99,
                    "context_recall": 1.0,
                }
            }
        ),
        encoding="utf-8",
    )
    degraded_dataset = tmp_path / "degraded.jsonl"
    record = {
        "id": "degraded-1",
        "question": "Quel est le délai de signalement d'un incident critique en exploitation ?",
        "answer": "Le délai de signalement d'un incident critique est de 15 minutes [1]. Une règle supplémentaire non sourcée mentionne un audit trimestriel externe.",
        "contexts": [
            "Tout incident critique en exploitation doit être signalé sous 15 minutes."
        ],
        "sources": ["procedure.pdf"],
        "expected_sources": ["procedure.pdf"],
    }
    degraded_dataset.write_text(json.dumps(record, ensure_ascii=False) + "\n", encoding="utf-8")

    exit_code = harness.main(
        [
            "--mode",
            "offline",
            "--input",
            str(degraded_dataset),
            "--baseline",
            str(baseline_path),
            "--max-regression",
            "0.05",
            "--min-faithfulness",
            "0.50",
        ]
    )
    assert exit_code == 1

#!/usr/bin/env python3
"""Évaluation légère de la recherche (retrieval) de Spectra, sans génération.

Rejoue un jeu de questions annotées contre ``POST /api/query/retrieve`` et mesure, pour
chaque variante de réglage, le rappel@k, le MRR et la latence. Remplace l'ancien banc
(archivé dans ``archives/``) pour les comparaisons courantes de ``docs/EVOLUTIONS.md`` :
fusion applicative contre hybride natif, RRF pondéré, reranker, quantification.

Jeu de questions (JSONL, une question par ligne) ::

    {"question": "Quel délai de préavis ?", "expected": ["contrat-cadre.pdf"]}

``expected`` liste les fichiers sources (``sourceFile``) qui contiennent la réponse ; une
question est trouvée au rang r si l'un d'eux apparaît en position r.

Deux sortes de réglages :

* **par requête** (reranker, hybride, multi-query…) : ``--variant nom='{"rerank": false}'``,
  comparés dans une même exécution ;
* **de déploiement** (``SPECTRA_QDRANT_RRF_WEIGHTS``, ``SPECTRA_QDRANT_QUANTIZATION``,
  ``SPECTRA_RANKING_ENABLED``…) : une exécution par configuration avec ``--output``, puis
  ``--compare a.json b.json``.

``--split tune|holdout`` coupe le jeu en deux moitiés stables (hachage de la question) :
régler sur ``tune``, confirmer sur ``holdout``.

Bibliothèque standard uniquement. Variables : ``SPECTRA_API`` (défaut
``http://localhost:8080``), ``SPECTRA_API_KEY`` (en-tête ``X-API-Key`` si l'API est protégée).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import sys
import time
import urllib.request
from pathlib import Path
from typing import Callable, Iterable

DEFAULT_API = "http://localhost:8080"


# ── Jeu de questions ──────────────────────────────────────────────────────────

def load_questions(path: Path) -> list[dict]:
    questions = []
    for lineno, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        item = json.loads(line)
        expected = item.get("expected")
        if isinstance(expected, str):
            expected = [expected]
        if not item.get("question") or not expected:
            raise ValueError(f"{path}:{lineno} : 'question' et 'expected' sont obligatoires")
        questions.append({"question": item["question"], "expected": list(expected)})
    return questions


def split_of(question: str) -> str:
    """Moitié stable d'une question : ``tune`` ou ``holdout``."""
    digest = hashlib.sha256(question.strip().lower().encode("utf-8")).digest()
    return "tune" if digest[0] % 2 == 0 else "holdout"


def select_split(questions: list[dict], split: str) -> list[dict]:
    if split == "all":
        return questions
    return [q for q in questions if split_of(q["question"]) == split]


# ── Métriques ─────────────────────────────────────────────────────────────────

def _normalize(name: str) -> str:
    return Path(name or "").name.lower()


def first_hit_rank(sources: list[str], expected: Iterable[str]) -> int | None:
    """Rang (1-based) du premier passage issu d'un fichier attendu, ou None."""
    wanted = {_normalize(e) for e in expected}
    for rank, source in enumerate(sources, 1):
        if _normalize(source) in wanted:
            return rank
    return None


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    index = max(0, math.ceil(p / 100 * len(ordered)) - 1)
    return ordered[index]


def summarize(ranks: list[int | None], latencies_ms: list[float], ks: list[int]) -> dict:
    n = len(ranks)
    summary = {"questions": n}
    for k in ks:
        summary[f"recall@{k}"] = round(sum(1 for r in ranks if r is not None and r <= k) / n, 4) if n else 0.0
    summary["mrr"] = round(sum(1 / r for r in ranks if r) / n, 4) if n else 0.0
    summary["p50_ms"] = round(percentile(latencies_ms, 50), 1)
    summary["p95_ms"] = round(percentile(latencies_ms, 95), 1)
    return summary


# ── Appels API ────────────────────────────────────────────────────────────────

def make_retriever(api: str, api_key: str | None, timeout: float) -> Callable[[dict], list[str]]:
    url = api.rstrip("/") + "/api/query/retrieve"

    def retrieve(payload: dict) -> list[str]:
        headers = {"Content-Type": "application/json"}
        if api_key:
            headers["X-API-Key"] = api_key
        request = urllib.request.Request(url, data=json.dumps(payload).encode("utf-8"),
                                         headers=headers, method="POST")
        with urllib.request.urlopen(request, timeout=timeout) as response:
            body = json.load(response)
        return [s.get("sourceFile", "") for s in body.get("sources", [])]

    return retrieve


def evaluate(questions: list[dict], variants: dict[str, dict], retrieve: Callable[[dict], list[str]],
             *, k: int, top_candidates: int | None, collection: str | None, ks: list[int],
             clock: Callable[[], float] = time.perf_counter) -> dict:
    results = {}
    for name, overrides in variants.items():
        ranks, latencies, details = [], [], []
        for q in questions:
            payload = {"question": q["question"], "maxContextChunks": k}
            if top_candidates:
                payload["topCandidates"] = top_candidates
            if collection:
                payload["collection"] = collection
            if overrides:
                payload["overrides"] = overrides
            start = clock()
            sources = retrieve(payload)
            latencies.append((clock() - start) * 1000)
            rank = first_hit_rank(sources, q["expected"])
            ranks.append(rank)
            details.append({"question": q["question"], "rank": rank})
        results[name] = {"overrides": overrides, "summary": summarize(ranks, latencies, ks),
                         "details": details}
    return results


# ── Sortie ────────────────────────────────────────────────────────────────────

def format_table(results: dict, ks: list[int]) -> str:
    columns = [f"recall@{k}" for k in ks] + ["mrr", "p50_ms", "p95_ms"]
    width = max([len("variante")] + [len(n) for n in results])
    lines = ["  ".join(["variante".ljust(width)] + [c.rjust(9) for c in columns])]
    for name, data in results.items():
        summary = data["summary"]
        lines.append("  ".join([name.ljust(width)] + [f"{summary[c]:>9}" for c in columns]))
    return "\n".join(lines)


def compare(a: dict, b: dict) -> str:
    """Écart B − A, variante par variante, sur les questions communes."""
    lines = []
    for name in a["results"]:
        if name not in b["results"]:
            continue
        sa, sb = a["results"][name]["summary"], b["results"][name]["summary"]
        lines.append(f"[{name}] {a.get('label', 'A')} → {b.get('label', 'B')}")
        for metric in sa:
            if metric == "questions" or metric not in sb:
                continue
            delta = sb[metric] - sa[metric]
            lines.append(f"  {metric:<10} {sa[metric]:>9} → {sb[metric]:>9}  ({delta:+.4g})")
        ra = {d["question"]: d["rank"] for d in a["results"][name]["details"]}
        rb = {d["question"]: d["rank"] for d in b["results"][name]["details"]}
        gained = sum(1 for q in ra if q in rb and ra[q] is None and rb[q] is not None)
        lost = sum(1 for q in ra if q in rb and ra[q] is not None and rb[q] is None)
        lines.append(f"  questions gagnées : {gained}, perdues : {lost}")
    return "\n".join(lines)


def parse_variant(spec: str) -> tuple[str, dict]:
    name, sep, raw = spec.partition("=")
    if not sep or not name.strip():
        raise argparse.ArgumentTypeError(f"variante attendue sous la forme nom='{{json}}' : {spec}")
    overrides = json.loads(raw) if raw.strip() else {}
    if not isinstance(overrides, dict):
        raise argparse.ArgumentTypeError(f"surcharges JSON attendues (objet) : {spec}")
    return name.strip(), overrides


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("questions", nargs="?", type=Path, help="jeu de questions JSONL")
    parser.add_argument("--variant", action="append", default=[], type=parse_variant,
                        help="nom='{\"rerank\": false}' (répétable) ; défaut : réglages du déploiement")
    parser.add_argument("--k", type=int, default=10, help="passages demandés (1–20, défaut 10)")
    parser.add_argument("--top-candidates", type=int, help="candidats avant re-ranking (1–100)")
    parser.add_argument("--collection")
    parser.add_argument("--split", choices=["all", "tune", "holdout"], default="all")
    parser.add_argument("--label", help="nom de la configuration de déploiement mesurée")
    parser.add_argument("--output", type=Path, help="écrit les résultats détaillés en JSON")
    parser.add_argument("--compare", nargs=2, type=Path, metavar=("A.json", "B.json"),
                        help="compare deux exécutions enregistrées avec --output")
    parser.add_argument("--timeout", type=float, default=120.0)
    args = parser.parse_args(argv)

    if args.compare:
        a, b = (json.loads(p.read_text(encoding="utf-8")) for p in args.compare)
        print(compare(a, b))
        return 0
    if not args.questions:
        parser.error("jeu de questions requis (ou --compare)")
    if not 1 <= args.k <= 20:
        parser.error("--k doit être entre 1 et 20")

    questions = select_split(load_questions(args.questions), args.split)
    if not questions:
        parser.error("aucune question dans cette moitié du jeu")
    ks = sorted({k for k in (1, 3, 5, args.k) if k <= args.k})
    variants = dict(args.variant) or {"déploiement": {}}
    retrieve = make_retriever(os.environ.get("SPECTRA_API", DEFAULT_API),
                              os.environ.get("SPECTRA_API_KEY"), args.timeout)
    results = evaluate(questions, variants, retrieve, k=args.k, top_candidates=args.top_candidates,
                       collection=args.collection, ks=ks)
    print(f"{len(questions)} questions ({args.split}), k={args.k}"
          + (f", configuration « {args.label} »" if args.label else ""))
    print(format_table(results, ks))
    if args.output:
        args.output.write_text(json.dumps({"label": args.label, "split": args.split, "k": args.k,
                                           "results": results}, ensure_ascii=False, indent=2),
                               encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())

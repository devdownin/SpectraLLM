#!/usr/bin/env python3
"""The « Ecosystem » section three repositories share, checked against one definition.

Argos Explorer, Argos RAG and Argos Supervisor each present the other two on their Docker Hub
page (Argos RAG in its README as well) with the same table, the same ports and the same command
to run the three together. The READMEs of Argos Explorer and Argos Supervisor no longer carry it:
each presents its own product, and the suite is presented once, in the Argos repository. Written by hand three times, those copies drift on the first
edit made in one repository only: a renamed image, a moved port, a licence written two ways.
That is the state this section was introduced to end, so it is generated, not maintained.

THIS FILE IS IDENTICAL IN THE THREE REPOSITORIES (docs/ in Argos Explorer, scripts/ in the
other two). Change it in one, copy it to the other two in the same round of pull requests, and
run it with --write in each: the projects, ports and command below are the single definition.

    python3 check-ecosystem.py            # exit 1 and a diff when a section has drifted
    python3 check-ecosystem.py --write    # regenerate every section in place
    python3 check-ecosystem.py --siblings # exit 1 when this file differs from the other two

`--siblings` compares this file with the copies on the other two repositories' `main`. It runs on
a schedule, never on a pull request: a change to this file lands in three pull requests, and the
first one merged would otherwise fail the other two for the very change they carry. A copy that
stays different once the round is over is what the schedule reports. A repository that cannot be
reached is reported and not counted: "we compared and it differs" and "we could not compare" are
different answers.

A section lives between `<!-- ecosystem:start -->` and `<!-- ecosystem:end -->`. Which files
carry one depends on the repository this copy sits in, recognised by a file only it has.
"""
from __future__ import annotations

import difflib
import hashlib
import sys
import urllib.error
import urllib.request
from pathlib import Path

START, END = "<!-- ecosystem:start -->", "<!-- ecosystem:end -->"

# (key, name, repository, image, licence, what it does in English, in French)
PROJECTS = [
    ("kafka", "Argos Explorer", "https://github.com/devdownin/Kafkaexplorer", "kafkaexplorer",
     "AGPL-3.0-or-later",
     "Explore Kafka, query it in Flink SQL, audit it with AI — and serve it to agents as a read-only MCP server",
     "Explorer Kafka, l'interroger en Flink SQL, l'auditer avec l'IA — et le servir aux agents en serveur MCP en lecture seule"),
    ("spectra", "Argos RAG", "https://github.com/devdownin/SpectraLLM", "spectrallm",
     "AGPL-3.0-or-later",
     "Turn your documents into a private, fine-tuned AI — local RAG, fine-tuning, and an MCP server over the corpus",
     "Transformer vos documents en IA privée et fine-tunée — RAG local, fine-tuning, et un serveur MCP sur le corpus"),
    ("kex", "Argos Supervisor", "https://github.com/devdownin/Kex-anHarness", "kex-agent-ai",
     "GPL-3.0-or-later",
     "A governed AI agent that works through MCP tools — supervision, human approvals, audit trail",
     "Un agent IA gouverné qui agit par des outils MCP — supervision, validations humaines, piste d'audit"),
]

COMMAND = """```bash
git clone https://github.com/devdownin/Kafkaexplorer.git && cd Kafkaexplorer
docker compose -f compose/spectra-hub.yml -f compose/spectra-hub.mcp.yml \\
  -f compose/ecosystem.yml up -d
```"""

TEXT = {
    "en": {
        "heading": "### Quick-Launch Docker Hub Stack",
        "intro": "Three `compagnonsdudev` MCP images wired together (part of the 6-app [ARGOS suite](https://github.com/devdownin/Argos)):",
        "columns": "| Project | What it does | Image | License |",
        "self": " *(this project)*",
        "fit": "Supervisor reads Kafka via Explorer's MCP and searches docs via RAG's; Explorer can use RAG as its private LLM.",
        "together": "**Launch all three from published images** (no build):",
        "ports": "Ports: **8080** Explorer · **8081** Supervisor · **8088**/**8089** RAG UI/API (`SPECTRA_UI_PORT=8088 SPECTRA_API_PORT=8089`) · **9092** Kafka. Full 6-app stack: [Argos Portal](https://github.com/devdownin/Argos).",
    },
    "fr": {
        "heading": "### Pile rapide Docker Hub",
        "intro": "Trois images MCP `compagnonsdudev` reliées entre elles (au sein de la [suite ARGOS](https://github.com/devdownin/Argos) à 6 applications) :",
        "columns": "| Projet | Ce qu'il fait | Image | Licence |",
        "self": " *(ce projet)*",
        "fit": "Supervisor lit Kafka via le MCP d'Explorer et interroge les documents via celui de RAG ; Explorer peut utiliser RAG comme LLM privé.",
        "together": "**Lancer les trois depuis les images publiées** (sans build) :",
        "ports": "Ports : **8080** Explorer · **8081** Supervisor · **8088**/**8089** RAG UI/API (`SPECTRA_UI_PORT=8088 SPECTRA_API_PORT=8089`) · **9092** Kafka. Pile complète : [Argos Portal](https://github.com/devdownin/Argos).",
    },
}

# Per repository: a file only it has, which project it is, and its (path, language) targets.
# Every link the section carries is absolute, because one of the targets is a Docker Hub page,
# which resolves no relative link.
REPOSITORIES = [
    ("docs/check-ecosystem.py", "kafka", [
        ("docs/DOCKERHUB.md", "en"),
    ]),
    ("deploy/docker/hub/spectrallm.md", "spectra", [
        ("README.md", "en"),
        ("README.fr.md", "fr"),
        ("deploy/docker/hub/spectrallm.md", "en"),
    ]),
    ("DOCKERHUB.md", "kex", [
        ("DOCKERHUB.md", "en"),
    ]),
]


# Where each repository keeps its copy of this file, on its default branch.
COPIES = {
    "kafka": "https://raw.githubusercontent.com/devdownin/Kafkaexplorer/main/docs/check-ecosystem.py",
    "spectra": "https://raw.githubusercontent.com/devdownin/SpectraLLM/main/scripts/check-ecosystem.py",
    "kex": "https://raw.githubusercontent.com/devdownin/Kex-anHarness/main/scripts/check-ecosystem.py",
}


def siblings(current: str) -> int:
    own = Path(__file__).read_bytes()
    differing = 0
    for key, url in COPIES.items():
        if key == current:
            continue
        try:
            with urllib.request.urlopen(url, timeout=20) as response:
                theirs = response.read()
        except (urllib.error.URLError, TimeoutError, OSError) as error:
            print(f"::warning::could not read {url} ({type(error).__name__}: {error}) — not compared")
            continue
        if theirs == own:
            print(f"  ✓ identical to {url}")
            continue
        differing += 1
        print(f"  ✗ differs from {url}")
        print(f"    here {hashlib.sha256(own).hexdigest()[:12]}, there {hashlib.sha256(theirs).hexdigest()[:12]}")
        sys.stdout.writelines(difflib.unified_diff(
            theirs.decode("utf-8", "replace").splitlines(True), own.decode("utf-8", "replace").splitlines(True),
            "there", "here", n=1))
    if differing:
        print(f"{differing} sibling copy(ies) differ — finish the round of pull requests, or copy this file across.")
        return 1
    return 0


def render(lang: str, current: str) -> str:
    t = TEXT[lang]
    rows = []
    for key, name, url, image, licence, en, fr in PROJECTS:
        label = f"**{name}**{t['self']}" if key == current else f"[{name}]({url})"
        rows.append(f"| {label} | {en if lang == 'en' else fr} | "
                    f"[`compagnonsdudev/{image}`](https://hub.docker.com/r/compagnonsdudev/{image}) | {licence} |")
    return "\n".join([
        START, t["heading"], "", t["intro"], "", t["columns"], "|---|---|---|---|", *rows, "",
        t["fit"], "", t["together"], "", COMMAND, "", t["ports"], END,
    ])


def repository(root: Path):
    for marker, current, targets in REPOSITORIES:
        if (root / marker).is_file():
            return current, targets
    return None


def main(argv: list[str]) -> int:
    root = Path(__file__).resolve().parent.parent
    found = repository(root)
    if found is None:
        print("check-ecosystem: this repository is none of the three this file knows")
        return 1
    current, targets = found
    if "--siblings" in argv:
        return siblings(current)
    write = "--write" in argv
    problems = 0
    for rel, lang in targets:
        path = root / rel
        text = path.read_text(encoding="utf-8")
        if text.count(START) != 1 or text.count(END) != 1:
            print(f"  ✗ {rel}: expected one {START} … {END} block, found {text.count(START)}")
            problems += 1
            continue
        head, rest = text.split(START, 1)
        body, tail = rest.split(END, 1)
        actual = START + body + END
        expected = render(lang, current)
        if actual == expected:
            continue
        if write:
            path.write_text(head + expected + tail, encoding="utf-8")
            print(f"  ↻ {rel}: regenerated")
            continue
        problems += 1
        print(f"  ✗ {rel}: the ecosystem section differs from its definition")
        sys.stdout.writelines(difflib.unified_diff(
            actual.splitlines(True), expected.splitlines(True), "in the file", "expected", n=1))
        print()
    if problems:
        print(f"{problems} ecosystem section(s) out of step — run with --write, or change this file in the three repositories.")
        return 1
    print(f"{len(targets)} ecosystem section(s) match the shared definition.")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

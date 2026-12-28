#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Copy the ARGOS UI base into an application, then check that the copy was not edited.

    python3 argos/ui/check_ui.py --write APP/argos-ui   # install or upgrade the copy
    python3 APP/argos-ui/check_ui.py                    # in the application's CI, offline
    python3 argos/ui/check_ui.py --against APP/argos-ui # compare a copy with this very source

An application carries its own copy so that no page loads anything from another site, and so that
each application upgrades when it wants. The cost of a copy is that it can drift: this script is
what makes a local edit fail instead of lasting.

The offline check compares the files with the lock written beside them. It catches an accidental
edit, not someone who rewrites the lock too; --against reads the source and catches both.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import sys
from pathlib import Path

LOCK = "argos-ui.lock.json"
SHARED = ("LICENSE", "THIRD-PARTY.md", "VERSION", "apps.json", "check_ui.py", "contracts", "dist", "messages")
HERE = Path(__file__).resolve().parent


def digest(path: Path) -> str:
    data = path.read_bytes()
    if path.suffix not in {".woff2", ".png"}:
        # A Windows checkout may turn LF into CRLF: that is not an edit.
        data = data.replace(b"\r\n", b"\n")
    return hashlib.sha256(data).hexdigest()


def files_in(root: Path, names: tuple[str, ...] | None = None) -> dict[str, str]:
    found = {}
    for path in sorted(root.rglob("*")):
        relative = path.relative_to(root)
        if not path.is_file() or "__pycache__" in relative.parts or relative.as_posix() == LOCK:
            continue
        if names is None or relative.parts[0] in names:
            found[relative.as_posix()] = digest(path)
    return found


def version_of(root: Path) -> str:
    return (root / "VERSION").read_text(encoding="utf-8").strip()


def read_lock(copy: Path) -> dict:
    try:
        lock = json.loads((copy / LOCK).read_text(encoding="utf-8"))
        if isinstance(lock["version"], str) and isinstance(lock["files"], dict):
            return lock
    except (OSError, ValueError, KeyError, TypeError):
        pass
    raise SystemExit(f"{copy}: no readable {LOCK}, this is not a copy of the ARGOS UI base")


def compare(expected: dict[str, str], copy: Path) -> list[str]:
    actual = files_in(copy)
    problems = [f"missing: {name}" for name in expected.keys() - actual.keys()]
    problems += [f"not part of the base: {name}" for name in actual.keys() - expected.keys()]
    problems += [f"edited: {name}" for name in expected.keys() & actual.keys() if expected[name] != actual[name]]
    return sorted(problems)


def report(problems: list[str], copy: Path, version: str) -> int:
    if problems:
        print(f"{copy}: this copy differs from ARGOS UI {version}")
        print("\n".join(f"  {problem}" for problem in problems))
        print("Change the base in the argos repository (ui/), then run check_ui.py --write again.")
        return 1
    print(f"{copy}: ARGOS UI {version}, unchanged")
    return 0


def write(copy: Path) -> int:
    if not (HERE / "tokens.json").is_file():
        raise SystemExit("--write runs from the argos repository (ui/), not from a copy")
    copy = copy.resolve()
    if copy == HERE or HERE in copy.parents or copy in HERE.parents:
        raise SystemExit("the copy cannot be the base itself")
    previous: dict[str, str] = {}
    if copy.exists() and any(copy.iterdir()):
        previous = read_lock(copy)["files"]
        edits = compare(previous, copy)
        if edits:
            # Overwriting would lose work that belongs in the base, or a file someone put here.
            print("\n".join(f"  {edit}" for edit in edits))
            raise SystemExit(f"{copy}: local changes found, nothing was written")
    expected = files_in(HERE, SHARED)
    for name in previous.keys() - expected.keys():
        (copy / name).unlink()
    for name in expected:
        target = copy / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(HERE / name, target)
    lock = {"version": version_of(HERE), "files": expected}
    (copy / LOCK).write_text(json.dumps(lock, indent=2) + "\n", encoding="utf-8", newline="\n")
    print(f"{copy}: ARGOS UI {lock['version']} written, {len(expected)} files")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Copy the ARGOS UI base, or check a copy.")
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--write", metavar="COPY", type=Path, help="install or upgrade a copy")
    action.add_argument("--against", metavar="COPY", type=Path, help="compare a copy with this source")
    args = parser.parse_args(argv)
    if args.write:
        return write(args.write)
    if args.against:
        return report(compare(files_in(HERE, SHARED), args.against), args.against, version_of(HERE))
    lock = read_lock(HERE)
    return report(compare(lock["files"], HERE), HERE, lock["version"])


if __name__ == "__main__":
    sys.exit(main())

"""Overlays ajoutés par scripts/lib/compose.sh, partagé par start.sh, stop.sh et build.sh."""

import subprocess
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parent.parent.parent
LIB = ROOT / "scripts/lib/compose.sh"
OVERLAY = "deploy/docker/docker-compose.cleaning.yml"


def compose_init(cwd, **env):
    """Commande Compose et état de l'overlay Désherber, calculés dans un dossier isolé."""
    proc = subprocess.run(
        ["bash", "-c", f'set -euo pipefail; source "{LIB}"; spectra_compose_init; '
                       'echo "$SPECTRA_CLEANING_OVERLAY"; echo "${COMPOSE[*]}"'],
        cwd=cwd, capture_output=True, text=True, check=True, env={"PATH": "/usr/bin:/bin", **env})
    state, command = proc.stdout.splitlines()
    return state, command


def config(cwd, name="data/config/cleaning.yml"):
    path = cwd / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("spectra: {}\n", encoding="utf-8")


@pytest.mark.parametrize("env_file,has_config,expected", [
    ("SPECTRA_CLEANING_ENABLED=true\n", True, "1"),
    ("SPECTRA_CLEANING_ENABLED=true\r\n", True, "1"),
    ("SPECTRA_CLEANING_ENABLED=true\n", False, "no-config"),
    ("SPECTRA_CLEANING_ENABLED=false\n", True, "0"),
    ("SPECTRA_CLEANING_ENABLED=false\nSPECTRA_CLEANING_ENABLED=true\n", True, "1"),
    ("", True, "0"),
])
def test_cleaning_overlay_needs_both_the_switch_and_the_file(tmp_path, env_file, has_config, expected):
    (tmp_path / ".env").write_bytes(env_file.encode())
    if has_config:
        config(tmp_path)

    state, command = compose_init(tmp_path)

    assert state == expected
    assert (OVERLAY in command) == (expected == "1")


def test_shell_environment_and_custom_file_win_over_dotenv(tmp_path):
    (tmp_path / ".env").write_text("SPECTRA_CLEANING_ENABLED=true\n", encoding="utf-8")
    config(tmp_path, "ailleurs/desherber.yml")

    assert compose_init(tmp_path)[0] == "no-config"
    assert compose_init(tmp_path, SPECTRA_CLEANING_CONFIG_FILE="ailleurs/desherber.yml")[0] == "1"
    assert compose_init(tmp_path, SPECTRA_CLEANING_ENABLED="false")[0] == "0"


def test_windows_scripts_include_the_same_overlay():
    for script in ("start.bat", "stop.bat"):
        assert OVERLAY in (ROOT / "scripts" / script).read_text(encoding="utf-8"), script

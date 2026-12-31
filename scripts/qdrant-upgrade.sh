#!/usr/bin/env bash
# =============================================================================
# qdrant-upgrade.sh — monte le stockage Qdrant existant (data/qdrant) d'une version
# mineure à la fois, avec sauvegarde et vérification à chaque étape.
#
# POURQUOI
# Qdrant n'accepte pas de sauter des versions mineures, même sur un seul nœud : chaque
# version mineure applique ses migrations de stockage et ne garantit la lecture que des
# données de la mineure précédente. Passer de 1.16.3 à 1.21.0 d'un coup peut donc laisser
# des migrations non appliquées. On passe par le dernier correctif de chaque mineure :
#   v1.16.3 → v1.17.1 → v1.18.3 → v1.19.2 → v1.20.4 → v1.21.0
#
# CE QUE FAIT LE SCRIPT
#   1. arrête spectra-api (seul écrivain de l'index) et le service qdrant ;
#   2. copie data/qdrant vers data/qdrant.backup-<version>-<date> (propriétaires conservés) ;
#   3. relève, sur la version d'origine, les collections, alias, statuts et nombres de points ;
#   4. démarre Qdrant à chaque étape (conteneur jetable sur 127.0.0.1:16334), attend que toutes les collections soient « green »,
#      et vérifie que collections, alias et nombres de points sont inchangés ;
#   5. écrit la version atteinte dans data/qdrant-version (lu par start.sh).
# Au moindre écart, il s'arrête et affiche la commande de restauration.
#
# Usage : ./scripts/qdrant-upgrade.sh [--from vX.Y.Z] [--to vX.Y.Z] [--no-backup] [--check]
#   --from       version qui a écrit data/qdrant, si data/qdrant-version et le conteneur
#                spectra-qdrant ne permettent pas de la retrouver (défaut des installations
#                antérieures : v1.16.3, seule version livrée avant la 1.20)
#   --to         version cible (défaut : QDRANT_IMAGE_TAG de l'environnement ou de .env,
#                sinon celle du fichier Compose)
#   --no-backup  ne pas copier data/qdrant (déconseillé)
#   --check      ne rien modifier : code 0 si le démarrage direct est sûr, 3 sinon
# =============================================================================
set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR/.."
# shellcheck source=lib/compose.sh
source "$SCRIPT_DIR/lib/compose.sh"

# Dernier correctif de chaque version mineure, dans l'ordre de passage.
CHAIN=(v1.16.3 v1.17.1 v1.18.3 v1.19.2 v1.20.4 v1.21.0)
LEGACY_DEFAULT=v1.16.3
DATA_DIR="data/qdrant"
MARKER="data/qdrant-version"
# Pendant la migration, Qdrant tourne hors Compose (le service de la pile ne publie aucun
# port) : conteneur jetable sur la boucle locale, même répertoire de stockage.
UPGRADE_PORT="${SPECTRA_QDRANT_UPGRADE_PORT:-16334}"
UPGRADE_NAME="spectra-qdrant-upgrade"
QDRANT_URL="http://127.0.0.1:$UPGRADE_PORT"

FROM="" TO="" BACKUP=1 CHECK=0
while [[ $# -gt 0 ]]; do
    case "$1" in
        --from) FROM="$2"; shift 2 ;;
        --to) TO="$2"; shift 2 ;;
        --no-backup) BACKUP=0; shift ;;
        --check) CHECK=1; shift ;;
        -h|--help) sed -n '2,32p' "$0"; exit 0 ;;
        *) echo "Option inconnue : $1" >&2; exit 2 ;;
    esac
done

compose_default_tag() {
    # shellcheck disable=SC2016  # le motif cherche littéralement ${QDRANT_IMAGE_TAG:-…}
    sed -n 's/.*qdrant\/qdrant:\${QDRANT_IMAGE_TAG:-\([^}]*\)}.*/\1/p' "$SPECTRA_COMPOSE_FILE" | head -1
}
TO="${TO:-${QDRANT_IMAGE_TAG:-$(spectra_env_value QDRANT_IMAGE_TAG)}}"
TO="${TO:-$(compose_default_tag)}"

minor() { local v="${1#v}"; v="${v%%-*}"; echo "${v%.*}"; }          # v1.17.1 → 1.17
minor_num() { local m; m="$(minor "$1")"; echo "${m#*.}"; }            # v1.17.1 → 17

has_data() { [ -d "$DATA_DIR/collections" ] && [ -n "$(ls -A "$DATA_DIR/collections" 2>/dev/null)" ]; }

stored_version() {
    if [ -s "$MARKER" ]; then tr -d '[:space:]' < "$MARKER"; return; fi
    local image
    image="$(docker inspect --format '{{.Config.Image}}' spectra-qdrant 2>/dev/null || true)"
    if [[ "$image" == qdrant/qdrant:v* ]]; then echo "${image#qdrant/qdrant:}"; return; fi
    echo ""
}

if ! has_data; then
    [[ "$CHECK" -eq 1 ]] || echo "Aucune collection dans $DATA_DIR : rien à migrer."
    mkdir -p "$(dirname "$MARKER")" && echo "$TO" > "$MARKER"
    exit 0
fi

DETECTED="$(stored_version)"
FROM="${FROM:-${DETECTED:-$LEGACY_DEFAULT}}"
GAP=$(( $(minor_num "$TO") - $(minor_num "$FROM") ))

if [[ "$CHECK" -eq 1 ]]; then
    if [[ "$(minor "$FROM")" != 1.* || "$(minor "$TO")" != 1.* ]]; then exit 3; fi
    if (( GAP <= 1 )); then
        # Une mineure d'écart au plus : Qdrant migre seul. On note la version qui va écrire.
        (( GAP >= 0 )) && echo "$TO" > "$MARKER"
        exit 0
    fi
    echo "Stockage Qdrant écrit par $FROM${DETECTED:+} ; cible $TO : $GAP versions mineures d'écart." >&2
    echo "Qdrant ne permet pas de sauter de version mineure. Lancez : ./scripts/qdrant-upgrade.sh" >&2
    exit 3
fi

if (( GAP < 0 )); then
    echo "Cible $TO antérieure à $FROM : Qdrant ne sait pas revenir en arrière. Restaurez une sauvegarde." >&2
    exit 1
fi
if (( GAP == 0 )); then
    echo "Stockage déjà en $(minor "$FROM").x : rien à migrer."; echo "$TO" > "$MARKER"; exit 0
fi

# Étapes : les maillons de CHAIN strictement au-dessus de FROM, jusqu'à TO inclus.
STEPS=()
for tag in "${CHAIN[@]}"; do
    n="$(minor_num "$tag")"
    if (( n > $(minor_num "$FROM") && n < $(minor_num "$TO") )); then STEPS+=("$tag"); fi
done
STEPS+=("$TO")
if (( ${#STEPS[@]} != GAP )); then
    echo "Chemin incomplet entre $FROM et $TO (CHAIN à compléter dans ce script)." >&2
    exit 1
fi

echo "► Migration Qdrant : $FROM → ${STEPS[*]}"
[[ -z "$DETECTED" ]] && echo "  (version d'origine non enregistrée : $FROM supposée ; --from pour la préciser)"

spectra_compose_init
qdrant_down() { docker rm -f "$UPGRADE_NAME" >/dev/null 2>&1 || true; }
qdrant_up() {
    qdrant_down
    docker run -d --name "$UPGRADE_NAME" -p "127.0.0.1:$UPGRADE_PORT:6333" \
        -e QDRANT__TELEMETRY_DISABLED=true -v "$PWD/$DATA_DIR:/qdrant/storage" "qdrant/qdrant:$1" >/dev/null
    local _
    for _ in $(seq 300); do
        if python3 -c "import urllib.request,sys; urllib.request.urlopen(sys.argv[1]+'/readyz', timeout=2)" \
            "$QDRANT_URL" 2>/dev/null; then return 0; fi
        if [[ "$(docker inspect -f '{{.State.Running}}' "$UPGRADE_NAME" 2>/dev/null)" != "true" ]]; then
            docker logs --tail 30 "$UPGRADE_NAME" >&2 || true
            echo "  ✗ Qdrant $1 s'est arrêté au démarrage" >&2
            return 1
        fi
        sleep 1
    done
    echo "  ✗ Qdrant $1 n'est pas prêt après 5 min" >&2
    return 1
}

# Relevé JSON : version, alias, et pour chaque collection statut et nombre exact de points.
snapshot() {
    python3 - "$QDRANT_URL" <<'PY'
import json, sys, time, urllib.request
base = sys.argv[1]
def call(method, path, body=None):
    req = urllib.request.Request(base + path, method=method,
        data=None if body is None else json.dumps(body).encode(),
        headers={"Content-Type": "application/json"})
    return json.load(urllib.request.urlopen(req, timeout=60))
version = call("GET", "/")["version"]
names = sorted(c["name"] for c in call("GET", "/collections")["result"]["collections"])
deadline = time.time() + 1800
while True:
    status = {n: call("GET", f"/collections/{n}")["result"]["status"] for n in names}
    if all(s == "green" for s in status.values()) or time.time() > deadline:
        break
    time.sleep(5)
out = {
    "aliases": sorted((a["alias_name"], a["collection_name"]) for a in call("GET", "/aliases")["result"]["aliases"]),
    "collections": {n: {"status": status[n],
                        "points": call("POST", f"/collections/{n}/points/count", {"exact": True})["result"]["count"]}
                    for n in names},
}
print(json.dumps({"version": version, **out}))
PY
}

same_content() {
    python3 - "$1" "$2" <<'PY'
import json, sys
a, b = json.loads(sys.argv[1]), json.loads(sys.argv[2])
bad = [n for n, c in b["collections"].items() if c["status"] != "green"]
if a["aliases"] != b["aliases"]: print("alias différents"); sys.exit(1)
if a["collections"].keys() != b["collections"].keys(): print("collections différentes"); sys.exit(1)
diff = [n for n in a["collections"] if a["collections"][n]["points"] != b["collections"][n]["points"]]
if diff: print("nombre de points différent : " + ", ".join(diff)); sys.exit(1)
if bad: print("collections non « green » : " + ", ".join(bad)); sys.exit(1)
print(f'{len(a["collections"])} collections, {sum(c["points"] for c in a["collections"].values())} points, {len(a["aliases"])} alias')
PY
}

BACKUP_DIR=""
restore_hint() {
    echo "" >&2
    echo "Migration interrompue. Données d'origine : ${BACKUP_DIR:-aucune sauvegarde (--no-backup)}" >&2
    if [[ -n "$BACKUP_DIR" ]]; then
        echo "Pour revenir en $FROM :" >&2
        echo "  docker run --rm -v \"\$PWD/data:/data\" --entrypoint bash qdrant/qdrant:$FROM -c 'rm -rf /data/qdrant && cp -a /data/$(basename "$BACKUP_DIR") /data/qdrant'" >&2
        echo "  echo $FROM > $MARKER   # puis QDRANT_IMAGE_TAG=$FROM dans .env" >&2
    fi
}
trap 'qdrant_down; restore_hint' ERR

echo "► Arrêt de spectra-api et de qdrant pendant la migration"
"${COMPOSE[@]}" stop spectra-api qdrant >/dev/null 2>&1 || true

echo "► Relevé de référence sous $FROM"
qdrant_up "$FROM"
REF="$(snapshot)"
echo "  $(same_content "$REF" "$REF")"
qdrant_down

if [[ "$BACKUP" -eq 1 ]]; then
    BACKUP_DIR="data/qdrant.backup-$FROM-$(date +%Y%m%d-%H%M%S)"
    echo "► Sauvegarde : $BACKUP_DIR ($(du -sh "$DATA_DIR" 2>/dev/null | cut -f1))"
    docker run --rm -v "$PWD/data:/data" --entrypoint bash "qdrant/qdrant:$FROM" \
        -c "cp -a /data/qdrant /data/$(basename "$BACKUP_DIR")"
fi

for tag in "${STEPS[@]}"; do
    echo "► Étape $tag"
    qdrant_up "$tag"
    NOW="$(snapshot)"
    if ! result="$(same_content "$REF" "$NOW")"; then
        echo "  ✗ $result" >&2
        false
    fi
    echo "  ✓ $result"
    qdrant_down
    echo "$tag" > "$MARKER"
done

trap - ERR
echo ""
echo "✓ Stockage Qdrant migré en $TO (version enregistrée dans $MARKER)."
[[ -n "$BACKUP_DIR" ]] && echo "  Sauvegarde conservée : $BACKUP_DIR — à supprimer une fois la pile vérifiée."
echo "  Relancez la pile : ./scripts/start.sh"

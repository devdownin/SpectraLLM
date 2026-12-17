#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# Spectra — Script de configuration initiale (Linux / macOS)
#
# Usage : ./setup.sh [--download-embed] [--download-chat] [--download-reranker]
#
#   --download-embed     Télécharge nomic-embed-text (~81 Mo) si absent
#   --download-chat      Télécharge Qwen2.5-7B-Instruct Q4_K_M (~4.7 Go) si absent
#   --download-reranker  Télécharge l'artefact ONNX du reranker (~0,5 Go) si absent.
#                        Optionnel : le reranking est désactivé par défaut.
# ─────────────────────────────────────────────────────────────────────────────

set -euo pipefail
# Les scripts vivent dans scripts/ mais opèrent sur la racine du dépôt
# (data/, .env, .env.example, docker-compose via --project-directory .).
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR/.."

DOWNLOAD_EMBED=0
DOWNLOAD_CHAT=0
DOWNLOAD_RERANKER=0
ERRORS=0

for arg in "$@"; do
  case "$arg" in
    --download-embed)    DOWNLOAD_EMBED=1    ;;
    --download-chat)     DOWNLOAD_CHAT=1     ;;
    --download-reranker) DOWNLOAD_RERANKER=1 ;;
  esac
done

green()  { echo -e "\033[32m$*\033[0m"; }
yellow() { echo -e "\033[33m$*\033[0m"; }
red()    { echo -e "\033[31m$*\033[0m"; }

# Télécharge une URL vers un fichier, SANS JAMAIS laisser un résultat partiel à
# l'emplacement final.
#
# POURQUOI CETTE FONCTION EXISTE
# Les téléchargements écrivaient directement sur le nom définitif. Une coupure réseau, un
# Ctrl-C ou un disque plein laissaient donc un GGUF tronqué à l'emplacement attendu — et le
# lancement suivant, qui ne teste que la PRÉSENCE du fichier, annonçait « [OK] présent —
# 2,1G ». La pile démarrait, et la panne se manifestait ailleurs : llama-server refusant le
# modèle, ou l'entrypoint attendant un fichier qui existe. Silencieux au moment où il est
# commis, diagnostiqué très loin de sa cause.
#
# On télécharge donc vers « .part », et on ne renomme qu'au succès. Le fichier final
# n'existe que s'il est complet.
#
# Ce détour rend en prime la REPRISE possible : « -C - » repart de l'octet où l'on s'était
# arrêté. Sur 4,7 Go et une connexion domestique, c'est la différence entre reprendre les
# 10 % manquants et retélécharger les 90 % déjà obtenus. Passé inconditionnellement : curl
# démarre à zéro si le .part est absent, et ne fait rien s'il est déjà complet.
#
# Trois tentatives, parce que « --retry » de curl ne couvre que les erreurs transitoires
# (5xx, délais) et pas une connexion coupée en cours de transfert — le cas le plus fréquent
# sur un fichier de plusieurs gigaoctets.
# Empreinte SHA-256 d'un fichier. sha256sum (GNU) ou shasum (macOS) — échec silencieux
# si aucun des deux n'existe, auquel cas l'appelant le signale plutôt que de conclure.
file_sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | cut -d' ' -f1
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | cut -d' ' -f1
  else
    return 1
  fi
}

# fetch_file URL DESTINATION [MAGIC] [SHA256_ATTENDUE]
fetch_file() {
  url="$1"; dest="$2"; part="$2.part"
  magic="${3:-}"; expected="${4:-}"
  for attempt in 1 2 3; do
    if [ -s "$part" ]; then
      echo "  Reprise : $(du -h "$part" | cut -f1) déjà téléchargés..."
    fi
    # --fail : une 404 ou une page d'erreur doit échouer, pas être enregistrée comme si
    # c'était le modèle.
    if curl -L --fail --progress-bar --retry 3 --retry-delay 2 -C - "$url" -o "$part"; then
      # ── Vérifications AVANT le renommage ────────────────────────────────────
      # Ce qui échoue ici ne doit jamais porter le nom définitif : c'est toute la
      # raison d'être du « .part ».

      # Les premiers octets du format attendu. Un miroir mal configuré, un portail
      # captif ou une page d'erreur renvoyée en 200 passent « --fail » sans encombre —
      # et donnent un « modèle » que llama.cpp ne rejettera qu'au démarrage, plusieurs
      # étapes plus loin. Quatre octets suffisent à le savoir tout de suite.
      if [ -n "$magic" ] && [ "$(head -c "${#magic}" "$part" 2>/dev/null)" != "$magic" ]; then
        red "  [ERREUR] Le fichier reçu ne commence pas par « $magic » : ce n'est pas le"
        echo "  format attendu. Vérifiez l'URL (miroir, proxy, portail captif) :"
        echo "    $url"
        rm -f "$part"
        return 1
      fi

      # Empreinte : vérifiée si elle est épinglée, affichée sinon — même convention que
      # LLMFIT_SHA256 dans deploy/docker/Dockerfile, pour qu'épingler ne demande que de
      # recopier la valeur obtenue.
      actual="$(file_sha256 "$part" 2>/dev/null || true)"
      if [ -z "$actual" ]; then
        [ -n "$expected" ] && yellow "  Ni sha256sum ni shasum : empreinte NON vérifiée."
      elif [ -n "$expected" ] && [ "$actual" != "$expected" ]; then
        red "  [ERREUR] Empreinte SHA-256 incorrecte — fichier corrompu ou substitué."
        echo "    attendue : $expected"
        echo "    obtenue  : $actual"
        rm -f "$part"
        return 1
      elif [ -n "$expected" ]; then
        green "  [OK] empreinte SHA-256 vérifiée"
      else
        echo "  Empreinte SHA-256 : $actual"
      fi

      mv -f "$part" "$dest"
      return 0
    fi
    if [ "$attempt" -lt 3 ]; then
      yellow "  Échec du transfert — nouvelle tentative ($((attempt + 1))/3) dans 3 s..."
      sleep 3
    fi
  done
  # Le .part est CONSERVÉ : la prochaine exécution reprendra où celle-ci s'est arrêtée.
  return 1
}

# Lit une variable depuis .env (sans sourcer le fichier), guillemets retirés.
# Renvoie une chaîne vide — et un succès — si la clé est absente.
#
# Le « || true » n'est pas cosmétique : sous « set -euo pipefail », un grep sans
# correspondance fait échouer tout le pipeline, et une affectation
# « VAR="$(read_env_var ABSENTE)" » interrompait alors setup.sh sans le moindre message,
# résumé final compris. Le défaut était latent tant que la seule clé lue
# (LLM_CHAT_MODEL_FILE) figurait dans .env.example ; il devient systématique dès qu'on lit
# une clé optionnelle.
read_env_var() {
  local key="$1"
  [ -f ".env" ] || return 0
  grep -E "^${key}=" .env | tail -n1 | cut -d= -f2- | sed -e 's/^"//' -e 's/"$//' || true
}

# Insère ou met à jour une variable dans .env.
set_env_var() {
  local key="$1" val="$2" tmp
  [ -f ".env" ] || touch ".env"
  if grep -qE "^${key}=" ".env"; then
    tmp="$(mktemp)"
    grep -vE "^${key}=" ".env" > "$tmp"
    printf '%s=%s\n' "$key" "$val" >> "$tmp"
    mv "$tmp" ".env"
  else
    printf '%s=%s\n' "$key" "$val" >> ".env"
  fi
}

echo "======================================"
echo "  Spectra — Configuration initiale"
echo "======================================"
echo

# ── 1. Java ───────────────────────────────────────────────────────────────
echo "> [1/7] Vérification de Java 25..."
if [ -f "$SCRIPT_DIR/setup-java.sh" ]; then
  if ! "$SCRIPT_DIR/setup-java.sh"; then
    ERRORS=$((ERRORS + 1))
  fi
fi

# ── 2. Docker ─────────────────────────────────────────────────────────────
echo
echo "> [2/7] Vérification de Docker..."
if ! docker info > /dev/null 2>&1; then
  red "  [ERREUR] Docker n'est pas démarré ou n'est pas installé."
  echo "  Installez Docker Desktop : https://www.docker.com/products/docker-desktop"
  ERRORS=$((ERRORS + 1))
else
  green "  [OK] $(docker --version)"
fi

# ── 3. Répertoires de données ──────────────────────────────────────────────
echo
echo "> [3/7] Création des répertoires de données..."
for dir in data/documents data/dataset data/fine-tuning data/fine-tuning/merged data/models data/source data/qdrant; do
  if [ ! -d "$dir" ]; then
    mkdir -p "$dir"
    echo "  [CRÉÉ] $dir"
  else
    green "  [OK]   $dir"
  fi
done

# ── 4. Fichier .env ────────────────────────────────────────────────────────
#
# Ce script ne COPIE PLUS .env.example. La copie paraissait inoffensive ; elle ne l'était
# pas. .env.example est un CATALOGUE commenté, mais il laisse 39 clés actives, et une
# valeur posée dans .env l'emporte sur tout le reste. En copier le fichier entier :
#   — figeait LLM_PARALLEL=1 et LLM_CONTEXT=8192, donc annulait le dimensionnement
#     calculé par detect-env.sh d'après la RAM et le nombre de cœurs ;
#   — injectait dans le conteneur d'API SPECTRA_KAFKA_BOOTSTRAP_SERVERS=localhost:9092,
#     alors que le broker s'appelle kafka:29092 sur le réseau Compose — l'API cherchait
#     donc Kafka dans son propre conteneur ;
#   — et, comme elle créait .env AVANT detect-env.sh, elle faisait sortir celui-ci sans
#     rien écrire : ni profil matériel, ni SPECTRA_GPU_ENABLED, donc pas d'accélération
#     GPU, y compris quand l'utilisateur avait demandé --gpu.
#
# detect-env.sh est désormais le seul créateur de .env ; .env.example reste la référence
# où l'on va chercher, à la ligne, ce qu'on veut surcharger.
echo
echo "> [4/7] Fichier de configuration .env..."
if [ ! -f ".env" ]; then
  bash "$SCRIPT_DIR/detect-env.sh"
  green "  [CRÉÉ] .env généré d'après le matériel détecté"
  echo "  Options disponibles : voir .env.example (catalogue commenté)."
else
  green "  [OK] .env existe déjà — vos réglages sont conservés"
fi

# ── 5. Modèle d'embedding ─────────────────────────────────────────────────
# D'OÙ VIENNENT LES MODÈLES
# HF_ENDPOINT est DÉJÀ la convention du projet pour les environnements contraints :
# docker-compose.yml la transmet au reranker et au trainer, et .env.example l'explique.
# Les scripts de setup la suivent plutôt que d'inventer une seconde variable pour le même
# besoin — un miroir d'entreprise se déclare donc UNE fois, et vaut pour toute la pile.
#
# Pour une source qui n'est pas un miroir HuggingFace (serveur d'artefacts interne, copie
# sur un partage), SPECTRA_EMBED_MODEL_URL et SPECTRA_CHAT_MODEL_URL remplacent l'URL
# entière — même échappatoire que SPECTRA_RERANKER_ONNX_URL, déjà présente plus bas.
HF_ENDPOINT="${HF_ENDPOINT:-$(read_env_var HF_ENDPOINT)}"
HF_ENDPOINT="${HF_ENDPOINT:-https://huggingface.co}"
HF_ENDPOINT="${HF_ENDPOINT%/}"

# URL déclarée UNE fois : elle est reprise telle quelle dans le message qui explique le
# téléchargement manuel. Deux copies divergeraient, et c'est celle que l'utilisateur lit
# quand le téléchargement automatique a échoué — donc celle qui doit être juste.
EMBED_MODEL_URL="${SPECTRA_EMBED_MODEL_URL:-$(read_env_var SPECTRA_EMBED_MODEL_URL)}"
EMBED_MODEL_URL="${EMBED_MODEL_URL:-$HF_ENDPOINT/nomic-ai/nomic-embed-text-v1.5-GGUF/resolve/main/nomic-embed-text-v1.5.Q4_K_M.gguf}"
# Empreinte attendue. VIDE par défaut, faute de valeur publiée en amont : le script affiche
# alors celle qu'il obtient, qu'il suffit de recopier ici ou dans .env pour la figer.
EMBED_MODEL_SHA256="${SPECTRA_EMBED_MODEL_SHA256:-$(read_env_var SPECTRA_EMBED_MODEL_SHA256)}"
echo
echo "> [5/7] Modèle d'embedding (data/models/embed.gguf)..."
if [ -f "data/models/embed.gguf" ]; then
  SIZE=$(du -sh data/models/embed.gguf | cut -f1)
  green "  [OK] embed.gguf présent — $SIZE"
else
  if [ "$DOWNLOAD_EMBED" -eq 1 ]; then
    echo "  Téléchargement de nomic-embed-text-v1.5.Q4_K_M.gguf (~81 Mo)..."
    if fetch_file "$EMBED_MODEL_URL" data/models/embed.gguf GGUF "$EMBED_MODEL_SHA256"; then
      green "  [OK] embed.gguf téléchargé"
    else
      red "  [ERREUR] Échec du téléchargement de embed.gguf."
      echo "  Le transfert partiel est conservé : relancez pour reprendre où il s'est arrêté."
      ERRORS=$((ERRORS + 1))
    fi
  else
    yellow "  [MANQUANT] data/models/embed.gguf absent"
    echo
    echo "  Téléchargement automatique :"
    echo "    ./setup.sh --download-embed"
    echo "  Ou manuellement :"
    echo "    curl -L $EMBED_MODEL_URL \\"
    echo "         -o data/models/embed.gguf"
    ERRORS=$((ERRORS + 1))
  fi
fi

# ── 6. Modèle de chat ─────────────────────────────────────────────────────
# Le modèle doit résider dans data/models/ sous le nom que la stack Docker lit
# (data/models/${LLM_CHAT_MODEL_FILE}), sinon llm-chat ne le trouve pas et attend
# indéfiniment : la stack démarre, mais le chat ne répond jamais.
CHAT_DOWNLOAD_NAME="Qwen2.5-7B-Instruct-Q4_K_M.gguf"
CHAT_MODEL_URL="${SPECTRA_CHAT_MODEL_URL:-$(read_env_var SPECTRA_CHAT_MODEL_URL)}"
CHAT_MODEL_URL="${CHAT_MODEL_URL:-$HF_ENDPOINT/bartowski/Qwen2.5-7B-Instruct-GGUF/resolve/main/$CHAT_DOWNLOAD_NAME}"
CHAT_MODEL_SHA256="${SPECTRA_CHAT_MODEL_SHA256:-$(read_env_var SPECTRA_CHAT_MODEL_SHA256)}"
CHAT_MODEL_FILE="$(read_env_var LLM_CHAT_MODEL_FILE)"
CHAT_MODEL_FILE="${CHAT_MODEL_FILE:-$CHAT_DOWNLOAD_NAME}"
CHAT_MODEL_PATH="data/models/$CHAT_MODEL_FILE"
echo
echo "> [6/7] Modèle de chat ($CHAT_MODEL_PATH)..."
if [ -f "$CHAT_MODEL_PATH" ]; then
  SIZE=$(du -sh "$CHAT_MODEL_PATH" | cut -f1)
  green "  [OK] $CHAT_MODEL_FILE présent — $SIZE"
  set_env_var LLM_CHAT_MODEL_FILE "$CHAT_MODEL_FILE"
else
  if [ "$DOWNLOAD_CHAT" -eq 1 ]; then
    # Téléchargement dans data/models/ sous le nom attendu par la stack.
    CHAT_MODEL_FILE="$CHAT_DOWNLOAD_NAME"
    CHAT_MODEL_PATH="data/models/$CHAT_MODEL_FILE"
    echo "  Téléchargement de $CHAT_DOWNLOAD_NAME (~4,7 Go)..."
    echo "  (plusieurs minutes selon votre connexion ; une coupure se reprend au relancement)"
    if fetch_file "$CHAT_MODEL_URL" "$CHAT_MODEL_PATH" GGUF "$CHAT_MODEL_SHA256"; then
      green "  [OK] $CHAT_MODEL_FILE téléchargé"
      # Aligner .env pour que la stack Docker charge bien ce fichier. UNIQUEMENT au succès :
      # pointer .env vers un fichier qui n'a pas fini d'arriver ferait attendre llm-chat
      # indéfiniment sur une cible incomplète.
      set_env_var LLM_CHAT_MODEL_FILE "$CHAT_MODEL_FILE"
      echo "  LLM_CHAT_MODEL_FILE=$CHAT_MODEL_FILE écrit dans .env"
    else
      red "  [ERREUR] Échec du téléchargement de $CHAT_MODEL_FILE."
      echo "  Le transfert partiel est conservé : relancez pour reprendre où il s'est arrêté."
      ERRORS=$((ERRORS + 1))
    fi
    # Aucune réécriture d'alias : ce script télécharge désormais le modèle PAR DÉFAUT
    # du projet, dont l'alias par défaut décrit déjà correctement le fichier obtenu.
    # (Auparavant il fournissait un Phi-3.5 et devait corriger l'étiquette.)
  else
    yellow "  [MANQUANT] $CHAT_MODEL_PATH absent"
    echo
    echo "  Option 1 — Téléchargement automatique (Qwen2.5-7B-Instruct ~4.7 Go) :"
    echo "    ./setup.sh --download-chat"
    echo
    echo "  Option 2 — Tout modèle GGUF instruction-tuned fonctionne :"
    echo "    placez votre fichier dans data/models/ et renseignez"
    echo "    LLM_CHAT_MODEL_FILE=<nom-du-fichier.gguf> dans .env"
    ERRORS=$((ERRORS + 1))
  fi
fi

# ── 7. Artefact ONNX du reranker ──────────────────────────────────────────
# Le reranking est ACTIF par défaut (spectra.reranker.enabled=true, moteur onnx) : son
# artefact fait donc partie de la pile par défaut, et il est récupéré s'il manque — sans
# qu'aucune option ne soit nécessaire. --download-reranker ne sert plus qu'à le forcer
# quand le reranking a été désactivé.
#
# Défaut d'URL : l'export ONNX publié EN AMONT par le dépôt du modèle multilingue par défaut
# (mmarco-mMiniLMv2), épinglé à un commit — l'artefact ne change que si on change ce commit.
# L'asset de release prévu à l'origine (tag reranker-onnx-v1, décision D1 de
# archives/docs/process/plan-migration-java.fr.md) n'a jamais été publié : toute installation neuve
# tournait sans reranking, avec un 404 au téléchargement.
RERANKER_ONNX_URL_DEFAULT="https://huggingface.co/cross-encoder/mmarco-mMiniLMv2-L12-H384-v1/resolve/1427fd652930e4ba29e8149678df786c240d8825"
RERANKER_DIR="data/models/reranker"
RERANKER_ONNX_URL="${SPECTRA_RERANKER_ONNX_URL:-$(read_env_var SPECTRA_RERANKER_ONNX_URL)}"
RERANKER_ONNX_URL="${RERANKER_ONNX_URL:-$RERANKER_ONNX_URL_DEFAULT}"
# Chemin du graphe ONNX SOUS l'URL ci-dessus. Les exports HuggingFace rangent le graphe dans
# onnx/ (ex. onnx/model_int8.onnx pour bge-reranker-v2-m3) ; il est toujours enregistré
# localement sous model.onnx, le nom qu'attend le moteur.
RERANKER_ONNX_MODEL_FILE="${SPECTRA_RERANKER_ONNX_MODEL_FILE:-$(read_env_var SPECTRA_RERANKER_ONNX_MODEL_FILE)}"
RERANKER_ONNX_MODEL_FILE="${RERANKER_ONNX_MODEL_FILE:-onnx/model.onnx}"

# Le reranking est-il attendu ? Absent de .env = défaut applicatif, donc actif.
RERANKER_ENABLED="$(read_env_var SPECTRA_RERANKER_ENABLED)"
RERANKER_ENABLED="${RERANKER_ENABLED:-true}"

echo
echo "> [7/7] Artefact ONNX du reranker ($RERANKER_DIR)..."
if [ -f "$RERANKER_DIR/model.onnx" ] && [ -f "$RERANKER_DIR/tokenizer.json" ]; then
  SIZE=$(du -sh "$RERANKER_DIR" | cut -f1)
  green "  [OK] artefact présent — $SIZE"
elif [ "$DOWNLOAD_RERANKER" -eq 1 ] || [ "$RERANKER_ENABLED" = "true" ]; then
    mkdir -p "$RERANKER_DIR"
    echo "  Récupération de l'artefact (~0,5 Go) depuis :"
    echo "    $RERANKER_ONNX_URL"
    RERANKER_OK=1
    # --fail (dans fetch_file) : une 404 doit échouer, pas laisser une page HTML nommée
    # model.onnx — ONNX Runtime ne la rejetterait qu'au premier rerank, longtemps après le setup.
    if ! fetch_file "${RERANKER_ONNX_URL%/}/$RERANKER_ONNX_MODEL_FILE" "$RERANKER_DIR/model.onnx"; then
      RERANKER_OK=0
    fi
    if ! fetch_file "${RERANKER_ONNX_URL%/}/tokenizer.json" "$RERANKER_DIR/tokenizer.json"; then
      RERANKER_OK=0
    fi
    if [ "$RERANKER_OK" -eq 1 ]; then
      green "  [OK] artefact téléchargé"
    elif [ "$DOWNLOAD_RERANKER" -eq 1 ]; then
      # Demande EXPLICITE : l'échec doit être une erreur, l'utilisateur l'a réclamé.
      red "  [ERREUR] Échec du téléchargement de l'artefact."
      echo "  L'URL doit désigner le RÉPERTOIRE contenant model.onnx et tokenizer.json,"
      echo "  pas l'un des deux fichiers. Vérifiez SPECTRA_RERANKER_ONNX_URL."
      ERRORS=$((ERRORS + 1))
    else
      # Récupération AUTOMATIQUE : son échec ne doit pas faire échouer l'installation.
      # Le reranking est un raffinement du RAG, pas une dépendance : sans artefact, le
      # backend le déclare indisponible et sert les requêtes à l'identique. Compter une
      # erreur ici afficherait « Configuration incomplète » alors que rien ne l'est.
      yellow "  [INFO] artefact indisponible — le RAG fonctionnera sans reranking."
      echo "  Sans conséquence : /api/status en donnera la cause, et les réponses sont"
      echo "  servies dans l'ordre vectoriel. Pour réessayer ou pointer une autre source :"
      echo "    SPECTRA_RERANKER_ONNX_URL=<url> ./scripts/setup.sh --download-reranker"
      echo "  Pour produire l'artefact hors ligne : archives/docs/process/audit-python-java.fr.md (§6.3 bis)."
    fi
else
  # Seul cas restant : artefact absent, reranking explicitement désactivé, pas de demande
  # explicite. Ne rien télécharger — l'utilisateur a coupé la fonctionnalité.
  green "  [OK] non requis — SPECTRA_RERANKER_ENABLED=$RERANKER_ENABLED"
  echo "  Pour récupérer l'artefact malgré tout : ./scripts/setup.sh --download-reranker"
fi

# ── Résumé ─────────────────────────────────────────────────────────────────
echo
echo "======================================"
if [ "$ERRORS" -eq 0 ]; then
  green "  [OK] Configuration terminée — tout est en place !"
  echo
  echo "  Pour compiler (nécessite Java 25 local) :"
  echo "    ./scripts/build.sh"
  echo
  echo "  Pour démarrer Spectra :"
  echo "    ./scripts/start.sh"
  echo
  echo "  Pour tester avec des exemples :"
  echo "    ./scripts/adddoc.sh examples"
else
  red "  [!] Configuration incomplète — $ERRORS élément(s) à corriger."
  echo "  Relancez ./setup.sh après avoir résolu les problèmes ci-dessus."
fi
echo "======================================"
echo

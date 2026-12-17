"""
Spectra — Fusion adaptateur LoRA + export GGUF pour llama-server
Usage:
    python scripts/export_gguf.py \
        --adapter data/fine-tuning/adapter \
        --output  data/fine-tuning/merged \
        --base-model phi3
"""

import argparse
import sys
import os
import shutil
import subprocess
import gc

parser = argparse.ArgumentParser()
parser.add_argument("--adapter",    default="data/fine-tuning/adapter")
parser.add_argument("--output",     default="data/fine-tuning/merged")
parser.add_argument("--base-model", default="phi3")
parser.add_argument("--model-name", default="spectra-autoroute",
                    help="Nom du modèle à enregistrer dans Spectra")
# q8_0 : format servi. f16 / bf16 : référence non quantifiée, pour vérifier que la quantification ne
# change pas le comportement (archives/scripts/finetune_audit.py, contrôle de parité GGUF).
parser.add_argument("--outtype", choices=("q8_0", "f16", "bf16"), default="q8_0",
                    help="type des poids GGUF (défaut q8_0, le format servi)")
args = parser.parse_args()

# Mapping alias → repo HF chargé depuis le manifeste UNIQUE base_models.json — la même
# source que train_host.py : l'adaptateur LoRA est entraîné sur un modèle de base précis,
# le fusionner sur un modèle différent fait échouer merge_and_unload.
from base_models import load_base_models
MODEL_MAP = load_base_models()
hf_model = MODEL_MAP.get(args.base_model, args.base_model)

# ── Étape 1 : Fusion LoRA → modèle plein ──────────────────────
print("=== Étape 1 : Fusion de l'adaptateur LoRA ===")
import torch
from transformers import AutoConfig, AutoTokenizer, AutoModelForCausalLM
from peft import PeftModel

from training_resources import check_memory_budget, model_parameter_count

parameter_count = model_parameter_count(AutoConfig.from_pretrained(hf_model))
check_memory_budget(parameter_count, operation="export", model_name=hf_model)

print(f"  Chargement du modèle de base : {hf_model}")
tokenizer = AutoTokenizer.from_pretrained(hf_model)
base_model = AutoModelForCausalLM.from_pretrained(hf_model, dtype=torch.float32)

print(f"  Application de l'adaptateur : {args.adapter}")
model = PeftModel.from_pretrained(base_model, args.adapter)

print("  Fusion (merge_and_unload)...")
model = model.merge_and_unload()

print(f"  Sauvegarde du modèle fusionné : {args.output}/")
os.makedirs(args.output, exist_ok=True)
model.save_pretrained(args.output)
tokenizer.save_pretrained(args.output)
print("  Fusion terminée.\n")
# Conversion runs in a child process: release the parent model so its FP32 weights
# do not remain resident alongside the converter's working set.
del model, base_model, tokenizer
gc.collect()

# ── Étape 2 : Conversion GGUF via llama.cpp ───────────────────
print("=== Étape 2 : Conversion GGUF ===")

# Convertisseur HF → GGUF : celui du paquet llama_cpp s'il est installé, sinon téléchargement
# à révision ÉPINGLÉE (cf. llama_cpp_convert). Auparavant `master` était tiré à chaque export :
# le convertisseur — donc la quantification et les métadonnées écrites dans le GGUF — changeait
# d'un export à l'autre sans que rien ne le signale.
from llama_cpp_convert import pinned_revision, resolve

try:
    convert_script = resolve("convert_hf_to_gguf.py", args.output)
except Exception as e:
    print(f"  ERREUR téléchargement : {e}")
    print("\n  Conversion manuelle :")
    print(f"    1. Récupérez convert_hf_to_gguf.py depuis github.com/ggml-org/llama.cpp "
          f"à la révision {pinned_revision()}")
    print(f"    2. Exécutez : python convert_hf_to_gguf.py {args.output} --outtype {args.outtype}")
    sys.exit(1)

# model.gguf reste le nom du format servi ; une référence f16/bf16 s'écrit à côté, sans l'écraser.
gguf_path = os.path.join(args.output, "model.gguf" if args.outtype == "q8_0" else f"model-{args.outtype}.gguf")
print(f"  Conversion vers : {gguf_path}")
print("  (peut prendre 1-2 minutes...)")

# Sortie NON capturée : elle est héritée, donc diffusée ligne à ligne jusqu'au flux de suivi.
# `capture_output=True` l'avalait entièrement — une étape de plusieurs minutes n'affichait alors
# rien, alors que tout le mécanisme de diffusion existe des deux côtés et n'attendait que ça.
result = subprocess.run(
    [sys.executable, convert_script, args.output,
     "--outfile", gguf_path, "--outtype", args.outtype],
    text=True
)
if result.returncode != 0:
    print(f"  ERREUR conversion GGUF : code {result.returncode} "
          f"(voir la sortie de conversion ci-dessus)")
    sys.exit(1)

print(f"  GGUF généré : {gguf_path}\n")

# ── Étape 3 : Enregistrement dans llama-server ────────────────
print("=== Étape 3 : Enregistrement du modèle ===")

gguf_abs = os.path.abspath(gguf_path)

print(f"\n  GGUF prêt : {gguf_abs}")
# Le systemPrompt d'enregistrement DOIT correspondre à la persona d'entraînement
# (fr.spectra.model.AssistantPersona.SYSTEM_PROMPT) pour ne pas dégrader le fine-tuning.
print("\n  Enregistrez le modèle via l'API Spectra :")
print(f"""
    curl -X POST http://localhost:8080/api/fine-tuning/models/register \\
      -H "Content-Type: application/json" \\
      -d '{{
        "name":         "{args.model_name}",
        "type":         "chat",
        "source":       "{gguf_abs}",
        "systemPrompt": "Tu es un assistant spécialisé dans l'exploitation autoroutière.",
        "activate":     true
      }}'
""")
print("  Ou placez le fichier GGUF dans le répertoire des modèles llama-server")
print("  et redémarrez le service de chat.")
print("\n  Pour interroger le modèle via Spectra :")
print(f"    curl -X POST http://localhost:8080/api/query \\")
print(f"      -H \"Content-Type: application/json\" \\")
print(f"      -d '{{\"question\": \"Quelle est la procédure en cas de panne sur voie rapide ?\"}}'")
print("\nExport terminé avec succès.")

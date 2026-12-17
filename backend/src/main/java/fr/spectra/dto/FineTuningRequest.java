package fr.spectra.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

public record FineTuningRequest(

        /**
         * Nom du modèle résultant (ex: "spectra-highway"). Doit commencer par un caractère
         * alphanumérique — cette valeur est passée en argument au sous-processus d'export GGUF,
         * et un « - » initial serait interprété comme une option (argument injection).
         */
        @NotBlank(message = "Le nom du modèle est obligatoire")
        @Pattern(regexp = "[A-Za-z0-9][\\w./@:-]*", message = "modelName contient des caractères non autorisés")
        String modelName,

        /**
         * Modèle de base à fine-tuner (défaut: depuis la config). Optionnel, mais s'il est fourni
         * il doit commencer par un caractère alphanumérique (même raison que modelName : il est
         * passé en argument au script d'entraînement / d'export).
         */
        @Pattern(regexp = "([A-Za-z0-9][\\w./@:-]*)?", message = "baseModel contient des caractères non autorisés")
        String baseModel,

        /** LoRA rank. */
        @Min(4) @Max(256)
        Integer loraRank,

        /**
         * LoRA alpha. Omis, il est <b>dérivé du rang</b> ({@code 2 × loraRank}) et non figé à une
         * constante : c'est le rapport {@code alpha / r} qui fixe l'amplitude effective de
         * l'adaptation. Un alpha constant faisait dériver ce rapport avec le rang (rang 8 →
         * échelle 16 au lieu de 2), ce qui rendait un entraînement « plus léger » nettement plus
         * agressif — l'inverse de l'intention. Le formulaire de l'UI n'envoie pas ce champ.
         */
        @Min(1) @Max(512)
        Integer loraAlpha,

        /** Nombre d'époques d'entraînement. */
        @Min(1) @Max(50)
        Integer epochs,

        /** Learning rate (strictement positif, ≤ 1.0). */
        @Positive(message = "learningRate doit être strictement positif")
        @DecimalMax(value = "1.0", message = "learningRate doit être ≤ 1.0")
        Double learningRate,

        /** Score de confiance minimum pour filtrer les paires du dataset (0..1). */
        @DecimalMin(value = "0.0", message = "minConfidence doit être ≥ 0")
        @DecimalMax(value = "1.0", message = "minConfidence doit être ≤ 1")
        Double minConfidence,

        /** Activer le packing de séquences pour l'entraînement. */
        Boolean packingEnabled,

        /** Activer l'entraînement DPO (Direct Preference Optimization). */
        Boolean dpoEnabled,

        /** Activer l'entraînement ORPO (SFT + préférence en une passe, sans modèle de référence). */
        Boolean orpoEnabled,

        /**
         * Après l'entraînement, fusionner l'adaptateur LoRA, convertir en GGUF (export_gguf.py)
         * et enregistrer le modèle pour le rendre déployable. Désactivé par défaut : l'étape est
         * lourde (téléchargement du modèle de base, fusion, conversion llama.cpp) et exige que le
         * poste dispose de la stack Python d'inférence.
         */
        Boolean exportGguf,

        /**
         * Fraction du dataset (0..0.5) tenue à l'écart de l'entraînement pour mesurer
         * l'{@code eval_loss} à chaque époque.
         *
         * <p>Sans elle, le seul indicateur remonté est la <i>training loss</i>, qui décroît par
         * construction : le sur-apprentissage — mode de défaillance le plus probable sur un
         * dataset synthétique de quelques centaines de paires entraîné sur plusieurs époques —
         * n'est tout simplement pas observable. Défaut 0.1 ; {@code 0} désactive l'évaluation.
         * Sans effet en DPO/ORPO, où le script n'évalue pas.</p>
         */
        @DecimalMin(value = "0.0", message = "valSplit doit être ≥ 0")
        @DecimalMax(value = "0.5", message = "valSplit doit être ≤ 0.5")
        Double valSplit,

        /**
         * Enchaîner une évaluation LLM-as-a-judge dès que le modèle est enregistré.
         *
         * <p>Sans elle, un entraînement se termine sur un « COMPLETED » qui ne dit rien de la
         * <i>qualité</i> obtenue : l'évaluation existait, mais il fallait la lancer à la main,
         * depuis un autre écran, en retapant le nom du modèle. Le chaînage donne un score sans
         * quitter la page — et remplit enfin {@code EvaluationReport.jobId}, jusqu'ici toujours
         * nul faute d'appelant.
         *
         * <p><b>Exige {@code exportGguf}</b> : un adaptateur LoRA seul n'est pas servable par
         * llm-chat. Évaluer sans lui aurait interrogé le modèle <i>actif</i> tout en attribuant
         * le score au nouveau — un chiffre faux, et présenté comme vrai.
         */
        Boolean autoEvaluate,

        /**
         * Niveau de quantification à l'export GGUF ({@code Q4_K_M}, {@code Q5_K_M}, {@code Q8_0}).
         * Défaut : {@code Q8_0}.
         */
        String ggufQuantization
) {
    /** Constructeur de compatibilité sans {@code ggufQuantization} (défaut {@code Q8_0}). */
    public FineTuningRequest(String modelName, String baseModel, Integer loraRank, Integer loraAlpha,
                             Integer epochs, Double learningRate, Double minConfidence,
                             Boolean packingEnabled, Boolean dpoEnabled, Boolean orpoEnabled,
                             Boolean exportGguf, Double valSplit, Boolean autoEvaluate) {
        this(modelName, baseModel, loraRank, loraAlpha, epochs, learningRate, minConfidence,
                packingEnabled, dpoEnabled, orpoEnabled, exportGguf, valSplit, autoEvaluate, null);
    }

    public FineTuningRequest {
        if (loraRank == null) loraRank = 64;
        // Dérivé du rang (et non constant) pour garder alpha/r = 2 quel que soit loraRank.
        // Borné à 512 pour rester dans le domaine validé par @Max (loraRank max = 256).
        if (loraAlpha == null) loraAlpha = Math.min(2 * loraRank, 512);
        if (epochs == null) epochs = 3;
        if (learningRate == null) learningRate = 2e-4;
        if (minConfidence == null) minConfidence = 0.8;
        if (packingEnabled == null) packingEnabled = false;
        if (dpoEnabled == null) dpoEnabled = false;
        if (orpoEnabled == null) orpoEnabled = false;
        if (exportGguf == null) exportGguf = false;
        if (valSplit == null) valSplit = 0.1;
        if (autoEvaluate == null) autoEvaluate = false;
        // DPO et ORPO sont mutuellement exclusifs : ORPO a priorité.
        if (orpoEnabled && dpoEnabled) dpoEnabled = false;
        ggufQuantization = GgufQuantization.fromStringOrDefault(ggufQuantization).name();
    }
}

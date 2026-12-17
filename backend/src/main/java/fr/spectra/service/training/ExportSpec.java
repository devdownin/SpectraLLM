package fr.spectra.service.training;

import fr.spectra.dto.GgufQuantization;

import java.nio.file.Path;

/**
 * Paramètres d'une fusion LoRA → GGUF.
 *
 * @param jobId        identifiant du job, pour la corrélation des logs et l'annulation
 * @param adapterPath  adaptateur LoRA produit par l'entraînement
 * @param outputDir    répertoire de sortie du modèle fusionné
 * @param modelName    nom du modèle enrichi
 * @param baseHfRepo   repo HuggingFace résolu — <b>doit être exactement</b> celui qui a entraîné
 *                     l'adaptateur, un LoRA n'étant fusionnable que sur sa base d'origine
 * @param quantization quantification GGUF cible ({@code Q4_K_M}, {@code Q5_K_M}, {@code Q8_0})
 */
public record ExportSpec(
        String jobId,
        Path adapterPath,
        Path outputDir,
        String modelName,
        String baseHfRepo,
        String quantization) {

    public ExportSpec {
        quantization = GgufQuantization.fromStringOrDefault(quantization).name();
    }

    /** Constructeur de compatibilité sans quantification explicite (défaut {@code Q8_0}). */
    public ExportSpec(String jobId, Path adapterPath, Path outputDir, String modelName, String baseHfRepo) {
        this(jobId, adapterPath, outputDir, modelName, baseHfRepo, GgufQuantization.Q8_0.name());
    }
}

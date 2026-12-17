package fr.spectra.dto;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Niveaux de quantification pris en charge à l'export GGUF, avec leur comparatif taille/qualité.
 *
 * <p>{@code Q8_0} reste le défaut historique (conversion directe par {@code convert_hf_to_gguf.py}).
 * {@code Q4_K_M} et {@code Q5_K_M} réduisent fortement l'empreinte disque et RAM au prix d'une
 * légère perte de perplexité (conversion FP16 suivie de {@code llama-quantize}).</p>
 */
public enum GgufQuantization {

    Q4_K_M(4.85, 0.57, 4.4, 96.5, false, "Équilibre recommandé pour postes CPU ou VRAM limitée"),
    Q5_K_M(5.69, 0.67, 5.1, 98.5, false, "Compromis taille / fidélité supérieur pour corpus techniques"),
    Q8_0(8.50, 1.00, 7.6, 99.9, true, "Qualité quasi-sans perte (défaut historique Spectra)");

    public record QuantizationOption(
            String id,
            double bitsPerWeight,
            double relativeSizeRatio,
            double estimatedSizeGb7B,
            double qualityRetentionPct,
            boolean defaultOption,
            String recommendedUse
    ) {}

    private final double bitsPerWeight;
    private final double relativeSizeRatio;
    private final double estimatedSizeGb7B;
    private final double qualityRetentionPct;
    private final boolean defaultOption;
    private final String recommendedUse;

    GgufQuantization(double bitsPerWeight,
                     double relativeSizeRatio,
                     double estimatedSizeGb7B,
                     double qualityRetentionPct,
                     boolean defaultOption,
                     String recommendedUse) {
        this.bitsPerWeight = bitsPerWeight;
        this.relativeSizeRatio = relativeSizeRatio;
        this.estimatedSizeGb7B = estimatedSizeGb7B;
        this.qualityRetentionPct = qualityRetentionPct;
        this.defaultOption = defaultOption;
        this.recommendedUse = recommendedUse;
    }

    public double bitsPerWeight() { return bitsPerWeight; }
    public double relativeSizeRatio() { return relativeSizeRatio; }
    public double estimatedSizeGb7B() { return estimatedSizeGb7B; }
    public double qualityRetentionPct() { return qualityRetentionPct; }
    public boolean defaultOption() { return defaultOption; }
    public String recommendedUse() { return recommendedUse; }

    public QuantizationOption toOption() {
        return new QuantizationOption(
                name(), bitsPerWeight, relativeSizeRatio, estimatedSizeGb7B,
                qualityRetentionPct, defaultOption, recommendedUse);
    }

    public static List<QuantizationOption> comparisonCatalog() {
        return Arrays.stream(values()).map(GgufQuantization::toOption).toList();
    }

    /**
     * Normalise un libellé de quantification ({@code Q4}, {@code Q4_K_M}, {@code Q5}, {@code Q5_K_M},
     * {@code Q8}, {@code Q8_0}, insensible à la casse). Retourne {@link #Q8_0} si vide.
     */
    public static GgufQuantization fromStringOrDefault(String raw) {
        if (raw == null || raw.isBlank()) {
            return Q8_0;
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        return switch (norm) {
            case "Q4", "Q4_K_M" -> Q4_K_M;
            case "Q5", "Q5_K_M" -> Q5_K_M;
            case "Q8", "Q8_0" -> Q8_0;
            default -> throw new IllegalArgumentException(
                    "Quantification GGUF non prise en charge : '" + raw
                            + "' (valeurs acceptées : Q4_K_M, Q5_K_M, Q8_0).");
        };
    }
}

package fr.spectra.cleaning;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

/**
 * Garde-fous qui interdisent {@code REMOVE_CANDIDATE} (L3-6), partagés par l'analyse, les corrections
 * (Lot 4) et la reprise des décisions (P2) : une correction ou une décision reprise ne doit jamais
 * rouvrir une suppression que l'analyse avait bloquée.
 *
 * <ul>
 *   <li>copie située dans un dossier OneDrive synchronisé avec la bibliothèque SharePoint de la référence ;</li>
 *   <li>fichier SharePoint portant une étiquette de rétention M365 (ou dont l'étiquette est illisible).</li>
 * </ul>
 *
 * Les liens physiques (même {@code file_key} que la référence) restent gérés par l'appelant.
 *
 * <p>Colonne {@code retention_label} : {@code NULL} = jamais vérifiée, chaîne vide = vérifiée sans
 * étiquette, autre valeur = étiquette (ou {@code UNREADABLE}). Une référence n'est pas vérifiée à
 * l'analyse : elle l'est ici, à la demande, si une correction en fait une copie.
 */
final class CleaningRemovalGuard {

    static final String REASON_HARD_LINK = "HARD_LINK";
    static final String REASON_SYNCED = "SYNCED_ONEDRIVE_LIBRARY";
    static final String REASON_RETENTION = "RETENTION_LABEL";

    private final Map<Long, CleaningScanFolderEntity> folderById;
    private final Set<String> syncedFolderPairs;
    private final SharePointCleaningSource sharePointSource;
    private final Map<Long, String> fetchedLabels = new LinkedHashMap<>();

    CleaningRemovalGuard(Map<Long, CleaningScanFolderEntity> folderById,
                         Set<String> syncedFolderPairs,
                         SharePointCleaningSource sharePointSource) {
        this.folderById = folderById;
        this.syncedFolderPairs = syncedFolderPairs != null ? syncedFolderPairs : Set.of();
        this.sharePointSource = sharePointSource;
    }

    static Set<String> syncedFolderPairs(List<CleaningDtos.DuplicateMountWarning> warnings) {
        if (warnings == null || warnings.isEmpty()) return Set.of();
        Set<String> pairs = new HashSet<>();
        for (CleaningDtos.DuplicateMountWarning w : warnings) {
            if (w.syncedSharePoint()) pairs.add(pairKey(w.folderAId(), w.folderBId()));
        }
        return pairs;
    }

    static String pairKey(long a, long b) {
        return Math.min(a, b) + ":" + Math.max(a, b);
    }

    static boolean hasLabel(String retentionLabel) {
        return retentionLabel != null && !retentionLabel.isBlank();
    }

    /**
     * Raison qui interdit de proposer la suppression de {@code copy} face à une référence située dans
     * {@code referenceFolderId}, ou {@code null} si la suppression peut être proposée.
     */
    String blockingReason(long referenceFolderId, long copyId, long copyFolderId,
                          String externalId, String retentionLabel) {
        if (syncedFolderPairs.contains(pairKey(referenceFolderId, copyFolderId))) return REASON_SYNCED;
        String label = resolveLabel(copyId, copyFolderId, externalId, retentionLabel);
        return hasLabel(label) ? REASON_RETENTION : null;
    }

    private String resolveLabel(long fileId, long folderId, String externalId, String retentionLabel) {
        if (retentionLabel != null) return retentionLabel;
        if (fetchedLabels.containsKey(fileId)) return fetchedLabels.get(fileId);
        CleaningScanFolderEntity folder = folderById.get(folderId);
        if (folder == null || folder.getSourceType() != CleaningModels.SourceType.SHAREPOINT) return null;
        if (externalId == null || !externalId.contains(":") || sharePointSource == null) {
            // Fichier SharePoint impossible à vérifier : on reste prudent.
            fetchedLabels.put(fileId, "UNREADABLE");
            return "UNREADABLE";
        }
        int sep = externalId.indexOf(':');
        String label = sharePointSource.fetchRetentionLabel(
                folder.getConnectionId(), externalId.substring(0, sep), externalId.substring(sep + 1));
        String stored = label != null ? label : "";
        fetchedLabels.put(fileId, stored);
        return stored;
    }

    /** Enregistre les étiquettes lues à la demande, pour ne pas interroger Graph deux fois. */
    void persistFetchedLabels(JdbcTemplate jdbcTemplate) {
        if (fetchedLabels.isEmpty()) return;
        List<Object[]> updates = new ArrayList<>(fetchedLabels.size());
        fetchedLabels.forEach((id, label) -> updates.add(new Object[]{label, id}));
        jdbcTemplate.batchUpdate("UPDATE cleaning_files SET retention_label = ? WHERE id = ?", updates);
        fetchedLabels.clear();
    }
}

package fr.spectra.persistence;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

public interface IngestedFileRepository
        extends JpaRepository<IngestedFileEntity, String>,
                JpaSpecificationExecutor<IngestedFileEntity> {

    List<IngestedFileEntity> findAllByOrderByIngestedAtDesc();

    List<IngestedFileEntity> findByLifecycleOrderByIngestedAtDesc(IngestedFileEntity.Lifecycle lifecycle);

    /** Filtre lifecycle + date côté SQL (politique de rétention) — évite de tout charger en mémoire. */
    List<IngestedFileEntity> findByLifecycleAndIngestedAtBefore(
            IngestedFileEntity.Lifecycle lifecycle, java.time.Instant cutoff);

    /**
     * Candidats à la purge de rétention : documents ARCHIVED depuis plus longtemps que le
     * cutoff, sur la base de la date d'archivage réelle. Les lignes historiques archivées
     * avant l'ajout de {@code archivedAt} (null) retombent sur {@code ingestedAt} — l'ancien
     * comportement — plutôt que de ne jamais être purgées.
     */
    @Query("""
            SELECT f FROM IngestedFileEntity f
            WHERE f.lifecycle = :lifecycle
              AND ((f.archivedAt IS NOT NULL AND f.archivedAt < :cutoff)
                   OR (f.archivedAt IS NULL AND f.ingestedAt < :cutoff))
            """)
    List<IngestedFileEntity> findArchivedBefore(IngestedFileEntity.Lifecycle lifecycle,
                                                java.time.Instant cutoff);

    List<IngestedFileEntity> findByCollectionNameOrderByIngestedAtDesc(String collectionName);

    Page<IngestedFileEntity> findByFileNameContainingIgnoreCase(String fileName, Pageable pageable);

    /** Documents portant exactement ce nom de fichier (suppression par nom de source). */
    List<IngestedFileEntity> findByFileName(String fileName);

    List<IngestedFileEntity> findByFileNameAndCollectionName(String fileName, String collectionName);

    List<IngestedFileEntity> findByDeletionPendingTrue();

    /** Signaux de classement seuls, pour aligner le magasin vectoriel sans charger les entités. */
    interface RankingRow {
        String getSha256();
        String getCollectionName();
        Boolean getCurrentVersion();
        IngestedFileEntity.ApprovalStatus getApprovalStatus();
        java.time.LocalDate getEffectiveDate();
    }

    @Query("SELECT f.sha256 AS sha256, f.collectionName AS collectionName, f.currentVersion AS currentVersion, "
            + "f.approvalStatus AS approvalStatus, f.effectiveDate AS effectiveDate FROM IngestedFileEntity f")
    List<RankingRow> findRankingRows();

    /** Collections ChromaDB référencées par la GED (réconciliation multi-collections). */
    @Query("SELECT DISTINCT f.collectionName FROM IngestedFileEntity f "
            + "WHERE f.collectionName IS NOT NULL AND f.collectionName <> ''")
    List<String> findDistinctCollectionNames();

    Page<IngestedFileEntity> findAll(
            org.springframework.data.jpa.domain.Specification<IngestedFileEntity> spec,
            Pageable pageable);

    // Stats : nombre de documents par lifecycle
    @Query("SELECT f.lifecycle, COUNT(f) FROM IngestedFileEntity f GROUP BY f.lifecycle")
    List<Object[]> countByLifecycle();

    // Stats : score qualité moyen
    @Query("SELECT AVG(f.qualityScore) FROM IngestedFileEntity f WHERE f.qualityScore IS NOT NULL")
    Double avgQualityScore();

    // Stats : total chunks
    @Query("SELECT SUM(f.chunksCreated) FROM IngestedFileEntity f")
    Long sumChunks();

    // Stats : distribution qualité — comptages par tranche, sans chargement en mémoire
    @Query("SELECT COUNT(f) FROM IngestedFileEntity f WHERE f.qualityScore IS NOT NULL AND f.qualityScore < 0.25")
    Long countQualityQ0();

    @Query("SELECT COUNT(f) FROM IngestedFileEntity f WHERE f.qualityScore IS NOT NULL AND f.qualityScore >= 0.25 AND f.qualityScore < 0.5")
    Long countQualityQ1();

    @Query("SELECT COUNT(f) FROM IngestedFileEntity f WHERE f.qualityScore IS NOT NULL AND f.qualityScore >= 0.5 AND f.qualityScore < 0.75")
    Long countQualityQ2();

    @Query("SELECT COUNT(f) FROM IngestedFileEntity f WHERE f.qualityScore IS NOT NULL AND f.qualityScore >= 0.75")
    Long countQualityQ3();

    // Stats : uniquement la colonne tags — évite de charger les entités complètes
    @Query("SELECT f.tags FROM IngestedFileEntity f WHERE f.tags IS NOT NULL AND f.tags <> '[]'")
    List<String> findAllTagsJson();

    // ── R8 — classification automatique ──────────────────────────────────────

    /** Stats : uniquement la colonne categories (même optimisation que pour les tags). */
    @Query("SELECT f.categories FROM IngestedFileEntity f "
            + "WHERE f.categories IS NOT NULL AND f.categories <> '[]'")
    List<String> findAllCategoriesJson();

    @Query("SELECT COUNT(f) FROM IngestedFileEntity f WHERE f.classifiedAt IS NOT NULL")
    long countClassified();

    /**
     * Documents jamais classifiés, les plus récents d'abord — file d'attente de la
     * classification par lot. Paginé : un corpus de plusieurs milliers de documents ne
     * doit pas être chargé d'un bloc pour alimenter un traitement séquentiel.
     */
    @Query("SELECT f FROM IngestedFileEntity f WHERE f.classifiedAt IS NULL "
            + "ORDER BY f.ingestedAt DESC")
    Page<IngestedFileEntity> findUnclassified(Pageable pageable);

    // ── P0-1 / L1-2 — Purge audit : vérification par lot des documents présents ──

    @Query("SELECT f.sha256 FROM IngestedFileEntity f WHERE f.sha256 IN :sha256s")
    java.util.Set<String> findExistingSha256In(
            @org.springframework.data.repository.query.Param("sha256s") java.util.Collection<String> sha256s);

    // ── P0-2 / L1-4 — Visibilité RAG/datasets : projections légères (1 requête par snapshot) ──

    @Query("SELECT f.sha256 FROM IngestedFileEntity f WHERE f.lifecycle = :lifecycle")
    java.util.Set<String> findSha256ByLifecycle(
            @org.springframework.data.repository.query.Param("lifecycle") IngestedFileEntity.Lifecycle lifecycle);

    @Query("SELECT f.sha256 FROM IngestedFileEntity f WHERE f.lifecycle = :lifecycle AND f.collectionName = :collectionName")
    java.util.Set<String> findSha256ByLifecycleAndCollectionName(
            @org.springframework.data.repository.query.Param("lifecycle") IngestedFileEntity.Lifecycle lifecycle,
            @org.springframework.data.repository.query.Param("collectionName") String collectionName);

    @Query("SELECT f.lifecycle FROM IngestedFileEntity f WHERE f.fileName = :fileName AND f.collectionName = :collectionName")
    List<IngestedFileEntity.Lifecycle> findLifecyclesByFileNameAndCollectionName(
            @org.springframework.data.repository.query.Param("fileName") String fileName,
            @org.springframework.data.repository.query.Param("collectionName") String collectionName);

    @Query("SELECT f.lifecycle FROM IngestedFileEntity f WHERE f.fileName = :fileName")
    List<IngestedFileEntity.Lifecycle> findLifecyclesByFileName(
            @org.springframework.data.repository.query.Param("fileName") String fileName);
}


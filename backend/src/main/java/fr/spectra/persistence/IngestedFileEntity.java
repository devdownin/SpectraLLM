package fr.spectra.persistence;

import jakarta.persistence.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "ingested_files", indexes = {
        @Index(name = "idx_ingested_files_lifecycle", columnList = "lifecycle"),
        @Index(name = "idx_ingested_files_ingested_at", columnList = "ingested_at"),
        @Index(name = "idx_ingested_files_collection", columnList = "collection_name"),
        @Index(name = "idx_ingested_files_classified", columnList = "classified_at")
})
public class IngestedFileEntity {

    /** Cycle de vie GED (R2) avec machine à états. */
    public enum Lifecycle {
        INGESTED, QUALIFIED, TRAINED, ARCHIVED;

        private static final java.util.Map<Lifecycle, java.util.Set<Lifecycle>> ALLOWED =
                java.util.Map.of(
                        INGESTED,  java.util.Set.of(QUALIFIED, ARCHIVED),
                        QUALIFIED, java.util.Set.of(TRAINED, INGESTED, ARCHIVED),
                        TRAINED,   java.util.Set.of(ARCHIVED, QUALIFIED),
                        ARCHIVED,  java.util.Set.of(INGESTED)
                );

        /**
         * Vérifie que la transition {@code this → target} est autorisée.
         * @throws IllegalStateException si la transition est invalide.
         */
        public void validateTransition(Lifecycle target) {
            if (!ALLOWED.get(this).contains(target)) {
                throw new IllegalStateException(
                        "Transition interdite : " + this.name() + " → " + target.name() +
                        ". Transitions autorisées depuis " + this.name() + " : " + ALLOWED.get(this));
            }
        }
    }

    @Id
    private String sha256;

    private String fileName;
    private String format;
    private Instant ingestedAt;
    private int chunksCreated;

    /** Les documents partiels restent relançables au lieu de bloquer la déduplication. */
    @Column(nullable = false, columnDefinition = "BOOLEAN DEFAULT TRUE")
    private boolean ingestionComplete = true;

    /** Tombstone durable : conservé jusqu'à confirmation du nettoyage de tous les index. */
    @Column(nullable = false, columnDefinition = "BOOLEAN DEFAULT FALSE")
    private boolean deletionPending;
    private String deletionActor;

    // R2 — cycle de vie
    @Enumerated(EnumType.STRING)
    private Lifecycle lifecycle = Lifecycle.INGESTED;

    // R4 — versioning
    private int version = 1;

    // R5 — tags thématiques
    @Convert(converter = StringListConverter.class)
    @Column(columnDefinition = "TEXT")
    private List<String> tags = new ArrayList<>();

    // R7 — score de qualité d'ingestion (0.0 – 1.0)
    private Double qualityScore;

    // R8 — classification automatique par le LLM
    /**
     * Catégories retenues, triées par confiance décroissante. Volontairement distinctes des
     * {@code tags} (saisis à la main) : on peut reclassifier tout le corpus sans écraser
     * l'annotation humaine, et l'écart entre les deux mesure la qualité du classifieur.
     */
    @Convert(converter = StringListConverter.class)
    @Column(columnDefinition = "TEXT")
    private List<String> categories = new ArrayList<>();

    /** Confiances par catégorie, JSON {@code {"procedures":0.87,…}} ; null tant que non classifié. */
    @Column(columnDefinition = "TEXT")
    private String categoryScores;

    /** Résumé d'une phrase produit par le classifieur, affiché dans la fiche document. */
    @Column(columnDefinition = "TEXT")
    private String classificationSummary;

    /** Date de la dernière classification réussie ; null = jamais classifié. */
    private Instant classifiedAt;

    /** Modèle ayant produit la classification — une reclassification après fine-tuning se trace. */
    private String classifierModel;

    // collection ChromaDB cible
    private String collectionName;

    /** Date du dernier passage en ARCHIVED (base de la purge de rétention) ; null hors archive. */
    private Instant archivedAt;

    /** Statut d'approbation, signal de classement ; null = non renseigné. */
    public enum ApprovalStatus { DRAFT, APPROVED }

    /**
     * Version en vigueur de sa famille : TRUE / FALSE, null = non renseigné. Posée par une décision
     * humaine (famille Désherber confirmée ou saisie GED), jamais déduite de la seule similarité.
     */
    private Boolean currentVersion;

    /** Famille de versions d'où vient {@link #currentVersion} (p. ex. « cleaning:scan:famille »). */
    private String versionFamily;

    /** Date d'effet du document, base du signal de fraîcheur ; null = non renseignée. */
    private java.time.LocalDate effectiveDate;

    @Enumerated(EnumType.STRING)
    @Column(length = 16)
    private ApprovalStatus approvalStatus;

    protected IngestedFileEntity() {}

    public IngestedFileEntity(String sha256, String fileName, String format,
                              Instant ingestedAt, int chunksCreated,
                              String collectionName, Double qualityScore) {
        this.sha256 = sha256;
        this.fileName = fileName;
        this.format = format;
        this.ingestedAt = ingestedAt;
        this.chunksCreated = chunksCreated;
        this.collectionName = collectionName;
        this.qualityScore = qualityScore;
        this.lifecycle = Lifecycle.INGESTED;
        this.version = 1;
        this.tags = new ArrayList<>();
    }

    /** Compatibilité ascendante : pas de collection ni de score. */
    public IngestedFileEntity(String sha256, String fileName, String format,
                              Instant ingestedAt, int chunksCreated) {
        this(sha256, fileName, format, ingestedAt, chunksCreated, null, null);
    }

    // ── Getters ───────────────────────────────────────────────────────────────

    public String getSha256()        { return sha256; }
    public String getFileName()      { return fileName; }
    public String getFormat()        { return format; }
    public Instant getIngestedAt()   { return ingestedAt; }
    public int getChunksCreated()    { return chunksCreated; }
    public Lifecycle getLifecycle()  { return lifecycle; }
    public int getVersion()          { return version; }
    public List<String> getTags()    { return tags; }
    public Double getQualityScore()  { return qualityScore; }
    public String getCollectionName(){ return collectionName; }
    public Instant getArchivedAt()   { return archivedAt; }
    public boolean isIngestionComplete() { return ingestionComplete; }
    public boolean isDeletionPending() { return deletionPending; }
    public String getDeletionActor() { return deletionActor; }

    public List<String> getCategories()       { return categories; }
    public String getCategoryScores()         { return categoryScores; }
    public String getClassificationSummary()  { return classificationSummary; }
    public Instant getClassifiedAt()          { return classifiedAt; }
    public String getClassifierModel()        { return classifierModel; }

    /** Le document porte-t-il une classification exploitable ? */
    public boolean isClassified() {
        return classifiedAt != null && categories != null && !categories.isEmpty();
    }

    // ── Mutators ──────────────────────────────────────────────────────────────

    public void setLifecycle(Lifecycle lifecycle) { this.lifecycle = lifecycle; }
    public void setIngestedAt(Instant ingestedAt)  { this.ingestedAt = ingestedAt; }
    public void setArchivedAt(Instant archivedAt)  { this.archivedAt = archivedAt; }
    public Boolean getCurrentVersion()                 { return currentVersion; }
    public void setCurrentVersion(Boolean currentVersion) { this.currentVersion = currentVersion; }
    public String getVersionFamily()                   { return versionFamily; }
    public void setVersionFamily(String versionFamily) { this.versionFamily = versionFamily; }
    public java.time.LocalDate getEffectiveDate()      { return effectiveDate; }
    public void setEffectiveDate(java.time.LocalDate effectiveDate) { this.effectiveDate = effectiveDate; }
    public ApprovalStatus getApprovalStatus()          { return approvalStatus; }
    public void setApprovalStatus(ApprovalStatus approvalStatus) { this.approvalStatus = approvalStatus; }
    public void setVersion(int version)           { this.version = version; }
    public void setTags(List<String> tags)        { this.tags = tags != null ? tags : new ArrayList<>(); }
    public void setQualityScore(Double score)     { this.qualityScore = score; }
    public void setCollectionName(String col)     { this.collectionName = col; }
    public void setChunksCreated(int chunks)      { this.chunksCreated = chunks; }
    public void setIngestionComplete(boolean complete) { this.ingestionComplete = complete; }
    public void setDeletionPending(boolean pending) { this.deletionPending = pending; }
    public void setDeletionActor(String actor) { this.deletionActor = actor; }

    public void setCategories(List<String> categories) {
        this.categories = categories != null ? categories : new ArrayList<>();
    }
    public void setCategoryScores(String categoryScores)     { this.categoryScores = categoryScores; }
    public void setClassificationSummary(String summary)     { this.classificationSummary = summary; }
    public void setClassifiedAt(Instant classifiedAt)        { this.classifiedAt = classifiedAt; }
    public void setClassifierModel(String classifierModel)   { this.classifierModel = classifierModel; }
}


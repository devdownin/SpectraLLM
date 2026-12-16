package fr.spectra.cleaning;

import jakarta.persistence.*;

/**
 * Relation de ressemblance entre deux fichiers d'une analyse (Lot 5 — §4.10).
 * Ne concerne jamais les copies exactes (déduites de sha256).
 */
@Entity
@Table(name = "cleaning_relations", indexes = {
        @Index(name = "idx_cleaning_relations_scan_type", columnList = "scan_id, relation_type, different_values, score, id"),
        @Index(name = "idx_cleaning_relations_scan_ref", columnList = "scan_id, reference_file_id"),
        @Index(name = "idx_cleaning_relations_scan_file", columnList = "scan_id, file_id")
})
public class CleaningRelationEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "scan_id", nullable = false, length = 64)
    private String scanId;

    @Column(name = "reference_file_id", nullable = false)
    private Long referenceFileId;

    @Column(name = "file_id", nullable = false)
    private Long fileId;

    @Enumerated(EnumType.STRING)
    @Column(name = "relation_type", nullable = false, length = 32)
    private CleaningModels.RelationType relationType;

    @Column(nullable = false)
    private double score;

    @Column(name = "different_values", nullable = false)
    private boolean differentValues;

    protected CleaningRelationEntity() {}

    public CleaningRelationEntity(String scanId, Long referenceFileId, Long fileId,
                                  CleaningModels.RelationType relationType, double score,
                                  boolean differentValues) {
        this.scanId = scanId;
        this.referenceFileId = referenceFileId;
        this.fileId = fileId;
        this.relationType = relationType;
        this.score = score;
        this.differentValues = differentValues;
    }

    public Long getId() { return id; }
    public String getScanId() { return scanId; }
    public Long getReferenceFileId() { return referenceFileId; }
    public Long getFileId() { return fileId; }
    public CleaningModels.RelationType getRelationType() { return relationType; }
    public double getScore() { return score; }
    public boolean isDifferentValues() { return differentValues; }
}

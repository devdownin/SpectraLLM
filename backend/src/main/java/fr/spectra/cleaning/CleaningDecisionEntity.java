package fr.spectra.cleaning;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * Décision humaine persistante conservée d'un scan à l'autre (P2 — §6).
 *
 * <p>Reprise au scan suivant si le chemin réel canonique et l'empreinte SHA-256
 * sont inchangés, même dans un autre groupe de dossiers. Sinon marquée à revoir.</p>
 */
@Entity
@Table(name = "cleaning_decisions", indexes = {
        @Index(name = "idx_cleaning_decisions_path", columnList = "real_path"),
        @Index(name = "idx_cleaning_decisions_sha", columnList = "sha256"),
        @Index(name = "idx_cleaning_decisions_type", columnList = "decision, decided_at")
})
public class CleaningDecisionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String sha256;

    @Column(name = "real_path", nullable = false, length = 4096)
    private String realPath;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private CleaningModels.HumanDecision decision;

    @Column(name = "target_sha256", length = 64)
    private String targetSha256;

    @Column(name = "target_real_path", length = 4096)
    private String targetRealPath;

    @Column(name = "family_label", length = 512)
    private String familyLabel;

    @Column(length = 500)
    private String reason;

    @Column(nullable = false, length = 128)
    private String actor = "api";

    @Column(name = "decided_at", nullable = false)
    private Instant decidedAt;

    @Column(name = "source_scan_id", length = 64)
    private String sourceScanId;

    protected CleaningDecisionEntity() {}

    public CleaningDecisionEntity(String sha256,
                                  String realPath,
                                  CleaningModels.HumanDecision decision,
                                  String targetSha256,
                                  String targetRealPath,
                                  String familyLabel,
                                  String reason,
                                  String actor,
                                  Instant decidedAt,
                                  String sourceScanId) {
        this.sha256 = sha256;
        this.realPath = realPath;
        this.decision = decision;
        this.targetSha256 = targetSha256;
        this.targetRealPath = targetRealPath;
        this.familyLabel = familyLabel;
        this.reason = reason;
        this.actor = (actor != null && !actor.isBlank()) ? actor.trim() : "api";
        this.decidedAt = decidedAt != null ? decidedAt : Instant.now();
        this.sourceScanId = sourceScanId;
    }

    public Long getId() { return id; }
    public String getSha256() { return sha256; }
    public void setSha256(String sha256) { this.sha256 = sha256; }
    public String getRealPath() { return realPath; }
    public void setRealPath(String realPath) { this.realPath = realPath; }
    public CleaningModels.HumanDecision getDecision() { return decision; }
    public void setDecision(CleaningModels.HumanDecision decision) { this.decision = decision; }
    public String getTargetSha256() { return targetSha256; }
    public void setTargetSha256(String targetSha256) { this.targetSha256 = targetSha256; }
    public String getTargetRealPath() { return targetRealPath; }
    public void setTargetRealPath(String targetRealPath) { this.targetRealPath = targetRealPath; }
    public String getFamilyLabel() { return familyLabel; }
    public void setFamilyLabel(String familyLabel) { this.familyLabel = familyLabel; }
    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }
    public String getActor() { return actor; }
    public void setActor(String actor) { this.actor = (actor != null && !actor.isBlank()) ? actor.trim() : "api"; }
    public Instant getDecidedAt() { return decidedAt; }
    public void setDecidedAt(Instant decidedAt) { this.decidedAt = decidedAt; }
    public String getSourceScanId() { return sourceScanId; }
    public void setSourceScanId(String sourceScanId) { this.sourceScanId = sourceScanId; }
}

package fr.spectra.cleaning;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "cleaning_scans")
public class CleaningScanEntity {

    @Id
    @Column(length = 64)
    private String id;

    @Column(length = 255)
    private String label;

    @Column(name = "config_json", columnDefinition = "TEXT")
    private String configJson;

    @Column(name = "algorithm_version", length = 64)
    private String algorithmVersion;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private CleaningModels.ScanStatus status;

    @Enumerated(EnumType.STRING)
    @Column(length = 32)
    private CleaningModels.ScanPhase phase;

    @Column(name = "files_seen", nullable = false)
    private long filesSeen;

    @Column(name = "files_failed", nullable = false)
    private long filesFailed;

    @Column(name = "bytes_seen", nullable = false)
    private long bytesSeen;

    @Column(name = "phase_done", nullable = false)
    private long phaseDone;

    @Column(name = "phase_total")
    private Long phaseTotal;

    @Column(name = "summary_json", columnDefinition = "TEXT")
    private String summaryJson;

    @Column(length = 1000)
    private String error;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    protected CleaningScanEntity() {}

    public CleaningScanEntity(String id, String label, String configJson, String algorithmVersion, Instant createdAt) {
        this.id = id;
        this.label = label;
        this.configJson = configJson;
        this.algorithmVersion = algorithmVersion;
        this.status = CleaningModels.ScanStatus.PENDING;
        this.createdAt = createdAt;
    }

    public String getId() { return id; }
    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }
    public String getConfigJson() { return configJson; }
    public void setConfigJson(String configJson) { this.configJson = configJson; }
    public String getAlgorithmVersion() { return algorithmVersion; }
    public CleaningModels.ScanStatus getStatus() { return status; }
    public void setStatus(CleaningModels.ScanStatus status) { this.status = status; }
    public CleaningModels.ScanPhase getPhase() { return phase; }
    public void setPhase(CleaningModels.ScanPhase phase) { this.phase = phase; }
    public long getFilesSeen() { return filesSeen; }
    public void setFilesSeen(long filesSeen) { this.filesSeen = filesSeen; }
    public long getFilesFailed() { return filesFailed; }
    public void setFilesFailed(long filesFailed) { this.filesFailed = filesFailed; }
    public long getBytesSeen() { return bytesSeen; }
    public void setBytesSeen(long bytesSeen) { this.bytesSeen = bytesSeen; }
    public long getPhaseDone() { return phaseDone; }
    public void setPhaseDone(long phaseDone) { this.phaseDone = phaseDone; }
    public Long getPhaseTotal() { return phaseTotal; }
    public void setPhaseTotal(Long phaseTotal) { this.phaseTotal = phaseTotal; }
    public String getSummaryJson() { return summaryJson; }
    public void setSummaryJson(String summaryJson) { this.summaryJson = summaryJson; }
    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getCompletedAt() { return completedAt; }
    public void setCompletedAt(Instant completedAt) { this.completedAt = completedAt; }
}

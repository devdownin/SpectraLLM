package fr.spectra.cleaning;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "cleaning_files", indexes = {
        @Index(name = "idx_cleaning_files_scan_sha", columnList = "scan_id, sha256"),
        @Index(name = "idx_cleaning_files_scan_text", columnList = "scan_id, text_hash"),
        @Index(name = "idx_cleaning_files_scan_sugg", columnList = "scan_id, suggestion"),
        @Index(name = "idx_cleaning_files_scan_folder", columnList = "scan_id, folder_id"),
        @Index(name = "idx_cleaning_files_scan_name", columnList = "scan_id, file_name_lower"),
        @Index(name = "idx_cleaning_files_scan_reclaim", columnList = "scan_id, reclaimable_bytes, id"),
        @Index(name = "idx_cleaning_files_realpath", columnList = "real_path")
})
public class CleaningFileEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "scan_id", nullable = false, length = 64)
    private String scanId;

    @Column(name = "folder_id", nullable = false)
    private Long folderId;

    @Column(name = "relative_path", nullable = false, length = 4096)
    private String relativePath;

    @Column(name = "real_path", length = 4096)
    private String realPath;

    @Column(name = "file_name_lower", length = 512)
    private String fileNameLower;

    @Column(name = "relative_path_lower", length = 4096)
    private String relativePathLower;

    @Column(length = 64)
    private String extension;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    @Column(name = "modified_at")
    private Instant modifiedAt;

    @Column(name = "file_key", length = 255)
    private String fileKey;

    @Column(length = 64)
    private String sha256;

    @Column(name = "text_hash", length = 64)
    private String textHash;

    @Column(name = "values_hash", length = 64)
    private String valuesHash;

    @Column(columnDefinition = "VARBINARY(512)")
    private byte[] minhash;

    @Enumerated(EnumType.STRING)
    @Column(length = 64)
    private CleaningModels.FileIssue issue;

    @Enumerated(EnumType.STRING)
    @Column(length = 32)
    private CleaningModels.Suggestion suggestion;

    @Column(length = 255)
    private String reason;

    @Column(name = "reference_file_id")
    private Long referenceFileId;

    @Enumerated(EnumType.STRING)
    @Column(name = "choice_source", length = 16)
    private CleaningModels.ChoiceSource choiceSource;

    @Column(name = "ged_known", nullable = false)
    private boolean gedKnown;

    @Column(name = "ged_lifecycle", length = 32)
    private String gedLifecycle;

    @Column(name = "group_size", nullable = false)
    private int groupSize;

    @Column(name = "reclaimable_bytes", nullable = false)
    private long reclaimableBytes;

    @Column(name = "name_key", length = 512)
    private String nameKey;

    @Column(name = "shingle_count")
    private Integer shingleCount;

    @Column(name = "version_signals_json", columnDefinition = "TEXT")
    private String versionSignalsJson;

    @Column(name = "external_id", length = 512)
    private String externalId;

    @Column(name = "quick_xor_hash", length = 64)
    private String quickXorHash;

    @Column(name = "office_content_hash", length = 64)
    private String officeContentHash;

    @Column(name = "web_url", length = 2048)
    private String webUrl;

    @Column(length = 255)
    private String etag;

    @Column(name = "retention_label", length = 255)
    private String retentionLabel;

    @Column(name = "native_version_count")
    private Integer nativeVersionCount;

    @Column(name = "native_versions_bytes")
    private Long nativeVersionsBytes;

    @Column(name = "decision_status", length = 32)
    private String decisionStatus;

    @Column(name = "decision_actor", length = 128)
    private String decisionActor;

    protected CleaningFileEntity() {}

    public Long getId() { return id; }
    public String getScanId() { return scanId; }
    public Long getFolderId() { return folderId; }
    public String getRelativePath() { return relativePath; }
    public String getRealPath() { return realPath; }
    public String getFileNameLower() { return fileNameLower; }
    public String getRelativePathLower() { return relativePathLower; }
    public String getExtension() { return extension; }
    public long getSizeBytes() { return sizeBytes; }
    public Instant getModifiedAt() { return modifiedAt; }
    public String getFileKey() { return fileKey; }
    public String getSha256() { return sha256; }
    public void setSha256(String sha256) { this.sha256 = sha256; }
    public String getTextHash() { return textHash; }
    public void setTextHash(String textHash) { this.textHash = textHash; }
    public String getValuesHash() { return valuesHash; }
    public void setValuesHash(String valuesHash) { this.valuesHash = valuesHash; }
    public byte[] getMinhash() { return minhash; }
    public void setMinhash(byte[] minhash) { this.minhash = minhash; }
    public CleaningModels.FileIssue getIssue() { return issue; }
    public void setIssue(CleaningModels.FileIssue issue) { this.issue = issue; }
    public CleaningModels.Suggestion getSuggestion() { return suggestion; }
    public void setSuggestion(CleaningModels.Suggestion suggestion) { this.suggestion = suggestion; }
    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }
    public Long getReferenceFileId() { return referenceFileId; }
    public void setReferenceFileId(Long referenceFileId) { this.referenceFileId = referenceFileId; }
    public CleaningModels.ChoiceSource getChoiceSource() { return choiceSource; }
    public void setChoiceSource(CleaningModels.ChoiceSource choiceSource) { this.choiceSource = choiceSource; }
    public boolean isGedKnown() { return gedKnown; }
    public void setGedKnown(boolean gedKnown) { this.gedKnown = gedKnown; }
    public String getGedLifecycle() { return gedLifecycle; }
    public void setGedLifecycle(String gedLifecycle) { this.gedLifecycle = gedLifecycle; }
    public int getGroupSize() { return groupSize; }
    public void setGroupSize(int groupSize) { this.groupSize = groupSize; }
    public long getReclaimableBytes() { return reclaimableBytes; }
    public void setReclaimableBytes(long reclaimableBytes) { this.reclaimableBytes = reclaimableBytes; }
    public String getNameKey() { return nameKey; }
    public void setNameKey(String nameKey) { this.nameKey = nameKey; }
    public Integer getShingleCount() { return shingleCount; }
    public void setShingleCount(Integer shingleCount) { this.shingleCount = shingleCount; }
    public String getVersionSignalsJson() { return versionSignalsJson; }
    public void setVersionSignalsJson(String versionSignalsJson) { this.versionSignalsJson = versionSignalsJson; }
    public String getExternalId() { return externalId; }
    public void setExternalId(String externalId) { this.externalId = externalId; }
    public String getQuickXorHash() { return quickXorHash; }
    public void setQuickXorHash(String quickXorHash) { this.quickXorHash = quickXorHash; }
    public String getOfficeContentHash() { return officeContentHash; }
    public void setOfficeContentHash(String officeContentHash) { this.officeContentHash = officeContentHash; }
    public String getWebUrl() { return webUrl; }
    public void setWebUrl(String webUrl) { this.webUrl = webUrl; }
    public String getEtag() { return etag; }
    public void setEtag(String etag) { this.etag = etag; }
    public String getRetentionLabel() { return retentionLabel; }
    public void setRetentionLabel(String retentionLabel) { this.retentionLabel = retentionLabel; }
    public Integer getNativeVersionCount() { return nativeVersionCount; }
    public void setNativeVersionCount(Integer nativeVersionCount) { this.nativeVersionCount = nativeVersionCount; }
    public Long getNativeVersionsBytes() { return nativeVersionsBytes; }
    public void setNativeVersionsBytes(Long nativeVersionsBytes) { this.nativeVersionsBytes = nativeVersionsBytes; }
    public String getDecisionStatus() { return decisionStatus; }
    public void setDecisionStatus(String decisionStatus) { this.decisionStatus = decisionStatus; }
    public String getDecisionActor() { return decisionActor; }
    public void setDecisionActor(String decisionActor) { this.decisionActor = decisionActor; }
}

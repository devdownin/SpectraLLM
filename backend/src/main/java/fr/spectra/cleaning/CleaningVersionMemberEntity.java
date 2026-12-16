package fr.spectra.cleaning;

import jakarta.persistence.*;

/**
 * Membre d'une famille de versions (Lot 6 — §4.15.5).
 */
@Entity
@Table(name = "cleaning_version_members", indexes = {
        @Index(name = "idx_cleaning_vm_family", columnList = "family_id, version_rank, id"),
        @Index(name = "idx_cleaning_vm_scan_file", columnList = "scan_id, file_id")
})
public class CleaningVersionMemberEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "family_id", nullable = false)
    private Long familyId;

    @Column(name = "scan_id", nullable = false, length = 64)
    private String scanId;

    @Column(name = "file_id", nullable = false)
    private Long fileId;

    @Column(name = "version_rank")
    private Integer versionRank;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private CleaningModels.VersionRole role;

    @Column(name = "evidence_json", columnDefinition = "TEXT")
    private String evidenceJson;

    @Enumerated(EnumType.STRING)
    @Column(name = "choice_source", nullable = false, length = 16)
    private CleaningModels.ChoiceSource choiceSource = CleaningModels.ChoiceSource.RULE;

    protected CleaningVersionMemberEntity() {}

    public CleaningVersionMemberEntity(Long familyId, String scanId, Long fileId,
                                       Integer versionRank, CleaningModels.VersionRole role,
                                       String evidenceJson, CleaningModels.ChoiceSource choiceSource) {
        this.familyId = familyId;
        this.scanId = scanId;
        this.fileId = fileId;
        this.versionRank = versionRank;
        this.role = role;
        this.evidenceJson = evidenceJson;
        this.choiceSource = choiceSource != null ? choiceSource : CleaningModels.ChoiceSource.RULE;
    }

    public Long getId() { return id; }
    public Long getFamilyId() { return familyId; }
    public String getScanId() { return scanId; }
    public Long getFileId() { return fileId; }
    public Integer getVersionRank() { return versionRank; }
    public void setVersionRank(Integer versionRank) { this.versionRank = versionRank; }
    public CleaningModels.VersionRole getRole() { return role; }
    public void setRole(CleaningModels.VersionRole role) { this.role = role; }
    public String getEvidenceJson() { return evidenceJson; }
    public void setEvidenceJson(String evidenceJson) { this.evidenceJson = evidenceJson; }
    public CleaningModels.ChoiceSource getChoiceSource() { return choiceSource; }
    public void setChoiceSource(CleaningModels.ChoiceSource choiceSource) { this.choiceSource = choiceSource; }
}

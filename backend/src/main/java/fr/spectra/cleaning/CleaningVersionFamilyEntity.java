package fr.spectra.cleaning;

import jakarta.persistence.*;

/**
 * Famille d'anciennes versions d'un même document (Lot 6 — §4.15.5).
 */
@Entity
@Table(name = "cleaning_version_families", indexes = {
        @Index(name = "idx_cleaning_vf_scan", columnList = "scan_id, has_ged_old, id")
})
public class CleaningVersionFamilyEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "scan_id", nullable = false, length = 64)
    private String scanId;

    @Column(nullable = false, length = 512)
    private String label;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private CleaningModels.FamilyMembership membership;

    @Enumerated(EnumType.STRING)
    @Column(name = "order_status", nullable = false, length = 32)
    private CleaningModels.OrderStatus orderStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "user_status", nullable = false, length = 32)
    private CleaningModels.FamilyUserStatus userStatus = CleaningModels.FamilyUserStatus.PENDING;

    @Column(name = "has_ged_old", nullable = false)
    private boolean hasGedOld;

    @Column(name = "ged_alert_priority", nullable = false)
    private boolean gedAlertPriority;

    @Column(name = "member_count", nullable = false)
    private int memberCount;

    @Column(name = "contradiction_note", length = 1000)
    private String contradictionNote;

    @Column(name = "proposed_new_current_file_id")
    private Long proposedNewCurrentFileId;

    protected CleaningVersionFamilyEntity() {}

    public CleaningVersionFamilyEntity(String scanId, String label,
                                       CleaningModels.FamilyMembership membership,
                                       CleaningModels.OrderStatus orderStatus,
                                       boolean hasGedOld, boolean gedAlertPriority,
                                       int memberCount, String contradictionNote) {
        this.scanId = scanId;
        this.label = label;
        this.membership = membership;
        this.orderStatus = orderStatus;
        this.userStatus = CleaningModels.FamilyUserStatus.PENDING;
        this.hasGedOld = hasGedOld;
        this.gedAlertPriority = gedAlertPriority;
        this.memberCount = memberCount;
        this.contradictionNote = contradictionNote;
    }

    public Long getId() { return id; }
    public String getScanId() { return scanId; }
    public String getLabel() { return label; }
    public CleaningModels.FamilyMembership getMembership() { return membership; }
    public CleaningModels.OrderStatus getOrderStatus() { return orderStatus; }
    public void setOrderStatus(CleaningModels.OrderStatus orderStatus) { this.orderStatus = orderStatus; }
    public CleaningModels.FamilyUserStatus getUserStatus() { return userStatus; }
    public void setUserStatus(CleaningModels.FamilyUserStatus userStatus) { this.userStatus = userStatus; }
    public boolean isHasGedOld() { return hasGedOld; }
    public void setHasGedOld(boolean hasGedOld) { this.hasGedOld = hasGedOld; }
    public boolean isGedAlertPriority() { return gedAlertPriority; }
    public void setGedAlertPriority(boolean gedAlertPriority) { this.gedAlertPriority = gedAlertPriority; }
    public int getMemberCount() { return memberCount; }
    public void setMemberCount(int memberCount) { this.memberCount = memberCount; }
    public String getContradictionNote() { return contradictionNote; }
    public void setContradictionNote(String contradictionNote) { this.contradictionNote = contradictionNote; }
    public Long getProposedNewCurrentFileId() { return proposedNewCurrentFileId; }
    public void setProposedNewCurrentFileId(Long proposedNewCurrentFileId) { this.proposedNewCurrentFileId = proposedNewCurrentFileId; }
}

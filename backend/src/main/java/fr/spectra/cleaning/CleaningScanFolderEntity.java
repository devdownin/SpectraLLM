package fr.spectra.cleaning;

import jakarta.persistence.*;

@Entity
@Table(name = "cleaning_scan_folders", indexes = {
        @Index(name = "idx_cleaning_folders_scan", columnList = "scan_id, position")
})
public class CleaningScanFolderEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "scan_id", nullable = false, length = 64)
    private String scanId;

    @Enumerated(EnumType.STRING)
    @Column(name = "source_type", nullable = false, length = 16)
    private CleaningModels.SourceType sourceType = CleaningModels.SourceType.LOCAL;

    @Column(name = "folder_path", nullable = false, length = 2048)
    private String folderPath;

    @Column(length = 255)
    private String label;

    @Column(nullable = false)
    private int position;

    @Column(name = "preferred_rank")
    private Integer preferredRank;

    @Enumerated(EnumType.STRING)
    @Column(length = 32)
    private CleaningModels.FolderStatus status = CleaningModels.FolderStatus.PENDING;

    @Column(length = 1000)
    private String error;

    @Column(name = "files_seen", nullable = false)
    private long filesSeen;

    @Column(name = "bytes_seen", nullable = false)
    private long bytesSeen;

    @Column(name = "connection_id", length = 128)
    private String connectionId;

    @Column(name = "drive_id", length = 255)
    private String driveId;

    @Column(name = "item_id", length = 255)
    private String itemId;

    @Column(name = "delta_token", columnDefinition = "TEXT")
    private String deltaToken;

    protected CleaningScanFolderEntity() {}

    public CleaningScanFolderEntity(String scanId, CleaningModels.SourceType sourceType,
                                    String folderPath, String label, int position, Integer preferredRank) {
        this.scanId = scanId;
        this.sourceType = sourceType != null ? sourceType : CleaningModels.SourceType.LOCAL;
        this.folderPath = folderPath;
        this.label = label;
        this.position = position;
        this.preferredRank = preferredRank;
        this.status = CleaningModels.FolderStatus.PENDING;
    }

    public Long getId() { return id; }
    public String getScanId() { return scanId; }
    public CleaningModels.SourceType getSourceType() { return sourceType; }
    public String getFolderPath() { return folderPath; }
    public String getLabel() { return label; }
    public int getPosition() { return position; }
    public Integer getPreferredRank() { return preferredRank; }
    public void setPreferredRank(Integer preferredRank) { this.preferredRank = preferredRank; }
    public CleaningModels.FolderStatus getStatus() { return status; }
    public void setStatus(CleaningModels.FolderStatus status) { this.status = status; }
    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
    public long getFilesSeen() { return filesSeen; }
    public void setFilesSeen(long filesSeen) { this.filesSeen = filesSeen; }
    public long getBytesSeen() { return bytesSeen; }
    public void setBytesSeen(long bytesSeen) { this.bytesSeen = bytesSeen; }
    public String getConnectionId() { return connectionId; }
    public void setConnectionId(String connectionId) { this.connectionId = connectionId; }
    public String getDriveId() { return driveId; }
    public void setDriveId(String driveId) { this.driveId = driveId; }
    public String getItemId() { return itemId; }
    public void setItemId(String itemId) { this.itemId = itemId; }
    public String getDeltaToken() { return deltaToken; }
    public void setDeltaToken(String deltaToken) { this.deltaToken = deltaToken; }
}

package fr.spectra.cleaning;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * DTOs d'entrée/sortie du module Désherber (Lot 2).
 */
public final class CleaningDtos {

    private CleaningDtos() {}

    public record FolderRequest(
            String source,
            String path,
            Integer preferredRank,
            String label,
            String connectionId,
            String driveId,
            String itemId,
            String siteUrl
    ) {
        public FolderRequest(String source, String path, Integer preferredRank, String label) {
            this(source, path, preferredRank, label, null, null, null, null);
        }
    }

    public record ScanRequest(
            String label,
            List<FolderRequest> folders,
            List<String> excludePatterns,
            Boolean nearCopies,
            Double similarityThreshold,
            Boolean fullRehash
    ) {}

    public record FolderOverlap(
            long folderAId,
            String folderALabel,
            long folderBId,
            String folderBLabel,
            long sharedGroups,
            long sharedCopies,
            long reclaimableBytes
    ) {}

    public record DuplicateMountWarning(
            long folderAId,
            String folderALabel,
            long folderBId,
            String folderBLabel,
            double overlapRatio,
            boolean syncedSharePoint
    ) {
        public DuplicateMountWarning(long folderAId, String folderALabel, long folderBId, String folderBLabel, double overlapRatio) {
            this(folderAId, folderALabel, folderBId, folderBLabel, overlapRatio, false);
        }
    }

    public record FolderSummary(
            long id,
            String sourceType,
            String label,
            int position,
            Integer preferredRank,
            String status,
            String error,
            long filesSeen,
            long bytesSeen,
            long removableCopies,
            long reclaimableBytes
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ScanSummary(
            long totalFiles,
            long totalBytes,
            long hashedFiles,
            long exactGroups,
            long exactCopiesRemovable,
            long reclaimableBytes,
            long reclaimableBytesLocal,
            long reclaimableBytesSharePoint,
            long acrossFolderGroups,
            long hardLinkFiles,
            long textComparedFiles,
            long sameTextGroups,
            long sameOfficeContentGroups,
            long nearCopyGroups,
            long differentValuesAlerts,
            long reviewCount,
            long versionFamiliesTotal,
            long versionFamiliesEstablished,
            long versionFamiliesProbable,
            long versionFamiliesUnknown,
            long versionFamiliesPending,
            long archiveCount,
            long archiveBytes,
            long oldVersionsInGed,
            long sharePointSkippedShortcuts,
            long sharePointSkippedOneNote,
            long sharePointBytesDownloaded,
            Map<String, Long> issueCounts,
            List<FolderSummary> folders,
            List<FolderOverlap> folderOverlaps,
            List<DuplicateMountWarning> duplicateMountWarnings,
            List<String> absorbedFolders,
            List<String> incompleteFolders,
            boolean maxFilesReached,
            long durationMs,
            String algorithmVersion
    ) {}

    public record FileItem(
            long id,
            long folderId,
            String folderLabel,
            String sourceType,
            String relativePath,
            String displayPath,
            long sizeBytes,
            Instant modifiedAt,
            String extension,
            String sha256,
            String issue,
            String suggestion,
            String reason,
            Long referenceFileId,
            String choiceSource,
            boolean gedKnown,
            String gedLifecycle,
            int groupSize,
            long reclaimableBytes,
            String externalId,
            String webUrl,
            String retentionLabel,
            Integer nativeVersionCount
    ) {
        public FileItem(long id, long folderId, String folderLabel, String sourceType, String relativePath,
                        String displayPath, long sizeBytes, Instant modifiedAt, String extension, String sha256,
                        String issue, String suggestion, String reason, Long referenceFileId, String choiceSource,
                        boolean gedKnown, String gedLifecycle, int groupSize, long reclaimableBytes) {
            this(id, folderId, folderLabel, sourceType, relativePath, displayPath, sizeBytes, modifiedAt,
                    extension, sha256, issue, suggestion, reason, referenceFileId, choiceSource,
                    gedKnown, gedLifecycle, groupSize, reclaimableBytes, null, null, null, null);
        }
    }

    public record ExactGroupItem(
            String sha256,
            FileItem referenceFile,
            int fileCount,
            int distinctPhysicalCount,
            long reclaimableBytes,
            boolean acrossFolders,
            List<FileItem> sampleCopies,
            int remainingCount
    ) {}

    public record CursorPage<T>(
            List<T> items,
            String nextCursor,
            String previousCursor,
            long total
    ) {}

    // ── Lot 4: Corrections, bulk actions & atomic undo ───────────────────────

    public record GroupPatchRequest(
            String action,
            Long referenceFileId
    ) {}

    public record PreferredFoldersRequest(
            List<Long> preferredFolderIds
    ) {}

    public record BulkCriteria(
            Long folderId,
            Boolean across,
            String q,
            List<String> sha256s
    ) {}

    public record BulkActionRequest(
            String action,
            Long preferredFolderId,
            BulkCriteria criteria,
            List<String> excludeSha256s,
            Long expectedCount
    ) {}

    public record CorrectionResult(
            String scanId,
            long affectedGroups,
            long reclaimableBytes,
            long exactCopiesRemovable,
            String undoToken
    ) {}

    public record BulkJobStatus(
            String jobId,
            String scanId,
            String action,
            String status,
            long processed,
            long total,
            String undoToken,
            long reclaimableBytes,
            long exactCopiesRemovable,
            String error
    ) {}

    // ── Lot 5: SAME_TEXT & NEAR_COPY relations ───────────────────────────────

    public record RelationMemberItem(
            FileItem file,
            String relationType,
            double score,
            boolean differentValues
    ) {}

    public record RelationGroupItem(
            long referenceFileId,
            String relationType,
            FileItem referenceFile,
            boolean hasDifferentValues,
            double maxScore,
            List<RelationMemberItem> members
    ) {}

    // ── Lot 6: Version families & Archive synthesis ──────────────────────────

    public record VersionMemberDto(
            long id,
            FileItem file,
            Integer versionRank,
            String role,
            String evidence,
            String choiceSource,
            boolean gedActive,
            List<String> companionFormats
    ) {}

    public record VersionFamilyDto(
            long id,
            String label,
            String membership,
            String orderStatus,
            String userStatus,
            boolean hasGedOld,
            boolean gedAlertPriority,
            int memberCount,
            String contradictionNote,
            List<VersionMemberDto> members
    ) {}

    public record FamilyPatchRequest(
            String action, // CONFIRM, REJECT, SET_CURRENT, REORDER, REMOVE_MEMBER
            Long currentFileId,
            List<Long> orderedFileIds,
            Long fileId
    ) {}

    public record BatchConfirmResult(
            long confirmedFamilies,
            long archivedFiles,
            long archiveCount,
            long archiveBytes
    ) {}

    public record ArchiveFileItem(
            FileItem file,
            String origin, // VERSION_FAMILY, MANUAL
            Long familyId,
            String currentVersionName,
            String currentVersionDisplayPath,
            boolean gedActive
    ) {}

    public record ArchiveListResponse(
            long totalCount,
            long totalBytes,
            long displayedCount,
            long pendingFamiliesCount,
            List<ArchiveFileItem> items,
            String nextCursor
    ) {}
}

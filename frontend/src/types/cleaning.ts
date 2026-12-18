export interface CleaningRootInfo {
  id: string;
  label: string;
  displayPath: string | null;
  hasDisplayPath: boolean;
  available: boolean;
}

export interface CleaningCapabilities {
  enabled: boolean;
  activeScanId: string | null;
  roots: CleaningRootInfo[];
  limits: {
    maxFolders: number;
    maxFiles: number;
    concurrency: number;
    maxSubfoldersPerLevel: number;
    asyncExportThreshold: number;
    similarityThreshold?: number;
  };
  sources: {
    local: { enabled: boolean; available: boolean };
    sharepoint: {
      enabled: boolean;
      configured: boolean;
      connections?: Array<{ id: string; label: string; sites: Array<{ url: string; label: string }> }>;
    };
  };
  p2Enabled?: boolean;
  llmAssist?: {
    enabled: boolean;
    available: boolean;
    model: string;
    promptVersion: string;
  };
}

export interface CleaningFolderEntry {
  path: string;
  name: string;
  label: string;
  hasChildren: boolean;
}

export interface CleaningFolderListResult {
  folders: CleaningFolderEntry[];
  truncated: boolean;
  totalDirectChildren: number;
}

export interface CleaningFolderSummary {
  id: number;
  sourceType: string;
  label: string;
  position: number;
  preferredRank: number | null;
  status: string;
  error: string | null;
  filesSeen: number;
  bytesSeen: number;
  removableCopies?: number;
  reclaimableBytes?: number;
  /** Aucun display-path : les emplacements affichés sont ceux du serveur. */
  serverPathsOnly?: boolean;
}

export interface CleaningFolderOverlap {
  folderAId: number;
  folderALabel: string;
  folderBId: number;
  folderBLabel: string;
  sharedGroups: number;
  sharedCopies: number;
  reclaimableBytes: number;
}

export interface CleaningDuplicateMountWarning {
  folderAId: number;
  folderALabel: string;
  folderBId: number;
  folderBLabel: string;
  overlapRatio: number;
  syncedSharePoint?: boolean;
}

export interface CleaningScanSummary {
  totalFiles: number;
  totalBytes: number;
  hashedFiles: number;
  exactGroups: number;
  exactCopiesRemovable: number;
  reclaimableBytes: number;
  reclaimableBytesLocal?: number;
  reclaimableBytesSharePoint?: number;
  acrossFolderGroups: number;
  hardLinkFiles: number;
  textComparedFiles?: number;
  sameTextGroups?: number;
  sameOfficeContentGroups?: number;
  nearCopyGroups?: number;
  differentValuesAlerts?: number;
  reviewCount?: number;
  versionFamiliesTotal?: number;
  versionFamiliesEstablished?: number;
  versionFamiliesProbable?: number;
  versionFamiliesUnknown?: number;
  versionFamiliesPending?: number;
  archiveCount?: number;
  archiveBytes?: number;
  oldVersionsInGed?: number;
  sharePointSkippedShortcuts?: number;
  sharePointSkippedOneNote?: number;
  sharePointBytesDownloaded?: number;
  sharePointVersionedFiles?: number;
  sharePointOldVersionsBytes?: number;
  sharePointVersionAlerts?: number;
  issueCounts: Record<string, number>;
  folders: CleaningFolderSummary[];
  folderOverlaps: CleaningFolderOverlap[];
  duplicateMountWarnings: CleaningDuplicateMountWarning[];
  absorbedFolders: string[];
  incompleteFolders: string[];
  maxFilesReached: boolean;
  durationMs: number;
  algorithmVersion: string;
  decisionsCarriedOver?: number;
  decisionsNeedingReview?: number;
  validatedFiles?: number;
}

export type CleaningScanStatus =
  | 'PENDING'
  | 'RUNNING'
  | 'COMPLETED'
  | 'PARTIAL'
  | 'FAILED'
  | 'CANCELLED'
  | 'INTERRUPTED';

export type CleaningScanPhase = 'INVENTORY' | 'HASHING' | 'TEXT' | 'VERSIONS' | 'PLANNING' | null;

export interface CleaningScan {
  id: string;
  label: string | null;
  status: CleaningScanStatus;
  phase: CleaningScanPhase;
  filesSeen: number;
  filesFailed: number;
  bytesSeen: number;
  phaseDone: number;
  phaseTotal: number | null;
  algorithmVersion: string | null;
  error: string | null;
  createdAt: string;
  completedAt: string | null;
  summary?: CleaningScanSummary | null;
  configJson?: string | null;
  folders?: CleaningFolderSummary[];
  absorbedFolders?: string[];
}

export interface CleaningFileItem {
  id: number;
  folderId: number;
  folderLabel: string;
  sourceType: string;
  relativePath: string;
  displayPath: string;
  sizeBytes: number;
  modifiedAt: string | null;
  extension: string | null;
  sha256: string | null;
  issue: string | null;
  suggestion: string | null;
  reason: string | null;
  referenceFileId: number | null;
  choiceSource: string | null;
  gedKnown: boolean;
  gedLifecycle: string | null;
  groupSize: number;
  reclaimableBytes: number;
  externalId?: string | null;
  webUrl?: string | null;
  retentionLabel?: string | null;
  nativeVersionCount?: number | null;
  nativeVersionsBytes?: number | null;
  nativeVersionAlert?: boolean;
  decisionStatus?: 'CARRIED_OVER' | 'NEEDS_REVIEW' | 'VALIDATED' | null;
  decisionActor?: string | null;
}

export interface CleaningExactGroup {
  sha256: string;
  referenceFile: CleaningFileItem;
  fileCount: number;
  distinctPhysicalCount: number;
  reclaimableBytes: number;
  acrossFolders: boolean;
  sampleCopies: CleaningFileItem[];
  remainingCount: number;
}

export interface CleaningCursorPage<T> {
  items: T[];
  nextCursor: string | null;
  previousCursor: string | null;
  total: number;
}

export interface CleaningExportJob {
  jobId: string;
  scanId: string;
  format: string;
  scope: string;
  status: 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED';
  processedRows: number;
  totalRows: number;
  fileName: string;
  error: string | null;
}

export interface CleaningCorrectionResult {
  scanId: string;
  affectedGroups: number;
  reclaimableBytes: number;
  exactCopiesRemovable: number;
  undoToken: string | null;
}

export interface CleaningBulkJobStatus {
  jobId: string;
  scanId: string;
  action: string;
  status: 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED';
  processed: number;
  total: number;
  undoToken: string | null;
  reclaimableBytes: number;
  exactCopiesRemovable: number;
  error: string | null;
}

export interface CleaningRelationMember {
  file: CleaningFileItem;
  relationType: 'SAME_TEXT' | 'SAME_OFFICE_CONTENT' | 'NEAR_COPY';
  score: number;
  differentValues: boolean;
}

export interface CleaningRelationGroup {
  referenceFileId: number;
  relationType: 'SAME_TEXT' | 'SAME_OFFICE_CONTENT' | 'NEAR_COPY';
  referenceFile: CleaningFileItem;
  hasDifferentValues: boolean;
  maxScore: number;
  members: CleaningRelationMember[];
}

export interface CleaningVersionMember {
  id: number;
  file: CleaningFileItem;
  versionRank: number | null;
  role: 'CURRENT' | 'OLD' | 'UNORDERED';
  evidence: string | null;
  choiceSource: 'RULE' | 'USER';
  gedActive: boolean;
  companionFormats: string[];
}

export interface CleaningVersionFamily {
  id: number;
  label: string;
  membership: 'CONFIRMED_BY_RULE' | 'POSSIBLE';
  orderStatus: 'ESTABLISHED' | 'PROBABLE' | 'UNKNOWN';
  userStatus: 'PENDING' | 'CONFIRMED' | 'REJECTED';
  hasGedOld: boolean;
  gedAlertPriority: boolean;
  memberCount: number;
  contradictionNote: string | null;
  members: CleaningVersionMember[];
  proposedNewCurrentFileId?: number | null;
}

export interface CleaningArchiveItem {
  file: CleaningFileItem;
  origin: 'VERSION_FAMILY' | 'MANUAL';
  familyId: number | null;
  currentVersionName: string | null;
  currentVersionDisplayPath: string | null;
  gedActive: boolean;
}

export interface CleaningArchiveFilter {
  folderId?: number;
  origin?: string;
  ged?: boolean;
  q?: string;
}

/** Soit des documents cochés ({@code fileIds}), soit tous ceux des critères ; alors {@code expectedCount} est requis. */
export interface CleaningArchiveBulkPayload extends CleaningArchiveFilter {
  action: 'ADD' | 'REMOVE';
  fileIds?: number[];
  olderThanYears?: number;
  expectedCount?: number;
}

export interface CleaningArchiveBulkResult {
  changed: number;
  skipped: number;
  archiveCount: number;
  archiveBytes: number;
}

export type CleaningArchiveImportStatus =
  | 'READY'
  | 'ARCHIVED'
  | 'ALREADY_ARCHIVED'
  | 'NOT_IN_GED'
  | 'COPY_PENDING'
  | 'INVALID_DATE'
  | 'NO_FINGERPRINT'
  | 'FAILED';

export interface CleaningArchiveImportResult {
  applied: boolean;
  filledRows: number;
  counts: Partial<Record<CleaningArchiveImportStatus, number>>;
  rows: Array<{
    row: number;
    fileName: string;
    location: string;
    archivedOn: string;
    newLocation: string;
    status: CleaningArchiveImportStatus;
    detail: string | null;
  }>;
  truncated: boolean;
}

export interface CleaningArchiveResponse {
  totalCount: number;
  totalBytes: number;
  displayedCount: number;
  pendingFamiliesCount: number;
  items: CleaningArchiveItem[];
  nextCursor: string | null;
}

export interface CleaningDecisionItem {
  id: number;
  sha256: string;
  realPath: string;
  decision: 'KEEP' | 'REMOVE_PLANNED' | 'IGNORE_GROUP' | 'VERSION_OF' | 'NOT_A_VERSION';
  targetSha256: string | null;
  targetRealPath: string | null;
  familyLabel: string | null;
  reason: string | null;
  actor: string;
  decidedAt: string;
  sourceScanId: string | null;
}

export interface CleaningDiffHunk {
  type: 'EQUAL' | 'INSERT' | 'DELETE' | 'REPLACE';
  leftStartLine: number;
  rightStartLine: number;
  leftLines: string[];
  rightLines: string[];
}

export interface CleaningTextCompare {
  leftFile: CleaningFileItem;
  rightFile: CleaningFileItem;
  leftChangedSinceScan: boolean;
  rightChangedSinceScan: boolean;
  hunks: CleaningDiffHunk[];
  addedBlocks: number;
  removedBlocks: number;
  changedBlocks: number;
  equalLines: number;
  similarityEstimate: number;
  truncated: boolean;
  ephemeralNotice: string;
}

export interface CleaningLlmCitation {
  side: 'LEFT' | 'RIGHT';
  quote: string;
}

export interface CleaningLlmAssistResult {
  label: string;
  advisoryOnly: boolean;
  verdict: 'VERSION' | 'DOCUMENTS_DISTINCTS' | 'MISE_EN_FORME' | 'INDETERMINE';
  suggestedOrder: 'LEFT_NEWER' | 'RIGHT_NEWER' | 'UNKNOWN';
  explanation: string;
  citations: CleaningLlmCitation[];
  rejected: boolean;
  rejectionReason: string | null;
  fromCache: boolean;
  model: string;
  promptVersion: string;
}

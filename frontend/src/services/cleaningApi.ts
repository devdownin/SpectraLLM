import api from './api';
import type {
  CleaningArchiveBulkPayload,
  CleaningArchiveBulkResult,
  CleaningArchiveFilter,
  CleaningArchiveImportResult,
  CleaningArchiveResponse,
  CleaningBulkJobStatus,
  CleaningCapabilities,
  CleaningCorrectionResult,
  CleaningCursorPage,
  CleaningDecisionItem,
  CleaningExactGroup,
  CleaningExportJob,
  CleaningFileItem,
  CleaningFolderListResult,
  CleaningFolderOverlap,
  CleaningLlmAssistResult,
  CleaningRelationGroup,
  CleaningScan,
  CleaningTextCompare,
  CleaningVersionFamily,
} from '../types/cleaning';

export interface StartScanPayload {
  label?: string;
  folders: Array<{
    source: 'LOCAL' | 'SHAREPOINT';
    path?: string;
    preferredRank?: number | null;
    label?: string;
    connectionId?: string;
    driveId?: string;
    itemId?: string;
    siteUrl?: string;
  }>;
  excludePatterns?: string[];
  nearCopies?: boolean;
  similarityThreshold?: number;
  fullRehash?: boolean;
}

export const cleaningApi = {
  getCapabilities: () => api.get<CleaningCapabilities>('/ged/cleaning/capabilities'),
  listFolders: (params?: { source?: string; connectionId?: string; parent?: string; q?: string; limit?: number }) =>
    api.get<CleaningFolderListResult>('/ged/cleaning/folders', { params }),
  testSharePointConnection: (payload: { connectionId: string; siteUrl?: string }) =>
    api.post<{ status: string; message: string; siteId?: string | null; driveCount?: number }>('/ged/cleaning/sharepoint/test-connection', payload),
  startScan: (payload: StartScanPayload) => api.post<CleaningScan>('/ged/cleaning/scans', payload),
  listScans: (params?: { page?: number; size?: number }) =>
    api.get<{ content: CleaningScan[]; page: number; size: number; totalElements: number; totalPages: number }>(
      '/ged/cleaning/scans',
      { params },
    ),
  getScan: (id: string) => api.get<CleaningScan>(`/ged/cleaning/scans/${id}`),
  cancelScan: (id: string) => api.post(`/ged/cleaning/scans/${id}/cancel`),
  deleteScan: (id: string) => api.delete(`/ged/cleaning/scans/${id}`),
  listGroups: (
    scanId: string,
    params?: { type?: string; folderId?: number; across?: boolean; sort?: string; q?: string; cursor?: string; limit?: number },
  ) => api.get<CleaningCursorPage<CleaningExactGroup>>(`/ged/cleaning/scans/${scanId}/groups`, { params }),
  listRelationGroups: (
    scanId: string,
    params?: { type?: string; folderId?: number; across?: boolean; q?: string; cursor?: string; limit?: number },
  ) => api.get<CleaningCursorPage<CleaningRelationGroup>>(`/ged/cleaning/scans/${scanId}/groups`, { params }),
  listGroupFiles: (scanId: string, sha256: string, params?: { cursor?: string; limit?: number }) =>
    api.get<CleaningCursorPage<CleaningFileItem>>(`/ged/cleaning/scans/${scanId}/groups/${sha256}/files`, { params }),
  listFiles: (
    scanId: string,
    params?: { issue?: string; suggestion?: string; reason?: string; folderId?: number; q?: string; olderThanYears?: number; sort?: string; cursor?: string; limit?: number },
  ) => api.get<CleaningCursorPage<CleaningFileItem>>(`/ged/cleaning/scans/${scanId}/files`, { params }),
  getFolderOverlaps: (scanId: string) =>
    api.get<CleaningFolderOverlap[]>(`/ged/cleaning/scans/${scanId}/folder-overlaps`),
  exportUrl: (scanId: string, params: { format: string; scope: string; separator?: string }) => {
    const qs = new URLSearchParams({ format: params.format, scope: params.scope });
    if (params.separator) qs.set('separator', params.separator);
    return `/api/ged/cleaning/scans/${scanId}/export?${qs.toString()}`;
  },
  startExportJob: (scanId: string, params: { format: string; scope: string; separator?: string }) =>
    api.post<CleaningExportJob>(`/ged/cleaning/scans/${scanId}/export-jobs`, null, { params }),
  getExportJob: (jobId: string) => api.get<CleaningExportJob>(`/ged/cleaning/export-jobs/${jobId}`),
  downloadExportJobUrl: (jobId: string) => `/api/ged/cleaning/export-jobs/${jobId}/download`,

  // Lot 4: Corrections, bulk actions & atomic undo
  patchGroup: (scanId: string, sha256: string, payload: { action: 'SET_REFERENCE' | 'KEEP_ALL' | 'RESET_TO_RULE'; referenceFileId?: number }) =>
    api.patch<CleaningCorrectionResult>(`/ged/cleaning/scans/${scanId}/groups/${sha256}`, payload),
  updatePreferredFolders: (scanId: string, preferredFolderIds: number[]) =>
    api.put<CleaningCorrectionResult>(`/ged/cleaning/scans/${scanId}/preferred-folders`, { preferredFolderIds }),
  executeBulk: (scanId: string, payload: {
    action: 'KEEP_ALL' | 'RESET_TO_RULE' | 'PREFER_FOLDER';
    preferredFolderId?: number;
    criteria?: { folderId?: number; across?: boolean; q?: string; sha256s?: string[] };
    excludeSha256s?: string[];
    expectedCount?: number;
  }) => api.post<CleaningCorrectionResult | CleaningBulkJobStatus>(`/ged/cleaning/scans/${scanId}/bulk`, payload),
  getBulkJob: (jobId: string) => api.get<CleaningBulkJobStatus>(`/ged/cleaning/bulk-jobs/${jobId}`),
  undo: (scanId: string, undoToken: string) =>
    api.post<CleaningCorrectionResult>(`/ged/cleaning/scans/${scanId}/undo/${undoToken}`),

  // Lot 6: Version families, Archive synthesis & archive.xlsx
  listVersionFamilies: (
    scanId: string,
    params?: { order?: string; status?: string; folderId?: number; q?: string; cursor?: string; limit?: number },
  ) => api.get<CleaningCursorPage<CleaningVersionFamily>>(`/ged/cleaning/scans/${scanId}/version-families`, { params }),
  patchVersionFamily: (
    scanId: string,
    familyId: number,
    payload: { action: 'CONFIRM' | 'REJECT' | 'SET_CURRENT' | 'REORDER' | 'REMOVE_MEMBER'; currentFileId?: number; orderedFileIds?: number[]; fileId?: number },
  ) => api.patch<CleaningVersionFamily>(`/ged/cleaning/scans/${scanId}/version-families/${familyId}`, payload),
  applyFamilyToGed: (scanId: string, familyId: number) =>
    api.post<{ family: string; current: string[]; previous: string[]; notInGed: string[]; unordered: string[] }>(
      `/ged/cleaning/scans/${scanId}/version-families/${familyId}/apply-to-ged?actor=ui`,
    ),
  confirmEstablishedFamilies: (scanId: string) =>
    api.post<{ confirmedFamilies: number; archivedFiles: number; archiveCount: number; archiveBytes: number }>(
      `/ged/cleaning/scans/${scanId}/version-families/confirm`,
    ),
  listArchive: (
    scanId: string,
    params?: CleaningArchiveFilter & { sort?: string; dir?: 'asc' | 'desc'; cursor?: string; limit?: number },
  ) => api.get<CleaningArchiveResponse>(`/ged/cleaning/scans/${scanId}/archive`, { params }),
  addToArchive: (scanId: string, fileId: number) =>
    api.put<{ scanId: string; fileId: number; archiveCount: number; archiveBytes: number }>(
      `/ged/cleaning/scans/${scanId}/archive/${fileId}`,
    ),
  bulkArchive: (scanId: string, payload: CleaningArchiveBulkPayload) =>
    api.post<CleaningArchiveBulkResult>(`/ged/cleaning/scans/${scanId}/archive/bulk`, payload),
  importArchive: (file: File, apply: boolean) => {
    const formData = new FormData();
    formData.append('file', file);
    return api.post<CleaningArchiveImportResult>('/ged/cleaning/archive-import', formData, {
      params: { apply },
      headers: { 'Content-Type': 'multipart/form-data' },
    });
  },
  archiveXlsxUrl: (scanId: string, filter: CleaningArchiveFilter = {}) => {
    const query = new URLSearchParams();
    for (const [key, value] of Object.entries(filter)) {
      if (value !== undefined) query.set(key, String(value));
    }
    const suffix = query.size > 0 ? `?${query}` : '';
    return `/api/ged/cleaning/scans/${scanId}/archive.xlsx${suffix}`;
  },
  downloadBlob: async (url: string, fallbackFileName: string) => {
    const apiPath = url.startsWith('/api/') ? url.slice(4) : url;
    const response = await api.get<Blob>(apiPath, { responseType: 'blob' });
    const disposition = String(response.headers?.['content-disposition'] ?? '');
    const utf8Match = disposition.match(/filename\*=UTF-8''([^;]+)/i);
    const asciiMatch = disposition.match(/filename="?([^";]+)"?/i);
    const fileName = utf8Match
      ? decodeURIComponent(utf8Match[1])
      : asciiMatch?.[1] || fallbackFileName;
    const blobUrl = URL.createObjectURL(response.data);
    try {
      const a = document.createElement('a');
      a.href = blobUrl;
      a.download = fileName;
      document.body.appendChild(a);
      a.click();
      document.body.removeChild(a);
    } finally {
      URL.revokeObjectURL(blobUrl);
    }
  },

  // P2 (§6): Human decisions, on-demand text diff & optional LLM assist
  listDecisions: (params?: { decision?: string; q?: string; page?: number; size?: number }) =>
    api.get<{ content: CleaningDecisionItem[]; totalElements: number; actorNotice: string }>(
      '/ged/cleaning/decisions',
      { params },
    ),
  recordDecision: (
    scanId: string,
    payload: {
      fileId: number;
      decision: 'KEEP' | 'REMOVE_PLANNED' | 'IGNORE_GROUP' | 'VERSION_OF' | 'NOT_A_VERSION';
      targetFileId?: number;
      familyLabel?: string;
      reason?: string;
    },
    actor = 'api',
  ) => api.post<CleaningDecisionItem>(`/ged/cleaning/scans/${scanId}/decisions`, payload, { params: { actor } }),
  deleteDecision: (decisionId: number) => api.delete(`/ged/cleaning/decisions/${decisionId}`),
  compareFiles: (scanId: string, leftFileId: number, rightFileId: number) =>
    api.get<CleaningTextCompare>(`/ged/cleaning/scans/${scanId}/compare`, {
      params: { leftFileId, rightFileId },
    }),
  requestLlmAssist: (scanId: string, payload: { leftFileId: number; rightFileId: number; familyId?: number }) =>
    api.post<CleaningLlmAssistResult>(`/ged/cleaning/scans/${scanId}/llm-assist/pair`, payload),
};

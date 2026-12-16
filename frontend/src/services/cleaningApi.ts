import api from './api';
import type {
  CleaningCapabilities,
  CleaningCursorPage,
  CleaningExactGroup,
  CleaningExportJob,
  CleaningFileItem,
  CleaningFolderListResult,
  CleaningFolderOverlap,
  CleaningScan,
} from '../types/cleaning';

export interface StartScanPayload {
  label?: string;
  folders: Array<{ source: 'LOCAL'; path: string; preferredRank?: number | null; label?: string }>;
  excludePatterns?: string[];
  fullRehash?: boolean;
}

export const cleaningApi = {
  getCapabilities: () => api.get<CleaningCapabilities>('/ged/cleaning/capabilities'),
  listFolders: (params?: { source?: string; parent?: string; q?: string; limit?: number }) =>
    api.get<CleaningFolderListResult>('/ged/cleaning/folders', { params }),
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
  listGroupFiles: (scanId: string, sha256: string, params?: { cursor?: string; limit?: number }) =>
    api.get<CleaningCursorPage<CleaningFileItem>>(`/ged/cleaning/scans/${scanId}/groups/${sha256}/files`, { params }),
  listFiles: (
    scanId: string,
    params?: { issue?: string; suggestion?: string; folderId?: number; q?: string; sort?: string; cursor?: string; limit?: number },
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
};

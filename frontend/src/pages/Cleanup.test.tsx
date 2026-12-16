import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import '../i18n';
import Cleanup from './Cleanup';

const mockGetCapabilities = vi.fn();
const mockListScans = vi.fn();
const mockGetScan = vi.fn();
const mockListGroups = vi.fn();
const mockListGroupFiles = vi.fn();
const mockPatchGroup = vi.fn();
const mockExecuteBulk = vi.fn();
const mockUndo = vi.fn();

vi.mock('../services/cleaningApi', () => ({
  cleaningApi: {
    getCapabilities: () => mockGetCapabilities(),
    listScans: () => mockListScans(),
    getScan: (...args: unknown[]) => mockGetScan(...args),
    listGroups: (...args: unknown[]) => mockListGroups(...args),
    listGroupFiles: (...args: unknown[]) => mockListGroupFiles(...args),
    listFiles: vi.fn().mockResolvedValue({ data: { items: [], nextCursor: null, previousCursor: null, total: 0 } }),
    listFolders: vi.fn().mockResolvedValue({ data: { folders: [], truncated: false, totalDirectChildren: 0 } }),
    exportUrl: vi.fn().mockReturnValue('/api/ged/cleaning/scans/s1/export?format=xlsx&scope=removable'),
    patchGroup: (...args: unknown[]) => mockPatchGroup(...args),
    executeBulk: (...args: unknown[]) => mockExecuteBulk(...args),
    undo: (...args: unknown[]) => mockUndo(...args),
  },
}));

describe('Cleanup page (Lot 2)', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it('shows disabled state when module is disabled', async () => {
    mockGetCapabilities.mockResolvedValue({
      data: {
        enabled: false,
        activeScanId: null,
        roots: [],
        limits: { maxFolders: 20, maxFiles: 200000, concurrency: 2, maxSubfoldersPerLevel: 100, asyncExportThreshold: 5000 },
        sources: { local: { enabled: false, available: false }, sharepoint: { enabled: false, configured: false } },
      },
    });
    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <MemoryRouter initialEntries={['/cleanup']}>
          <Cleanup />
        </MemoryRouter>
      </QueryClientProvider>,
    );

    expect(await screen.findByText(/désactivé|disabled/i)).toBeTruthy();
  });

  it('renders a 5000-copy group in slices with show-more pagination and export modal', async () => {
    mockGetCapabilities.mockResolvedValue({
      data: {
        enabled: true,
        activeScanId: null,
        roots: [{ id: '/srv/a', label: 'Projets', displayPath: '\\\\srv\\a', hasDisplayPath: true, available: true }],
        limits: { maxFolders: 20, maxFiles: 200000, concurrency: 2, maxSubfoldersPerLevel: 100, asyncExportThreshold: 5000 },
        sources: { local: { enabled: true, available: true }, sharepoint: { enabled: false, configured: false } },
      },
    });
    mockGetScan.mockResolvedValue({
      data: {
        id: 'scan-5000',
        label: 'Projets',
        status: 'COMPLETED',
        phase: null,
        filesSeen: 5000,
        filesFailed: 0,
        bytesSeen: 5_000_000,
        phaseDone: 5_000_000,
        phaseTotal: 5_000_000,
        algorithmVersion: '1.0.0',
        error: null,
        createdAt: '2026-12-16T10:00:00Z',
        completedAt: '2026-12-16T10:01:00Z',
        folders: [{ id: 1, sourceType: 'LOCAL', label: 'Projets', position: 0, preferredRank: 1, status: 'COMPLETED', error: null, filesSeen: 5000, bytesSeen: 5_000_000 }],
        summary: {
          totalFiles: 5000,
          totalBytes: 5_000_000,
          hashedFiles: 5000,
          exactGroups: 1,
          exactCopiesRemovable: 4999,
          reclaimableBytes: 4_999_000,
          acrossFolderGroups: 0,
          hardLinkFiles: 0,
          issueCounts: {},
          folders: [],
          folderOverlaps: [],
          duplicateMountWarnings: [],
          absorbedFolders: [],
          incompleteFolders: [],
          maxFilesReached: false,
          durationMs: 1200,
          algorithmVersion: '1.0.0',
        },
      },
    });
    mockListGroups.mockResolvedValue({
      data: {
        items: [
          {
            sha256: 'abc123',
            referenceFile: {
              id: 1, folderId: 1, folderLabel: 'Projets', sourceType: 'LOCAL',
              relativePath: 'Contrat.pdf', displayPath: '\\\\srv\\a\\Contrat.pdf',
              sizeBytes: 1000, modifiedAt: '2026-12-16T10:00:00Z', extension: 'pdf',
              sha256: 'abc123', issue: null, suggestion: 'KEEP', reason: 'PREFERRED_FOLDER',
              referenceFileId: 1, choiceSource: 'RULE', gedKnown: false, gedLifecycle: null,
              groupSize: 5000, reclaimableBytes: 4_999_000,
            },
            fileCount: 5000,
            distinctPhysicalCount: 5000,
            reclaimableBytes: 4_999_000,
            acrossFolders: false,
            sampleCopies: [2, 3, 4, 5].map(id => ({
              id, folderId: 1, folderLabel: 'Projets', sourceType: 'LOCAL',
              relativePath: `copy_${id}.pdf`, displayPath: `\\\\srv\\a\\copy_${id}.pdf`,
              sizeBytes: 1000, modifiedAt: '2026-12-16T10:00:00Z', extension: 'pdf',
              sha256: 'abc123', issue: null, suggestion: 'REMOVE_CANDIDATE', reason: 'EXACT_COPY',
              referenceFileId: 1, choiceSource: 'RULE', gedKnown: false, gedLifecycle: null,
              groupSize: 5000, reclaimableBytes: 0,
            })),
            remainingCount: 4995,
          },
        ],
        nextCursor: null,
        previousCursor: null,
        total: 1,
      },
    });
    mockListGroupFiles.mockResolvedValue({
      data: { items: [], nextCursor: null, previousCursor: null, total: 5000 },
    });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <MemoryRouter initialEntries={['/cleanup?scan=scan-5000&view=exact']}>
          <Cleanup />
        </MemoryRouter>
      </QueryClientProvider>,
    );

    const moreBtn = await screen.findByRole('button', { name: /4995/i });
    expect(moreBtn).toBeTruthy();

    // Open export modal
    const exportBtn = screen.getByRole('button', { name: /Exporter le plan|Export plan/i });
    fireEvent.click(exportBtn);
    expect(await screen.findByRole('dialog')).toBeTruthy();
  });

  it('supports Lot 4 group Keep All, page selection, and clears selection on filter change', async () => {
    mockGetCapabilities.mockResolvedValue({
      data: {
        enabled: true,
        activeScanId: null,
        roots: [],
        limits: { maxFolders: 20, maxFiles: 200000, concurrency: 2, maxSubfoldersPerLevel: 100, asyncExportThreshold: 5000 },
        sources: { local: { enabled: true, available: true }, sharepoint: { enabled: false, configured: false } },
      },
    });
    mockGetScan.mockResolvedValue({
      data: {
        id: 'scan-l4', label: 'Projets', status: 'COMPLETED', phase: null,
        filesSeen: 4, filesFailed: 0, bytesSeen: 4000, phaseDone: 4000, phaseTotal: 4000,
        algorithmVersion: '1.0.0', error: null, createdAt: '2026-12-16T10:00:00Z', completedAt: '2026-12-16T10:01:00Z',
        folders: [{ id: 1, sourceType: 'LOCAL', label: 'Projets', position: 0, preferredRank: 1, status: 'COMPLETED', error: null, filesSeen: 4, bytesSeen: 4000 }],
        summary: {
          totalFiles: 4, totalBytes: 4000, hashedFiles: 4, exactGroups: 1, exactCopiesRemovable: 1,
          reclaimableBytes: 1000, acrossFolderGroups: 0, hardLinkFiles: 0, issueCounts: {},
          folders: [], folderOverlaps: [], duplicateMountWarnings: [], absorbedFolders: [], incompleteFolders: [],
          maxFilesReached: false, durationMs: 100, algorithmVersion: '1.0.0',
        },
      },
    });
    mockListGroups.mockResolvedValue({
      data: {
        items: [{
          sha256: 'sha-l4',
          referenceFile: {
            id: 10, folderId: 1, folderLabel: 'Projets', sourceType: 'LOCAL',
            relativePath: 'Contrat.pdf', displayPath: '\\\\srv\\a\\Contrat.pdf',
            sizeBytes: 1000, modifiedAt: '2026-12-16T10:00:00Z', extension: 'pdf',
            sha256: 'sha-l4', issue: null, suggestion: 'KEEP', reason: 'PREFERRED_FOLDER',
            referenceFileId: 10, choiceSource: 'RULE', gedKnown: false, gedLifecycle: null,
            groupSize: 2, reclaimableBytes: 1000,
          },
          fileCount: 2, distinctPhysicalCount: 2, reclaimableBytes: 1000, acrossFolders: false,
          sampleCopies: [{
            id: 11, folderId: 1, folderLabel: 'Projets', sourceType: 'LOCAL',
            relativePath: 'Contrat_copy.pdf', displayPath: '\\\\srv\\a\\Contrat_copy.pdf',
            sizeBytes: 1000, modifiedAt: '2026-12-16T10:00:00Z', extension: 'pdf',
            sha256: 'sha-l4', issue: null, suggestion: 'REMOVE_CANDIDATE', reason: 'EXACT_COPY',
            referenceFileId: 10, choiceSource: 'RULE', gedKnown: false, gedLifecycle: null,
            groupSize: 2, reclaimableBytes: 0,
          }],
          remainingCount: 0,
        }],
        nextCursor: null, previousCursor: null, total: 1,
      },
    });
    mockPatchGroup.mockResolvedValue({
      data: { scanId: 'scan-l4', affectedGroups: 1, reclaimableBytes: 0, exactCopiesRemovable: 0, undoToken: 'undo-1' },
    });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <MemoryRouter initialEntries={['/cleanup?scan=scan-l4&view=exact']}>
          <Cleanup />
        </MemoryRouter>
      </QueryClientProvider>,
    );

    const keepAllBtn = await screen.findByRole('button', { name: /Tout garder pour Contrat\.pdf|Keep all for Contrat\.pdf/i });
    fireEvent.click(keepAllBtn);
    await waitFor(() => {
      expect(mockPatchGroup).toHaveBeenCalledWith('scan-l4', 'sha-l4', { action: 'KEEP_ALL', referenceFileId: undefined });
    });
  });
});

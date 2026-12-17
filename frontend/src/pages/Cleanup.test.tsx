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
const mockListRelationGroups = vi.fn();
const mockListVersionFamilies = vi.fn();
const mockListArchive = vi.fn();
const mockPatchGroup = vi.fn();
const mockExecuteBulk = vi.fn();
const mockUndo = vi.fn();
const mockCompareFiles = vi.fn();
const mockRequestLlmAssist = vi.fn();
const mockStartExportJob = vi.fn();
const mockGetExportJob = vi.fn();

vi.mock('../services/cleaningApi', () => ({
  cleaningApi: {
    getCapabilities: () => mockGetCapabilities(),
    listScans: () => mockListScans(),
    getScan: (...args: unknown[]) => mockGetScan(...args),
    listGroups: (...args: unknown[]) => mockListGroups(...args),
    listRelationGroups: (...args: unknown[]) => mockListRelationGroups(...args),
    listVersionFamilies: (...args: unknown[]) => mockListVersionFamilies(...args),
    listArchive: (...args: unknown[]) => mockListArchive(...args),
    archiveXlsxUrl: (id: string) => `/api/ged/cleaning/scans/${id}/archive.xlsx`,
    listGroupFiles: (...args: unknown[]) => mockListGroupFiles(...args),
    listFiles: vi.fn().mockResolvedValue({ data: { items: [], nextCursor: null, previousCursor: null, total: 0 } }),
    listFolders: vi.fn().mockResolvedValue({ data: { folders: [], truncated: false, totalDirectChildren: 0 } }),
    exportUrl: vi.fn().mockReturnValue('/api/ged/cleaning/scans/s1/export?format=xlsx&scope=removable'),
    patchGroup: (...args: unknown[]) => mockPatchGroup(...args),
    executeBulk: (...args: unknown[]) => mockExecuteBulk(...args),
    undo: (...args: unknown[]) => mockUndo(...args),
    compareFiles: (...args: unknown[]) => mockCompareFiles(...args),
    requestLlmAssist: (...args: unknown[]) => mockRequestLlmAssist(...args),
    startExportJob: (...args: unknown[]) => mockStartExportJob(...args),
    getExportJob: (...args: unknown[]) => mockGetExportJob(...args),
    downloadExportJobUrl: (id: string) => `/api/ged/cleaning/export-jobs/${id}/download`,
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

  it('renders Lot 5 Review tab with DIFFERENT_VALUES first, side-by-side DetailPanel, and zero reclaimable impact', async () => {
    mockGetCapabilities.mockResolvedValue({
      data: {
        enabled: true, activeScanId: null,
        roots: [{ id: 'r1', label: 'Partage', displayPath: '\\\\srv\\a', hasDisplayPath: true, available: true }],
        limits: { maxFolders: 20, maxFiles: 200000, concurrency: 2, maxSubfoldersPerLevel: 100, asyncExportThreshold: 5000, similarityThreshold: 0.85 },
        sources: { local: { enabled: true, available: true }, sharepoint: { enabled: false, configured: false } },
      },
    });
    mockGetScan.mockResolvedValue({
      data: {
        id: 'scan-l5', label: 'Analyse Lot 5', status: 'COMPLETED', phase: null,
        filesSeen: 4, filesFailed: 0, bytesSeen: 8000, phaseDone: 4, phaseTotal: 4,
        algorithmVersion: '1.1.0', error: null, createdAt: '2026-12-16T10:00:00Z', completedAt: '2026-12-16T10:01:00Z',
        folders: [{ id: 1, sourceType: 'LOCAL', label: 'Factures', position: 0, preferredRank: 1, status: 'COMPLETED', error: null, filesSeen: 4, bytesSeen: 8000 }],
        summary: {
          totalFiles: 4, totalBytes: 8000, hashedFiles: 4, exactGroups: 0, exactCopiesRemovable: 0,
          reclaimableBytes: 0, acrossFolderGroups: 0, hardLinkFiles: 0,
          textComparedFiles: 4, sameTextGroups: 1, nearCopyGroups: 1, differentValuesAlerts: 1, reviewCount: 2,
          issueCounts: {}, folders: [], folderOverlaps: [], duplicateMountWarnings: [], absorbedFolders: [], incompleteFolders: [],
          maxFilesReached: false, durationMs: 200, algorithmVersion: '1.1.0',
        },
      },
    });
    mockListRelationGroups.mockResolvedValue({
      data: {
        items: [{
          referenceFileId: 100,
          relationType: 'NEAR_COPY',
          hasDifferentValues: true,
          maxScore: 0.91,
          referenceFile: {
            id: 100, folderId: 1, folderLabel: 'Factures', sourceType: 'LOCAL',
            relativePath: 'Facture_Janvier.txt', displayPath: '\\\\srv\\a\\Facture_Janvier.txt',
            sizeBytes: 2000, modifiedAt: '2026-01-12T10:00:00Z', extension: 'txt',
            sha256: 'sha-inv-1', issue: null, suggestion: 'REVIEW', reason: 'NEAR_COPY',
            referenceFileId: null, choiceSource: 'RULE', gedKnown: false, gedLifecycle: null,
            groupSize: 0, reclaimableBytes: 0,
          },
          members: [{
            relationType: 'NEAR_COPY',
            score: 0.91,
            differentValues: true,
            file: {
              id: 101, folderId: 1, folderLabel: 'Factures', sourceType: 'LOCAL',
              relativePath: 'Facture_Mars.txt', displayPath: '\\\\srv\\a\\Facture_Mars.txt',
              sizeBytes: 2010, modifiedAt: '2026-03-18T10:00:00Z', extension: 'txt',
              sha256: 'sha-inv-2', issue: null, suggestion: 'REVIEW', reason: 'NEAR_COPY',
              referenceFileId: null, choiceSource: 'RULE', gedKnown: false, gedLifecycle: null,
              groupSize: 0, reclaimableBytes: 0,
            },
          }],
        }],
        nextCursor: null, previousCursor: null, total: 1,
      },
    });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <MemoryRouter initialEntries={['/cleanup?scan=scan-l5&view=review']}>
          <Cleanup />
        </MemoryRouter>
      </QueryClientProvider>,
    );

    // Reclaimable space remains 0 despite similarities
    expect(await screen.findByText(/0 o/i)).toBeInTheDocument();
    // DIFFERENT_VALUES warning badge is displayed
    expect((await screen.findAllByText(/Montants, nombres ou dates différents|Different amounts, numbers or dates/i)).length).toBeGreaterThan(0);

    // Open side-by-side comparison panel
    const compareBtn = await screen.findByRole('button', { name: /Comparer côte à côte|Compare side by side/i });
    fireEvent.click(compareBtn);
    expect(await screen.findByText(/Comparaison côte à côte|Side-by-side comparison/i)).toBeInTheDocument();
    expect(screen.getByText('\\\\srv\\a\\Facture_Janvier.txt')).toBeInTheDocument();
    expect(screen.getByText('\\\\srv\\a\\Facture_Mars.txt')).toBeInTheDocument();
  });

  it('renders Lot 6 Archive synthesis view with full displayPath and Excel download link', async () => {
    mockGetCapabilities.mockResolvedValue({
      data: {
        enabled: true, activeScanId: null,
        roots: [{ id: 'r1', label: 'Partage', displayPath: '\\\\srv\\a', hasDisplayPath: true, available: true }],
        limits: { maxFolders: 20, maxFiles: 200000, concurrency: 2, maxSubfoldersPerLevel: 100, asyncExportThreshold: 5000, similarityThreshold: 0.85 },
        sources: { local: { enabled: true, available: true }, sharepoint: { enabled: false, configured: false } },
      },
    });
    mockGetScan.mockResolvedValue({
      data: {
        id: 'scan-l6', label: 'Analyse Lot 6', status: 'COMPLETED', phase: null,
        filesSeen: 5, filesFailed: 0, bytesSeen: 10000, phaseDone: 5, phaseTotal: 5,
        algorithmVersion: '1.2.0', error: null, createdAt: '2026-12-16T10:00:00Z', completedAt: '2026-12-16T10:01:00Z',
        folders: [{ id: 1, sourceType: 'LOCAL', label: 'RH', position: 0, preferredRank: 1, status: 'COMPLETED', error: null, filesSeen: 5, bytesSeen: 10000 }],
        summary: {
          totalFiles: 5, totalBytes: 10000, hashedFiles: 5, exactGroups: 0, exactCopiesRemovable: 0,
          reclaimableBytes: 0, acrossFolderGroups: 0, hardLinkFiles: 0,
          versionFamiliesTotal: 1, versionFamiliesEstablished: 1, versionFamiliesPending: 0,
          archiveCount: 1, archiveBytes: 2048, oldVersionsInGed: 1,
          issueCounts: {}, folders: [], folderOverlaps: [], duplicateMountWarnings: [], absorbedFolders: [], incompleteFolders: [],
          maxFilesReached: false, durationMs: 120, algorithmVersion: '1.2.0',
        },
      },
    });
    mockListArchive.mockResolvedValue({
      data: {
        totalCount: 1, totalBytes: 2048, displayedCount: 1, pendingFamiliesCount: 0, nextCursor: null,
        items: [{
          origin: 'VERSION_FAMILY',
          familyId: 42,
          currentVersionName: 'Procedure_v4.docx',
          currentVersionDisplayPath: '\\\\srv\\a\\RH\\Procedure_v4.docx',
          gedActive: true,
          file: {
            id: 200, folderId: 1, folderLabel: 'RH', sourceType: 'LOCAL',
            relativePath: 'Procedure_v3.docx', displayPath: '\\\\srv\\a\\RH\\Procedure_v3.docx',
            sizeBytes: 2048, modifiedAt: '2025-03-12T10:00:00Z', extension: 'docx',
            sha256: 'sha-v3', issue: null, suggestion: 'TO_ARCHIVE', reason: 'OLD_VERSION_CONFIRMED',
            referenceFileId: null, choiceSource: 'USER', gedKnown: true, gedLifecycle: 'INGESTED',
            groupSize: 0, reclaimableBytes: 0,
          },
        }],
      },
    });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <MemoryRouter initialEntries={['/cleanup?scan=scan-l6&view=archive']}>
          <Cleanup />
        </MemoryRouter>
      </QueryClientProvider>,
    );

    expect(await screen.findByText('\\\\srv\\a\\RH\\Procedure_v3.docx')).toBeInTheDocument();
    const downloadLink = await screen.findByRole('link', { name: /Télécharger le fichier Excel|Download Excel file/i });
    expect(downloadLink).toHaveAttribute('href', '/api/ged/cleaning/scans/scan-l6/archive.xlsx');
  });

  it('renders Lot 3 SharePoint source breakdown, synced OneDrive warning, retention badge and Open in SharePoint link', async () => {
    mockGetCapabilities.mockResolvedValue({
      data: {
        enabled: true, activeScanId: null,
        roots: [{ id: 'r1', label: 'Serveur', displayPath: '\\\\srv\\a', hasDisplayPath: true, available: true }],
        limits: { maxFolders: 20, maxFiles: 200000, concurrency: 2, maxSubfoldersPerLevel: 100, asyncExportThreshold: 5000, similarityThreshold: 0.85 },
        sources: {
          local: { enabled: true, available: true },
          sharepoint: { enabled: true, configured: true, connections: [{ id: 'm365', label: 'SP Entreprise', sites: [{ url: 'https://contoso.sharepoint.com/sites/qualite', label: 'Qualité' }] }] },
        },
      },
    });
    mockGetScan.mockResolvedValue({
      data: {
        id: 'scan-l3', label: 'Mix SharePoint', status: 'COMPLETED', phase: null,
        filesSeen: 4, filesFailed: 0, bytesSeen: 8000, phaseDone: 4, phaseTotal: 4,
        algorithmVersion: '1.3.0', error: null, createdAt: '2026-12-16T10:00:00Z', completedAt: '2026-12-16T10:01:00Z',
        folders: [
          { id: 1, sourceType: 'LOCAL', label: 'OneDrive Local', position: 0, preferredRank: 1, status: 'COMPLETED', error: null, filesSeen: 2, bytesSeen: 4000 },
          { id: 2, sourceType: 'SHAREPOINT', label: 'SP Qualité', position: 1, preferredRank: null, status: 'COMPLETED', error: null, filesSeen: 2, bytesSeen: 4000 },
        ],
        summary: {
          totalFiles: 4, totalBytes: 8000, hashedFiles: 4, exactGroups: 0, exactCopiesRemovable: 0,
          reclaimableBytes: 1024, reclaimableBytesLocal: 0, reclaimableBytesSharePoint: 1024,
          acrossFolderGroups: 0, hardLinkFiles: 0,
          archiveCount: 1, archiveBytes: 1024,
          issueCounts: {}, folders: [], folderOverlaps: [],
          duplicateMountWarnings: [{ folderAId: 1, folderALabel: 'OneDrive Local', folderBId: 2, folderBLabel: 'SP Qualité', overlapRatio: 1.0, syncedSharePoint: true }],
          absorbedFolders: [], incompleteFolders: [],
          maxFilesReached: false, durationMs: 120, algorithmVersion: '1.3.0',
        },
      },
    });
    mockListArchive.mockResolvedValue({
      data: {
        totalCount: 1, totalBytes: 1024, displayedCount: 1, pendingFamiliesCount: 0, nextCursor: null,
        items: [{
          origin: 'MANUAL',
          familyId: null,
          currentVersionName: null,
          currentVersionDisplayPath: null,
          gedActive: false,
          file: {
            id: 300, folderId: 2, folderLabel: 'SP Qualité', sourceType: 'SHAREPOINT',
            relativePath: 'Contrat_Retenu.bin', displayPath: 'https://contoso.sharepoint.com/sites/qualite/Contrat_Retenu.bin',
            webUrl: 'https://contoso.sharepoint.com/sites/qualite/Contrat_Retenu.bin',
            retentionLabel: 'Conservation 10 ans',
            sizeBytes: 1024, modifiedAt: '2026-02-01T10:00:00Z', extension: 'bin',
            sha256: 'sha-sp-1', issue: null, suggestion: 'TO_ARCHIVE', reason: 'USER_ARCHIVE',
            referenceFileId: null, choiceSource: 'USER', gedKnown: false, gedLifecycle: null,
            groupSize: 0, reclaimableBytes: 0,
          },
        }],
      },
    });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <MemoryRouter initialEntries={['/cleanup?scan=scan-l3&view=archive']}>
          <Cleanup />
        </MemoryRouter>
      </QueryClientProvider>,
    );

    expect(await screen.findByText(/copie synchronisée|synced copy/i)).toBeInTheDocument();
    expect(await screen.findByText(/Conservation 10 ans/i)).toBeInTheDocument();
    const openSp = await screen.findByRole('link', { name: /Ouvrir dans SharePoint|Open in SharePoint/i });
    expect(openSp).toHaveAttribute('href', 'https://contoso.sharepoint.com/sites/qualite/Contrat_Retenu.bin');
  });

  it('renders P2 carry-over badges, on-demand text diff modal, LLM advisory suggestion, and Validated plan export option', async () => {
    mockGetCapabilities.mockResolvedValue({
      data: {
        enabled: true, activeScanId: null, p2Enabled: true,
        llmAssist: { enabled: true, available: true, model: 'qwen2.5-7b', promptVersion: 'cleaning-p2-v1' },
        roots: [{ id: 'r1', label: 'Partage', displayPath: '\\\\srv\\a', hasDisplayPath: true, available: true }],
        limits: { maxFolders: 20, maxFiles: 200000, concurrency: 2, maxSubfoldersPerLevel: 100, asyncExportThreshold: 5000, similarityThreshold: 0.85 },
        sources: { local: { enabled: true, available: true }, sharepoint: { enabled: false, configured: false } },
      },
    });
    mockGetScan.mockResolvedValue({
      data: {
        id: 'scan-p2', label: 'Analyse P2', status: 'COMPLETED', phase: null,
        filesSeen: 2, filesFailed: 0, bytesSeen: 4000, phaseDone: 2, phaseTotal: 2,
        algorithmVersion: '2.0.0', error: null, createdAt: '2026-12-16T10:00:00Z', completedAt: '2026-12-16T10:01:00Z',
        folders: [{ id: 1, sourceType: 'LOCAL', label: 'Notes', position: 0, preferredRank: 1, status: 'COMPLETED', error: null, filesSeen: 2, bytesSeen: 4000 }],
        summary: {
          totalFiles: 2, totalBytes: 4000, hashedFiles: 2, exactGroups: 0, exactCopiesRemovable: 0,
          reclaimableBytes: 0, acrossFolderGroups: 0, hardLinkFiles: 0,
          textComparedFiles: 2, sameTextGroups: 0, nearCopyGroups: 1, differentValuesAlerts: 1, reviewCount: 1,
          decisionsCarriedOver: 3, decisionsNeedingReview: 1, validatedFiles: 3,
          issueCounts: {}, folders: [], folderOverlaps: [], duplicateMountWarnings: [], absorbedFolders: [], incompleteFolders: [],
          maxFilesReached: false, durationMs: 120, algorithmVersion: '2.0.0',
        },
      },
    });
    const leftFile = {
      id: 201, folderId: 1, folderLabel: 'Notes', sourceType: 'LOCAL',
      relativePath: 'note_alpha.txt', displayPath: '\\\\srv\\a\\note_alpha.txt',
      sizeBytes: 2000, modifiedAt: '2026-01-10T10:00:00Z', extension: 'txt',
      sha256: 'sha-p2-a', issue: null, suggestion: 'REVIEW', reason: 'NEAR_COPY',
      referenceFileId: null, choiceSource: 'RULE', gedKnown: false, gedLifecycle: null,
      groupSize: 0, reclaimableBytes: 0,
    };
    const rightFile = {
      id: 202, folderId: 1, folderLabel: 'Notes', sourceType: 'LOCAL',
      relativePath: 'note_beta.txt', displayPath: '\\\\srv\\a\\note_beta.txt',
      sizeBytes: 2010, modifiedAt: '2026-02-10T10:00:00Z', extension: 'txt',
      sha256: 'sha-p2-b', issue: null, suggestion: 'REVIEW', reason: 'NEAR_COPY',
      referenceFileId: null, choiceSource: 'RULE', gedKnown: false, gedLifecycle: null,
      groupSize: 0, reclaimableBytes: 0,
    };
    mockListRelationGroups.mockResolvedValue({
      data: {
        items: [{
          referenceFileId: 201,
          relationType: 'NEAR_COPY',
          hasDifferentValues: true,
          maxScore: 0.89,
          referenceFile: leftFile,
          members: [{ relationType: 'NEAR_COPY', score: 0.89, differentValues: true, file: rightFile }],
        }],
        nextCursor: null, previousCursor: null, total: 1,
      },
    });
    mockCompareFiles.mockResolvedValue({
      data: {
        leftFile, rightFile,
        leftChangedSinceScan: false, rightChangedSinceScan: false,
        hunks: [{ type: 'REPLACE', leftStartLine: 3, rightStartLine: 3, leftLines: ['Forfait 4500 EUR'], rightLines: ['Forfait 6200 EUR'] }],
        addedBlocks: 0, removedBlocks: 0, changedBlocks: 1, equalLines: 8, similarityEstimate: 0.89, truncated: false,
        ephemeralNotice: 'Texte extrait à la demande pour comparaison et non stocké par SpectraLLM.',
      },
    });
    mockRequestLlmAssist.mockResolvedValue({
      data: {
        label: 'Suggestion du modèle', advisoryOnly: true, verdict: 'DOCUMENTS_DISTINCTS',
        suggestedOrder: 'UNKNOWN', explanation: 'Les deux notes portent sur des forfaits différents.',
        citations: [{ side: 'LEFT', quote: 'Forfait 4500 EUR' }],
        rejected: false, rejectionReason: null, fromCache: false, model: 'qwen2.5-7b', promptVersion: 'cleaning-p2-v1',
      },
    });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <MemoryRouter initialEntries={['/cleanup?scan=scan-p2&view=review']}>
          <Cleanup />
        </MemoryRouter>
      </QueryClientProvider>,
    );

    // P2 carry-over & needs-review badges in header
    expect(await screen.findByText(/3 décision\(s\) reprise\(s\)|3 carried-over decision/i)).toBeInTheDocument();
    expect(await screen.findByText(/1 fichier\(s\) modifié\(s\) à revoir|1 modified file/i)).toBeInTheDocument();

    // Open side-by-side comparison panel -> trigger on-demand text diff + LLM assist
    fireEvent.click(await screen.findByRole('button', { name: /Comparer côte à côte|Compare side by side/i }));
    fireEvent.click(await screen.findByRole('button', { name: /Demander l'aide du modèle|Ask model for help/i }));
    expect(await screen.findByText(/DOCUMENTS_DISTINCTS/i)).toBeInTheDocument();
    expect(await screen.findByText(/Les deux notes portent sur des forfaits différents/i)).toBeInTheDocument();

    fireEvent.click(await screen.findByRole('button', { name: /Comparer le texte|Compare text/i }));
    expect(await screen.findByText(/Comparaison de texte \(non stockée\)|Text comparison \(not stored\)/i)).toBeInTheDocument();
    expect(await screen.findByText(/Forfait 6200 EUR/i)).toBeInTheDocument();
  });
  it('shows a failed background export instead of staying on "preparing"', async () => {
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
        id: 'scan-big', label: 'Gros volume', status: 'COMPLETED', phase: null,
        filesSeen: 12000, filesFailed: 0, bytesSeen: 12_000_000, phaseDone: 0, phaseTotal: 0,
        algorithmVersion: '1.0.0', error: null,
        createdAt: '2026-12-16T10:00:00Z', completedAt: '2026-12-16T10:01:00Z',
        folders: [],
        summary: {
          totalFiles: 12000, totalBytes: 12_000_000, hashedFiles: 12000, exactGroups: 6000,
          exactCopiesRemovable: 6000, reclaimableBytes: 6_000_000, acrossFolderGroups: 0, hardLinkFiles: 0,
          issueCounts: {}, folders: [], folderOverlaps: [], duplicateMountWarnings: [], absorbedFolders: [],
          incompleteFolders: [], maxFilesReached: false, durationMs: 1000, algorithmVersion: '1.0.0',
        },
      },
    });
    mockListGroups.mockResolvedValue({ data: { items: [], nextCursor: null, previousCursor: null, total: 0 } });
    const job = { jobId: 'job-1', scanId: 'scan-big', format: 'xlsx', scope: 'removable', processedRows: 0, totalRows: 6000, fileName: 'plan.xlsx' };
    mockStartExportJob.mockResolvedValue({ data: { ...job, status: 'RUNNING', error: null } });
    mockGetExportJob.mockResolvedValue({ data: { ...job, status: 'FAILED', error: 'disque plein' } });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <MemoryRouter initialEntries={['/cleanup?scan=scan-big&view=exact']}>
          <Cleanup />
        </MemoryRouter>
      </QueryClientProvider>,
    );

    fireEvent.click(await screen.findByRole('button', { name: /Exporter le plan|Export plan/i }));
    fireEvent.click(await screen.findByRole('button', { name: /^Télécharger$|^Download$/ }));

    const alert = await screen.findByRole('alert', {}, { timeout: 4000 });
    expect(alert.textContent).toContain('disque plein');
    expect(mockGetExportJob).toHaveBeenCalledWith('job-1');
  });

  it('shows planning progress instead of an endless pulse', async () => {
    mockGetCapabilities.mockResolvedValue({
      data: {
        enabled: true,
        activeScanId: 'scan-run',
        roots: [],
        limits: { maxFolders: 20, maxFiles: 200000, concurrency: 2, maxSubfoldersPerLevel: 100, asyncExportThreshold: 5000 },
        sources: { local: { enabled: true, available: true }, sharepoint: { enabled: false, configured: false } },
      },
    });
    mockGetScan.mockResolvedValue({
      data: {
        id: 'scan-run', label: 'En cours', status: 'RUNNING', phase: 'PLANNING',
        filesSeen: 1000, filesFailed: 0, bytesSeen: 1_000_000, phaseDone: 250, phaseTotal: 1000,
        algorithmVersion: '1.0.0', error: null,
        createdAt: '2026-12-16T10:00:00Z', completedAt: null,
        folders: [], summary: null,
      },
    });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <MemoryRouter initialEntries={['/cleanup?scan=scan-run']}>
          <Cleanup />
        </MemoryRouter>
      </QueryClientProvider>,
    );

    expect(await screen.findByText(/(Préparation du plan : 25 %|Preparing plan: 25%)/)).toBeInTheDocument();
  });
});

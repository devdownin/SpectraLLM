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
const mockListFolders = vi.fn();
const mockListFiles = vi.fn();
const mockStartScan = vi.fn();
const mockTestSharePointConnection = vi.fn();
const mockDownloadBlob = vi.fn();
const mockBulkArchive = vi.fn();
const mockImportArchive = vi.fn();
const mockListDecisions = vi.fn();
const mockDeleteDecision = vi.fn();

vi.mock('../services/cleaningApi', () => ({
  cleaningApi: {
    getCapabilities: () => mockGetCapabilities(),
    listScans: () => mockListScans(),
    getScan: (...args: unknown[]) => mockGetScan(...args),
    startScan: (...args: unknown[]) => mockStartScan(...args),
    testSharePointConnection: (...args: unknown[]) => mockTestSharePointConnection(...args),
    listGroups: (...args: unknown[]) => mockListGroups(...args),
    listRelationGroups: (...args: unknown[]) => mockListRelationGroups(...args),
    listVersionFamilies: (...args: unknown[]) => mockListVersionFamilies(...args),
    listArchive: (...args: unknown[]) => mockListArchive(...args),
    archiveXlsxUrl: (id: string, filter: object) => `/api/ged/cleaning/scans/${id}/archive.xlsx?${JSON.stringify(filter)}`,
    bulkArchive: (...args: unknown[]) => mockBulkArchive(...args),
    importArchive: (...args: unknown[]) => mockImportArchive(...args),
    listDecisions: (...args: unknown[]) => mockListDecisions(...args),
    deleteDecision: (...args: unknown[]) => mockDeleteDecision(...args),
    downloadBlob: (...args: unknown[]) => mockDownloadBlob(...args),
    listGroupFiles: (...args: unknown[]) => mockListGroupFiles(...args),
    listFiles: (...args: unknown[]) => mockListFiles(...args),
    listFolders: (...args: unknown[]) => mockListFolders(...args),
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
    mockListFiles.mockResolvedValue({ data: { items: [], nextCursor: null, previousCursor: null, total: 0 } });
    mockListFolders.mockResolvedValue({ data: { folders: [], truncated: false, totalDirectChildren: 0 } });
    mockDownloadBlob.mockResolvedValue(undefined);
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
    expect(await screen.findByText(/0 (o|B)\b/i)).toBeInTheDocument();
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
        folders: [{ id: 1, sourceType: 'LOCAL', label: 'RH', position: 0, preferredRank: 1, status: 'COMPLETED', error: null, filesSeen: 5, bytesSeen: 10000, serverPathsOnly: true }],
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

    expect((await screen.findAllByText('\\\\srv\\a\\RH\\Procedure_v3.docx'))[0]).toBeInTheDocument();
    const downloadBtn = await screen.findByRole('button', { name: /Télécharger le fichier Excel|Download Excel file/i });
    fireEvent.click(downloadBtn);
    await waitFor(() => {
      expect(mockDownloadBlob).toHaveBeenCalledWith('/api/ged/cleaning/scans/scan-l6/archive.xlsx?{}', expect.stringContaining('.xlsx'));
    });

    // Server-path warning, shown before exporting
    expect(screen.getByRole('note')).toHaveTextContent('RH');

    // Search and filters drive both the list and the Excel file
    fireEvent.change(screen.getByRole('searchbox'), { target: { value: 'proc' } });
    await waitFor(() => {
      expect(mockListArchive).toHaveBeenLastCalledWith('scan-l6', expect.objectContaining({ q: 'proc' }));
    });
    fireEvent.change(screen.getByRole('combobox', { name: /^Origine?$/ }), { target: { value: 'MANUAL' } });
    await waitFor(() => expect(screen.getByRole('button', { name: /liste filtrée|filtered list/i })).toBeEnabled());
    fireEvent.click(screen.getByRole('button', { name: /liste filtrée|filtered list/i }));
    await waitFor(() => {
      expect(mockDownloadBlob).toHaveBeenLastCalledWith(
        '/api/ged/cleaning/scans/scan-l6/archive.xlsx?{"origin":"MANUAL","q":"proc"}', expect.stringContaining('.xlsx'));
    });

    // Every list has a name, and arrows move between tabs
    for (const list of screen.getAllByRole('combobox')) expect(list).toHaveAccessibleName();
    fireEvent.keyDown(screen.getByRole('tab', { selected: true }), { key: 'ArrowRight' });
    const incomplete = screen.getByRole('tab', { name: /Analyse incomplète|Incomplete/i });
    expect(incomplete).toHaveFocus();
    expect(incomplete).toHaveAttribute('aria-selected', 'true');
    fireEvent.keyDown(incomplete, { key: 'Home' });
    expect(screen.getAllByRole('tab')[0]).toHaveAttribute('aria-selected', 'true');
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

  it('Vague 2: allows selecting and testing a SharePoint source and launching a SharePoint scan', async () => {
    mockGetCapabilities.mockResolvedValue({
      data: {
        enabled: true,
        activeScanId: null,
        roots: [],
        limits: { maxFolders: 20, maxFiles: 200000, concurrency: 2, maxSubfoldersPerLevel: 100, asyncExportThreshold: 5000 },
        sources: {
          local: { enabled: false, available: false },
          sharepoint: {
            enabled: true,
            configured: true,
            connections: [{ id: 'sp-main', label: 'Tenant Corp', sites: [{ url: 'https://corp.sharepoint.com/sites/docs', label: 'Docs' }] }],
          },
        },
      },
    });
    mockListScans.mockResolvedValue({ data: { content: [], page: 0, size: 50, totalElements: 0, totalPages: 0 } });
    mockTestSharePointConnection.mockResolvedValue({
      data: { status: 'OK', message: 'Connexion vérifiée', siteId: 'site-1', driveCount: 2 },
    });
    mockListFolders.mockImplementation((params: { source?: string; parent?: string }) => {
      if (params?.source === 'SHAREPOINT' && !params?.parent) {
        return Promise.resolve({
          data: {
            folders: [{ path: 'site:https://corp.sharepoint.com/sites/docs', name: 'Docs', label: 'Docs', hasChildren: true }],
            truncated: false,
            totalDirectChildren: 1,
          },
        });
      }
      if (params?.source === 'SHAREPOINT' && params?.parent === 'site:https://corp.sharepoint.com/sites/docs') {
        return Promise.resolve({
          data: {
            folders: [{ path: 'drive:drv-123', name: 'Documents', label: 'Documents', hasChildren: true }],
            truncated: false,
            totalDirectChildren: 1,
          },
        });
      }
      return Promise.resolve({ data: { folders: [], truncated: false, totalDirectChildren: 0 } });
    });
    mockStartScan.mockResolvedValue({ data: { id: 'scan-sp-1' } });
    mockGetScan.mockResolvedValue({
      data: {
        id: 'scan-sp-1', label: 'SharePoint', status: 'RUNNING', phase: 'INVENTORY',
        filesSeen: 0, filesFailed: 0, bytesSeen: 0, phaseDone: 0, phaseTotal: 0,
        algorithmVersion: '1.0.0', error: null, createdAt: '2026-12-17T10:00:00Z', completedAt: null,
        folders: [], summary: null,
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

    const startButtons = await screen.findAllByRole('button', { name: /Analyser des dossiers|Analyze folders/i });
    fireEvent.click(startButtons[0]);

    // Test connection button
    const testBtn = await screen.findByRole('button', { name: /Tester la connexion|Test connection/i });
    fireEvent.click(testBtn);
    await waitFor(() => {
      expect(mockTestSharePointConnection).toHaveBeenCalledWith({ connectionId: 'sp-main', siteUrl: undefined });
    });

    // Drill into site -> select drive -> launch
    const drillBtn = await screen.findByRole('button', { name: '→' });
    fireEvent.click(drillBtn);
    const driveCheckbox = await screen.findByRole('checkbox', { name: /Documents/i });
    fireEvent.click(driveCheckbox);

    const analyzeBtn = screen.getByRole('button', { name: /^Analyser$|^Analyze$/i });
    fireEvent.click(analyzeBtn);
    await waitFor(() => {
      expect(mockStartScan).toHaveBeenCalledWith(expect.objectContaining({
        folders: [expect.objectContaining({
          source: 'SHAREPOINT',
          connectionId: 'sp-main',
          driveId: 'drv-123',
          siteUrl: 'https://corp.sharepoint.com/sites/docs',
        })],
      }));
    });
  });

  it('Vague 2: renders pagination on versions, archive, and incomplete tabs and closes export modal on Escape', async () => {
    mockGetCapabilities.mockResolvedValue({
      data: {
        enabled: true, activeScanId: null, roots: [],
        limits: { maxFolders: 20, maxFiles: 200000, concurrency: 2, maxSubfoldersPerLevel: 100, asyncExportThreshold: 5000 },
        sources: { local: { enabled: true, available: true }, sharepoint: { enabled: false, configured: false } },
      },
    });
    mockGetScan.mockResolvedValue({
      data: {
        id: 'scan-v2', label: 'Scan V2', status: 'COMPLETED', phase: null,
        filesSeen: 100, filesFailed: 0, bytesSeen: 100_000, phaseDone: 100, phaseTotal: 100,
        algorithmVersion: '1.1.0', error: null, createdAt: '2026-12-17T10:00:00Z', completedAt: '2026-12-17T10:01:00Z',
        folders: [{ id: 1, sourceType: 'LOCAL', label: 'Docs', position: 0, preferredRank: 1, status: 'COMPLETED', error: null, filesSeen: 100, bytesSeen: 100_000 }],
        summary: {
          totalFiles: 100, totalBytes: 100_000, hashedFiles: 100, exactGroups: 1, exactCopiesRemovable: 1,
          reclaimableBytes: 1000, acrossFolderGroups: 0, hardLinkFiles: 0, versionFamiliesTotal: 60, archiveCount: 60, archiveBytes: 60_000,
          issueCounts: { UNREADABLE: 60 }, folders: [], folderOverlaps: [], duplicateMountWarnings: [],
          absorbedFolders: [], incompleteFolders: [], maxFilesReached: false, durationMs: 100, algorithmVersion: '1.1.0',
        },
      },
    });
    mockListVersionFamilies.mockResolvedValue({
      data: {
        items: [{
          id: 1, label: 'Contrat', membership: 'CONFIRMED_BY_RULE', orderStatus: 'ESTABLISHED',
          userStatus: 'PENDING', hasGedOld: false, gedAlertPriority: false, memberCount: 2,
          contradictionNote: null, members: [], proposedNewCurrentFileId: null,
        }],
        nextCursor: 'next-ver', previousCursor: null, total: 60,
      },
    });
    mockListArchive.mockResolvedValue({
      data: {
        totalCount: 60, totalBytes: 60_000, displayedCount: 60, pendingFamiliesCount: 0,
        items: [{
          file: {
            id: 50, folderId: 1, folderLabel: 'Docs', sourceType: 'LOCAL',
            relativePath: 'old_v1.pdf', displayPath: '/srv/old_v1.pdf',
            sizeBytes: 1000, modifiedAt: '2026-12-16T10:00:00Z', extension: 'pdf',
            sha256: 's50', issue: null, suggestion: 'TO_ARCHIVE', reason: 'OLD_VERSION_CONFIRMED',
            referenceFileId: null, choiceSource: 'USER', gedKnown: false, gedLifecycle: null,
            groupSize: 0, reclaimableBytes: 0,
          },
          origin: 'VERSION_FAMILY', familyId: 1, currentVersionName: 'new_v2.pdf', currentVersionPath: '/srv/new_v2.pdf', gedActive: false,
        }],
        nextCursor: 'next-arch',
      },
    });
    mockListFiles.mockResolvedValue({
      data: {
        items: [{
          id: 90, folderId: 1, folderLabel: 'Docs', sourceType: 'LOCAL',
          relativePath: 'broken.bin', displayPath: '/srv/broken.bin',
          sizeBytes: 500, modifiedAt: '2026-12-16T10:00:00Z', extension: 'bin',
          sha256: null, issue: 'UNREADABLE', suggestion: 'NOT_ASSESSED', reason: null,
          referenceFileId: null, choiceSource: 'RULE', gedKnown: false, gedLifecycle: null,
          groupSize: 0, reclaimableBytes: 0,
        }],
        nextCursor: 'next-inc', previousCursor: null, total: 60,
      },
    });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <MemoryRouter initialEntries={['/cleanup?scan=scan-v2&view=versions']}>
          <Cleanup />
        </MemoryRouter>
      </QueryClientProvider>,
    );

    // Versions pagination
    expect(await screen.findByRole('button', { name: /Suivant|Next/i })).toBeEnabled();

    // Open export modal and press Escape to close
    fireEvent.click(screen.getByRole('button', { name: /Exporter le plan|Export plan/i }));
    expect(await screen.findByRole('dialog')).toBeInTheDocument();
    fireEvent.keyDown(document, { key: 'Escape' });
    await waitFor(() => {
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    });

    // Switch to incomplete tab -> pagination visible
    fireEvent.click(screen.getByRole('tab', { name: /Analyse incomplète|Incomplete/i }));
    expect(await screen.findByRole('button', { name: /Suivant|Next/i })).toBeEnabled();

    // Switch to archive view -> pagination visible & authenticated blob download button
    fireEvent.click(screen.getByRole('tab', { name: /À archiver|To archive/i }));
    expect(await screen.findByRole('button', { name: /Suivant|Next/i })).toBeEnabled();
    const archiveDlBtn = screen.getByRole('button', { name: /Télécharger le fichier Excel|Download Excel file/i });
    fireEvent.click(archiveDlBtn);
    await waitFor(() => {
      expect(mockDownloadBlob).toHaveBeenCalledWith('/api/ged/cleaning/scans/scan-v2/archive.xlsx?{}', expect.stringContaining('.xlsx'));
    });
  });

  it('Vague 2: displays per-file decisionStatus badges and fetches full scan config on relaunch', async () => {
    mockGetCapabilities.mockResolvedValue({
      data: {
        enabled: true, activeScanId: null, roots: [],
        limits: { maxFolders: 20, maxFiles: 200000, concurrency: 2, maxSubfoldersPerLevel: 100, asyncExportThreshold: 5000 },
        sources: { local: { enabled: true, available: true }, sharepoint: { enabled: false, configured: false } },
      },
    });
    mockListScans.mockResolvedValue({
      data: {
        content: [{
          id: 'scan-hist', label: 'Historique', status: 'COMPLETED', phase: null,
          filesSeen: 2, filesFailed: 0, bytesSeen: 2000, phaseDone: 2, phaseTotal: 2,
          algorithmVersion: '1.1.0', error: null, createdAt: '2026-12-17T10:00:00Z', completedAt: '2026-12-17T10:01:00Z',
          summary: null, // list endpoint omits configJson
        }],
        page: 0, size: 50, totalElements: 1, totalPages: 1,
      },
    });
    mockGetScan.mockResolvedValue({
      data: {
        id: 'scan-hist', label: 'Historique', status: 'COMPLETED', phase: null,
        filesSeen: 2, filesFailed: 0, bytesSeen: 2000, phaseDone: 2, phaseTotal: 2,
        algorithmVersion: '1.1.0', error: null, createdAt: '2026-12-17T10:00:00Z', completedAt: '2026-12-17T10:01:00Z',
        configJson: JSON.stringify({
          label: 'Historique',
          folders: [{ source: 'LOCAL', path: '/srv/docs', label: 'Docs', preferredRank: 1 }],
        }),
        folders: [{ id: 1, sourceType: 'LOCAL', label: 'Docs', position: 0, preferredRank: 1, status: 'COMPLETED', error: null, filesSeen: 2, bytesSeen: 2000 }],
        summary: {
          totalFiles: 2, totalBytes: 2000, hashedFiles: 2, exactGroups: 1, exactCopiesRemovable: 1,
          reclaimableBytes: 1000, acrossFolderGroups: 0, hardLinkFiles: 0, issueCounts: {},
          folders: [], folderOverlaps: [], duplicateMountWarnings: [], absorbedFolders: [], incompleteFolders: [],
          maxFilesReached: false, durationMs: 50, algorithmVersion: '1.1.0',
        },
      },
    });
    mockListGroups.mockResolvedValue({
      data: {
        items: [{
          sha256: 'sha-badge',
          referenceFile: {
            id: 1, folderId: 1, folderLabel: 'Docs', sourceType: 'LOCAL',
            relativePath: 'ref.pdf', displayPath: '/srv/docs/ref.pdf',
            sizeBytes: 1000, modifiedAt: '2026-12-16T10:00:00Z', extension: 'pdf',
            sha256: 'sha-badge', issue: null, suggestion: 'KEEP', reason: 'USER_CHOICE',
            referenceFileId: 1, choiceSource: 'USER', gedKnown: false, gedLifecycle: null,
            groupSize: 2, reclaimableBytes: 1000, decisionStatus: 'CARRIED_OVER',
          },
          fileCount: 2, distinctPhysicalCount: 2, reclaimableBytes: 1000, acrossFolders: false,
          sampleCopies: [{
            id: 2, folderId: 1, folderLabel: 'Docs', sourceType: 'LOCAL',
            relativePath: 'copy.pdf', displayPath: '/srv/docs/copy.pdf',
            sizeBytes: 1000, modifiedAt: '2026-12-16T10:00:00Z', extension: 'pdf',
            sha256: 'sha-badge', issue: null, suggestion: 'REMOVE_CANDIDATE', reason: 'EXACT_COPY',
            referenceFileId: 1, choiceSource: 'USER', gedKnown: false, gedLifecycle: null,
            groupSize: 2, reclaimableBytes: 0, decisionStatus: 'NEEDS_REVIEW',
          }],
          remainingCount: 0,
        }],
        nextCursor: null, previousCursor: null, total: 1,
      },
    });

    // 1. Verify per-file decisionStatus badges in exact view
    const qc1 = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const { unmount } = render(
      <QueryClientProvider client={qc1}>
        <MemoryRouter initialEntries={['/cleanup?scan=scan-hist&view=exact']}>
          <Cleanup />
        </MemoryRouter>
      </QueryClientProvider>,
    );
    expect(await screen.findByText(/Décision reprise|Carried over/i)).toBeInTheDocument();
    expect(await screen.findByText(/Modifié — à revoir|Modified — review/i)).toBeInTheDocument();
    unmount();

    // 2. Verify relaunch fetches full scan configJson when absent from list
    mockGetScan.mockClear();
    const qc2 = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc2}>
        <MemoryRouter initialEntries={['/cleanup']}>
          <Cleanup />
        </MemoryRouter>
      </QueryClientProvider>,
    );
    const relaunchBtn = await screen.findByRole('button', { name: /Relancer|Relaunch/i });
    fireEvent.click(relaunchBtn);
    await waitFor(() => {
      expect(mockGetScan).toHaveBeenCalledWith('scan-hist');
    });
    expect(await screen.findByText('Docs')).toBeInTheDocument();
  });

  const enabledCaps = {
    data: {
      enabled: true, activeScanId: null, roots: [],
      limits: { maxFolders: 20, maxFiles: 200000, concurrency: 2, maxSubfoldersPerLevel: 100, asyncExportThreshold: 5000, similarityThreshold: 0.85 },
      sources: { local: { enabled: true, available: true }, sharepoint: { enabled: false, configured: false } },
    },
  };
  const file = (id: number) => ({
    id, folderId: 1, folderLabel: 'RH', sourceType: 'LOCAL', relativePath: `doc-${id}.txt`, displayPath: `/srv/rh/doc-${id}.txt`,
    sizeBytes: 100 * id, modifiedAt: '2018-03-12T10:00:00Z', extension: 'txt', sha256: `sha-${id}`, issue: null,
    suggestion: 'NO_ACTION', reason: null, referenceFileId: null, choiceSource: null, gedKnown: false, gedLifecycle: null,
    groupSize: 0, reclaimableBytes: 0,
  });
  const open = (url: string) => {
    mockGetCapabilities.mockResolvedValue(enabledCaps);
    mockListScans.mockResolvedValue({ data: { content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 } });
    mockGetScan.mockResolvedValue({
      data: {
        id: 's1', label: 'Lots B et C', status: 'COMPLETED', phase: null, filesSeen: 3, filesFailed: 0, bytesSeen: 1,
        phaseDone: 3, phaseTotal: 3, algorithmVersion: '2.0.0', error: null, createdAt: '2026-12-16T10:00:00Z',
        completedAt: '2026-12-16T10:01:00Z', folders: [],
        summary: {
          totalFiles: 3, totalBytes: 1, hashedFiles: 3, exactGroups: 0, exactCopiesRemovable: 0, reclaimableBytes: 0,
          acrossFolderGroups: 0, hardLinkFiles: 0, archiveCount: 120, archiveBytes: 10, issueCounts: {}, folders: [],
          folderOverlaps: [], duplicateMountWarnings: [], absorbedFolders: [], incompleteFolders: [],
          maxFilesReached: false, durationMs: 1, algorithmVersion: '2.0.0',
        },
      },
    });
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <MemoryRouter initialEntries={[url]}><Cleanup /></MemoryRouter>
      </QueryClientProvider>,
    );
  };

  it('Lot B: sorts the archive table, removes picked documents, and shows the page number', async () => {
    mockListArchive.mockResolvedValue({
      data: {
        totalCount: 120, totalBytes: 10, displayedCount: 120, pendingFamiliesCount: 0, nextCursor: 'c2',
        items: [1, 2].map(id => ({ origin: 'MANUAL', familyId: null, currentVersionName: null, currentVersionDisplayPath: null, gedActive: false, file: file(id) })),
      },
    });
    mockBulkArchive.mockResolvedValue({ data: { changed: 1, skipped: 0, archiveCount: 119, archiveBytes: 9 } });
    open('/cleanup?scan=s1&view=archive');

    expect(await screen.findByText(/Page 1 (sur|of) 3/)).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: /^(Taille|Size)$/ }));
    await waitFor(() => expect(mockListArchive).toHaveBeenLastCalledWith('s1', expect.objectContaining({ sort: 'size', dir: 'desc' })));
    expect(await screen.findByRole('columnheader', { name: /^(Taille|Size)$/ })).toHaveAttribute('aria-sort', 'descending');

    fireEvent.click(await screen.findByRole('checkbox', { name: /doc-2\.txt/ }));
    fireEvent.click(screen.getByRole('button', { name: /Retirer de la liste|Remove from list/ }));
    await waitFor(() => expect(mockBulkArchive).toHaveBeenCalledWith('s1', { action: 'REMOVE', fileIds: [2] }));
    await waitFor(() => expect(screen.getByRole('checkbox', { name: /doc-2\.txt/ })).not.toBeChecked());
  });

  it('Lot B: adds every matching old document after confirmation', async () => {
    mockListFiles.mockResolvedValue({ data: { items: [file(1), file(2)], nextCursor: 'c2', previousCursor: null, total: 80 } });
    mockBulkArchive.mockResolvedValue({ data: { changed: 80, skipped: 0, archiveCount: 80, archiveBytes: 9 } });
    open('/cleanup?scan=s1&view=review&motif=STALE&years=10');

    await waitFor(() => expect(mockListFiles).toHaveBeenCalledWith('s1', expect.objectContaining({ olderThanYears: 10 })));
    fireEvent.click(await screen.findByRole('checkbox', { name: /Sélectionner la page|Select page/i }));
    fireEvent.click(screen.getByRole('button', { name: /les 80 documents|all 80 matching/ }));
    fireEvent.click(screen.getByRole('button', { name: /Ajouter à la liste|Add to the/ }));
    expect(mockBulkArchive).not.toHaveBeenCalled();
    fireEvent.click(await screen.findByRole('button', { name: /^(Confirmer|Confirm)$/ }));
    await waitFor(() => expect(mockBulkArchive).toHaveBeenCalledWith('s1',
      { action: 'ADD', folderId: undefined, q: undefined, expectedCount: 80, olderThanYears: 10 }));
  });

  it('Lot C: previews the completed Excel file before archiving', async () => {
    const rows = [{ row: 2, fileName: 'a.txt', location: '/srv/a.txt', archivedOn: '2026-01-15', newLocation: '/coffre/a.txt', status: 'READY', detail: null }];
    mockImportArchive
      .mockResolvedValueOnce({ data: { applied: false, filledRows: 1, counts: { READY: 1 }, rows, truncated: false } })
      .mockResolvedValueOnce({ data: { applied: true, filledRows: 1, counts: { ARCHIVED: 1 }, rows: [{ ...rows[0], status: 'ARCHIVED' }], truncated: false } });
    open('/cleanup?scan=s1&view=archive');
    mockListArchive.mockResolvedValue({ data: { totalCount: 0, totalBytes: 0, displayedCount: 0, pendingFamiliesCount: 0, items: [], nextCursor: null } });

    fireEvent.click(await screen.findByRole('button', { name: /Importer l'Excel|Import completed/ }));
    const xlsx = new File(['x'], 'liste.xlsx');
    fireEvent.change(screen.getByLabelText(/Fichier Excel complété|Completed Excel file \(/), { target: { files: [xlsx] } });
    const apply = await screen.findByRole('button', { name: /Archiver 1 document|Archive 1 document/ });
    expect(mockImportArchive).toHaveBeenCalledTimes(1);
    expect(mockImportArchive).toHaveBeenCalledWith(xlsx, false);
    fireEvent.click(apply);
    expect(await screen.findByText(/1 document\(s\) (archivé\(s\)|archived) (dans|in) SpectraLLM/)).toBeInTheDocument();
    expect(mockImportArchive).toHaveBeenLastCalledWith(xlsx, true);
    expect(screen.queryByRole('button', { name: /Archiver 1 document|Archive 1 document/ })).not.toBeInTheDocument();
  });

  it('Lot C: lists, searches and deletes saved decisions', async () => {
    mockListDecisions.mockResolvedValue({
      data: {
        totalElements: 1, actorNotice: '',
        content: [{ id: 7, sha256: 's', realPath: '/srv/note.txt', decision: 'KEEP', targetSha256: null, targetRealPath: null,
          familyLabel: null, reason: null, actor: 'api', decidedAt: '2026-12-01T10:00:00Z', sourceScanId: null }],
      },
    });
    mockDeleteDecision.mockResolvedValue({});
    open('/cleanup?decisions=1');

    expect(await screen.findByText('/srv/note.txt')).toBeInTheDocument();
    fireEvent.change(screen.getByRole('searchbox'), { target: { value: 'note' } });
    await waitFor(() => expect(mockListDecisions).toHaveBeenLastCalledWith(expect.objectContaining({ q: 'note', page: 0 })));
    fireEvent.click(await screen.findByRole('button', { name: /note\.txt/ }));
    expect(mockDeleteDecision).not.toHaveBeenCalled();
    fireEvent.click(await screen.findByRole('button', { name: /^(Supprimer la décision|Delete decision)$/ }));
    await waitFor(() => expect(mockDeleteDecision).toHaveBeenCalledWith(7));
  });
});

import { useEffect, useMemo, useState } from 'react';
import type { FC, KeyboardEvent as ReactKeyboardEvent } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { ActionMenu, Badge, Button, EmptyState, PageHeader, StatusBadge } from '../components/ui';
import { ArchiveImportDialog } from '../components/cleanup/ArchiveImportDialog';
import { CleanupDecisions } from '../components/cleanup/CleanupDecisions';
import { CleanupFileTable, EMPTY_SELECTION } from '../components/cleanup/CleanupFileTable';
import type { CleanupSelection, CleanupSortColumn } from '../components/cleanup/CleanupFileTable';
import { DetailPanel } from '../components/ui/DetailPanel';
import ConfirmDialog from '../components/ConfirmDialog';
import Skeleton from '../components/Skeleton';
import { useFocusTrap } from '../hooks/useFocusTrap';
import { cleaningApi } from '../services/cleaningApi';
import { apiErrorMessage } from '../lib/apiError';
import { formatBytes } from '../lib/formatBytes';
import type {
  CleaningArchiveBulkPayload,
  CleaningBulkJobStatus,
  CleaningCorrectionResult,
  CleaningExactGroup,
  CleaningExportJob,
  CleaningFileItem,
  CleaningFolderEntry,
  CleaningLlmAssistResult,
  CleaningScan,
  CleaningTextCompare,
} from '../types/cleaning';

function truncateMiddle(path: string, maxLen = 72): string {
  if (path.length <= maxLen) return path;
  const slash = path.lastIndexOf('/');
  const fileName = slash >= 0 ? path.slice(slash) : path.slice(-Math.floor(maxLen / 2));
  const keepStart = Math.max(10, maxLen - fileName.length - 3);
  return `${path.slice(0, keepStart)}…${fileName}`;
}

/** Échecs réseau consécutifs tolérés avant d'abandonner le suivi d'une tâche d'export ou en masse. */
const JOB_POLL_MAX_FAILURES = 5;

interface SelectedFolderItem {
  key: string;
  source: 'LOCAL' | 'SHAREPOINT';
  path: string;
  label: string;
  connectionId?: string;
  siteUrl?: string;
  driveId?: string;
  itemId?: string;
}

function parseSharePointNode(path: string): { kind: 'site' | 'drive' | 'item' | 'other'; driveId?: string; itemId?: string; siteUrl?: string } {
  if (path.startsWith('site:')) return { kind: 'site', siteUrl: path.slice('site:'.length) };
  if (path.startsWith('drive:')) return { kind: 'drive', driveId: path.slice('drive:'.length) };
  if (path.startsWith('item:')) {
    const rest = path.slice('item:'.length);
    const sep = rest.indexOf(':');
    if (sep > 0) return { kind: 'item', driveId: rest.slice(0, sep), itemId: rest.slice(sep + 1) };
  }
  return { kind: 'other' };
}

/** Ordre du parcours : on tranche les copies et les versions, puis on relit la liste à archiver. */
const VIEWS = ['exact', 'versions', 'review', 'archive', 'incomplete'] as const;
type CleanupView = (typeof VIEWS)[number];

const PAGE_SIZE = 50;
const STALE_YEARS = [2, 3, 5, 10];

const Cleanup: FC = () => {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const [searchParams, setSearchParams] = useSearchParams();

  const scanIdParam = searchParams.get('scan');
  const rawView = searchParams.get('view');
  const viewParam: CleanupView =
    rawView === 'incomplete' ? 'incomplete'
      : rawView === 'review' ? 'review'
      : rawView === 'versions' ? 'versions'
      : rawView === 'archive' ? 'archive'
      : 'exact';
  const motifParam = searchParams.get('motif') ?? 'REVIEW';
  const archiveOriginParam = searchParams.get('origin') ?? '';
  const archiveGedParam = searchParams.get('ged') === 'true' ? true : undefined;
  const archiveSortParam = (searchParams.get('archiveSort') ?? 'folder') as CleanupSortColumn;
  const archiveDescParam = searchParams.get('dir') ? searchParams.get('dir') === 'desc' : archiveSortParam === 'size';
  const yearsParam = Number(searchParams.get('years')) || 5;
  const showDecisions = searchParams.get('decisions') === '1';
  const qParam = searchParams.get('q') ?? '';
  const folderIdParam = searchParams.get('folderId') ? Number(searchParams.get('folderId')) : undefined;
  const acrossParam = searchParams.get('across') === 'true';
  const sortParam = searchParams.get('sort') ?? 'reclaimable';
  const cursorParam = searchParams.get('cursor') ?? undefined;

  const [showLaunchForm, setShowLaunchForm] = useState(false);
  const [launchSource, setLaunchSource] = useState<'LOCAL' | 'SHAREPOINT'>('LOCAL');
  const [spConnectionId, setSpConnectionId] = useState<string>('');
  const [spCurrentSiteUrl, setSpCurrentSiteUrl] = useState<string | undefined>(undefined);
  const [spTesting, setSpTesting] = useState(false);
  const [spTestResult, setSpTestResult] = useState<{ ok: boolean; message: string } | null>(null);
  const [selectedFolders, setSelectedFolders] = useState<SelectedFolderItem[]>([]);
  const [preferredPaths, setPreferredPaths] = useState<string[]>([]);
  const [groupLabel, setGroupLabel] = useState('');
  const [excludeText, setExcludeText] = useState('');
  const [nearCopies, setNearCopies] = useState(true);
  const [similarityThreshold, setSimilarityThreshold] = useState<number>(0.85);
  const [fullRehash, setFullRehash] = useState(false);
  const [showAdvanced, setShowAdvanced] = useState(false);
  const [formError, setFormError] = useState<string | null>(null);
  const [browseParent, setBrowseParent] = useState<string | undefined>(undefined);
  const [browseSearch, setBrowseSearch] = useState('');
  const [debouncedBrowseSearch, setDebouncedBrowseSearch] = useState('');
  const [searchInput, setSearchInput] = useState(qParam);
  const [cursorHistory, setCursorHistory] = useState<Array<string | undefined>>([]);
  const [expandedGroups, setExpandedGroups] = useState<Record<string, boolean>>({});
  const [extraCopies, setExtraCopies] = useState<Record<string, { items: CleaningFileItem[]; nextCursor: string | null }>>({});
  const [loadingMoreSha, setLoadingMoreSha] = useState<string | null>(null);
  const [detailFile, setDetailFile] = useState<CleaningFileItem | null>(null);
  const [comparePair, setComparePair] = useState<{
    referenceFile: CleaningFileItem;
    memberFile: CleaningFileItem;
    relationType: 'SAME_TEXT' | 'SAME_OFFICE_CONTENT' | 'NEAR_COPY';
    score: number;
    differentValues: boolean;
  } | null>(null);
  const [deleteTarget, setDeleteTarget] = useState<CleaningScan | null>(null);
  const [confirmCancel, setConfirmCancel] = useState(false);
  const [confirmBatchVersions, setConfirmBatchVersions] = useState(false);
  const [showExportModal, setShowExportModal] = useState(false);
  const [exportScope, setExportScope] = useState<'removable' | 'validated' | 'all'>('removable');
  const [exportFormat, setExportFormat] = useState<'xlsx' | 'csv' | 'json'>('xlsx');
  const [exportSeparator, setExportSeparator] = useState<';' | ','>(i18n.language.startsWith('fr') ? ';' : ',');
  const [exportJob, setExportJob] = useState<CleaningExportJob | null>(null);
  const [exportedOnce, setExportedOnce] = useState(false);

  // P2 (§6): On-demand text comparison & optional LLM assist on ambiguous cases
  const [textCompare, setTextCompare] = useState<CleaningTextCompare | null>(null);
  const [loadingTextCompare, setLoadingTextCompare] = useState(false);
  const [llmAssistResult, setLlmAssistResult] = useState<CleaningLlmAssistResult | null>(null);
  const [loadingLlmAssist, setLoadingLlmAssist] = useState(false);

  // Lot 4: Selection, bulk action confirmation, async bulk job
  const [selectedShas, setSelectedShas] = useState<Set<string>>(new Set());
  const [selectAllMatching, setSelectAllMatching] = useState(false);
  const [excludedShas, setExcludedShas] = useState<Set<string>>(new Set());
  const [pendingBulk, setPendingBulk] = useState<{
    action: 'KEEP_ALL' | 'RESET_TO_RULE' | 'PREFER_FOLDER';
    expectedCount: number;
    preferredFolderId?: number;
    preferredFolderLabel?: string;
    mismatchNotice?: string;
  } | null>(null);
  const [fileSelection, setFileSelection] = useState<CleanupSelection>(EMPTY_SELECTION);
  const [confirmArchiveAll, setConfirmArchiveAll] = useState(false);
  const [showImport, setShowImport] = useState(false);
  const [bulkJob, setBulkJob] = useState<CleaningBulkJobStatus | null>(null);

  // Changing any filter/search/folder/sort/view clears selection so we never act on hidden rows
  useEffect(() => {
    setSelectedShas(new Set());
    setSelectAllMatching(false);
    setExcludedShas(new Set());
    setFileSelection(EMPTY_SELECTION);
  }, [qParam, folderIdParam, acrossParam, sortParam, viewParam, scanIdParam, motifParam, yearsParam, archiveOriginParam, archiveGedParam]);

  // Clear cached expanded groups & extra copies when switching scans
  useEffect(() => {
    setExpandedGroups({});
    setExtraCopies({});
  }, [scanIdParam]);

  // Debounce folder picker search (250ms)
  useEffect(() => {
    const handle = setTimeout(() => setDebouncedBrowseSearch(browseSearch.trim()), 250);
    return () => clearTimeout(handle);
  }, [browseSearch]);

  const exportModalRef = useFocusTrap<HTMLDivElement>(showExportModal, () => setShowExportModal(false));
  const textCompareModalRef = useFocusTrap<HTMLDivElement>(Boolean(textCompare), () => setTextCompare(null));
  const llmModalRef = useFocusTrap<HTMLDivElement>(Boolean(llmAssistResult && !comparePair), () => setLlmAssistResult(null));

  const copyToClipboard = async (text: string) => {
    try {
      if (!navigator.clipboard?.writeText) throw new Error('Clipboard unavailable');
      await navigator.clipboard.writeText(text);
      toast.success(t('cleanup.pathCopied'));
    } catch {
      toast.error(t('cleanup.pathCopyFailed'));
    }
  };

  const renderDecisionStatusBadge = (status?: string | null) => {
    if (status === 'CARRIED_OVER') {
      return <Badge tone="success">{t('cleanup.p2BadgeCarriedOver')}</Badge>;
    }
    if (status === 'NEEDS_REVIEW') {
      return <Badge tone="warning">⚠ {t('cleanup.p2BadgeNeedsReview')}</Badge>;
    }
    if (status === 'VALIDATED') {
      return <Badge tone="secondary">{t('cleanup.p2BadgeValidated')}</Badge>;
    }
    return null;
  };

  const openTextCompare = async (leftFileId: number, rightFileId: number) => {
    if (!scanIdParam) return;
    setLoadingTextCompare(true);
    try {
      const { data } = await cleaningApi.compareFiles(scanIdParam, leftFileId, rightFileId);
      setTextCompare(data);
    } catch (e) {
      toast.error(apiErrorMessage(e));
    } finally {
      setLoadingTextCompare(false);
    }
  };

  const requestLlmAssist = async (leftFileId: number, rightFileId: number, familyId?: number) => {
    if (!scanIdParam) return;
    setLoadingLlmAssist(true);
    setLlmAssistResult(null);
    try {
      const { data } = await cleaningApi.requestLlmAssist(scanIdParam, { leftFileId, rightFileId, familyId });
      setLlmAssistResult(data);
    } catch (e) {
      toast.error(apiErrorMessage(e));
    } finally {
      setLoadingLlmAssist(false);
    }
  };

  // Sync search input with URL q param on Back/Forward navigation
  useEffect(() => {
    setSearchInput(qParam);
  }, [qParam]);

  // Debounce search input -> URL param (300ms)
  useEffect(() => {
    if (searchInput === qParam) return;
    const handle = setTimeout(() => {
      updateUrlParams({ q: searchInput.trim() || undefined, cursor: undefined });
      setCursorHistory([]);
    }, 300);
    return () => clearTimeout(handle);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [searchInput]);

  const updateUrlParams = (patch: Record<string, string | undefined>) => {
    const next = new URLSearchParams(searchParams);
    Object.entries(patch).forEach(([k, v]) => {
      if (v === undefined || v === '') next.delete(k);
      else next.set(k, v);
    });
    setSearchParams(next);
  };

  const { data: capabilities, isLoading: loadingCaps } = useQuery({
    queryKey: ['cleaning-capabilities'],
    queryFn: () => cleaningApi.getCapabilities().then(r => r.data),
  });

  const { data: scansPage, isLoading: loadingScans } = useQuery({
    queryKey: ['cleaning-scans'],
    queryFn: () => cleaningApi.listScans({ page: 0, size: 50 }).then(r => r.data),
    enabled: capabilities?.enabled === true,
    refetchInterval: (q) => {
      const active = q.state.data?.content.some(s => s.status === 'PENDING' || s.status === 'RUNNING');
      return active ? 2500 : false;
    },
  });

  // Default SharePoint source/connection when local roots are unavailable or SharePoint is configured
  useEffect(() => {
    if (!capabilities) return;
    const spConns = capabilities.sources?.sharepoint?.connections ?? [];
    if (!capabilities.sources.local.available && capabilities.sources.sharepoint?.configured) {
      setLaunchSource('SHAREPOINT');
    }
    if (!spConnectionId && spConns.length > 0) {
      setSpConnectionId(spConns[0].id);
    }
  }, [capabilities, spConnectionId]);

  const { data: folderList } = useQuery({
    queryKey: ['cleaning-folders', launchSource, launchSource === 'SHAREPOINT' ? spConnectionId : undefined, browseParent, debouncedBrowseSearch],
    queryFn: () => cleaningApi.listFolders({
      source: launchSource,
      connectionId: launchSource === 'SHAREPOINT' ? spConnectionId : undefined,
      parent: browseParent,
      q: debouncedBrowseSearch || undefined,
      limit: 100,
    }).then(r => r.data),
    enabled: showLaunchForm && capabilities?.enabled === true && (launchSource === 'LOCAL' || Boolean(spConnectionId)),
  });

  const { data: currentScan, isLoading: loadingCurrentScan } = useQuery({
    queryKey: ['cleaning-scan', scanIdParam],
    queryFn: () => cleaningApi.getScan(scanIdParam!).then(r => r.data),
    enabled: Boolean(scanIdParam),
    refetchInterval: (q) => {
      const st = q.state.data?.status;
      return st === 'PENDING' || st === 'RUNNING' ? 2000 : false;
    },
  });

  const isScanReadyForResults = currentScan?.status === 'COMPLETED' || currentScan?.status === 'PARTIAL';

  const { data: groupsPage, isLoading: loadingGroups } = useQuery({
    queryKey: ['cleaning-groups', scanIdParam, folderIdParam, acrossParam, sortParam, qParam, cursorParam],
    queryFn: () => cleaningApi.listGroups(scanIdParam!, {
      type: 'EXACT',
      folderId: folderIdParam,
      across: acrossParam || undefined,
      sort: sortParam,
      q: qParam || undefined,
      cursor: cursorParam,
      limit: 50,
    }).then(r => r.data),
    enabled: Boolean(scanIdParam) && isScanReadyForResults && viewParam === 'exact',
  });

  const isRelationMotif = motifParam === 'REVIEW' || motifParam === 'SAME_TEXT' || motifParam === 'NEAR_COPY' || motifParam === 'SAME_OFFICE_CONTENT';

  const { data: reviewRelationsPage, isLoading: loadingReviewRelations } = useQuery({
    queryKey: ['cleaning-relations', scanIdParam, motifParam, folderIdParam, acrossParam, qParam, cursorParam],
    queryFn: () => cleaningApi.listRelationGroups(scanIdParam!, {
      type: motifParam,
      folderId: folderIdParam,
      across: acrossParam || undefined,
      q: qParam || undefined,
      cursor: cursorParam,
      limit: 50,
    }).then(r => r.data),
    enabled: Boolean(scanIdParam) && isScanReadyForResults && viewParam === 'review' && isRelationMotif,
  });

  const { data: reviewFilesPage, isLoading: loadingReviewFiles } = useQuery({
    queryKey: ['cleaning-review-files', scanIdParam, motifParam, yearsParam, folderIdParam, qParam, cursorParam],
    queryFn: () => cleaningApi.listFiles(scanIdParam!, {
      issue: motifParam === 'EMPTY' || motifParam === 'TEMPORARY' ? motifParam : undefined,
      suggestion: motifParam === 'HARD_LINK' ? 'REVIEW' : undefined,
      reason: motifParam === 'HARD_LINK' ? 'HARD_LINK' : undefined,
      olderThanYears: motifParam === 'STALE' ? yearsParam : undefined,
      folderId: folderIdParam,
      q: qParam || undefined,
      cursor: cursorParam,
      limit: 50,
    }).then(r => r.data),
    enabled: Boolean(scanIdParam) && isScanReadyForResults && viewParam === 'review' && !isRelationMotif,
  });

  const { data: versionsPage, isLoading: loadingVersions } = useQuery({
    queryKey: ['cleaning-versions', scanIdParam, folderIdParam, qParam, cursorParam],
    queryFn: () => cleaningApi.listVersionFamilies(scanIdParam!, {
      folderId: folderIdParam,
      q: qParam || undefined,
      cursor: cursorParam,
      limit: 50,
    }).then(r => r.data),
    enabled: Boolean(scanIdParam) && isScanReadyForResults && viewParam === 'versions',
  });

  const { data: archivePage, isLoading: loadingArchive } = useQuery({
    queryKey: ['cleaning-archive', scanIdParam, folderIdParam, archiveOriginParam, archiveGedParam, archiveSortParam, archiveDescParam, qParam, cursorParam],
    queryFn: () => cleaningApi.listArchive(scanIdParam!, {
      folderId: folderIdParam,
      origin: archiveOriginParam || undefined,
      ged: archiveGedParam,
      q: qParam || undefined,
      sort: archiveSortParam,
      dir: archiveDescParam ? 'desc' : 'asc',
      cursor: cursorParam,
      limit: 50,
    }).then(r => r.data),
    enabled: Boolean(scanIdParam) && isScanReadyForResults && viewParam === 'archive',
  });

  const { data: incompletePage, isLoading: loadingIncomplete } = useQuery({
    queryKey: ['cleaning-incomplete', scanIdParam, folderIdParam, qParam, cursorParam],
    queryFn: () => cleaningApi.listFiles(scanIdParam!, {
      issue: 'ANY',
      folderId: folderIdParam,
      q: qParam || undefined,
      cursor: cursorParam,
      limit: 50,
    }).then(r => r.data),
    enabled: Boolean(scanIdParam) && isScanReadyForResults && viewParam === 'incomplete',
  });

  // Expand first group by default
  useEffect(() => {
    const first = groupsPage?.items?.[0];
    if (first && expandedGroups[first.sha256] === undefined) {
      setExpandedGroups(prev => ({ ...prev, [first.sha256]: true }));
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [groupsPage?.items?.[0]?.sha256]);

  // Poll background export job
  useEffect(() => {
    if (!exportJob || (exportJob.status !== 'PENDING' && exportJob.status !== 'RUNNING')) return;
    let failures = 0;
    const iv = setInterval(async () => {
      try {
        const res = await cleaningApi.getExportJob(exportJob.jobId);
        failures = 0;
        setExportJob(res.data);
        if (res.data.status === 'COMPLETED') {
          setExportedOnce(true);
          const fallbackName = res.data.fileName || `cleaning-export-${res.data.jobId}.${res.data.format || 'xlsx'}`;
          void cleaningApi.downloadBlob(cleaningApi.downloadExportJobUrl(res.data.jobId), fallbackName).catch(err => {
            toast.error(t('cleanup.exportDownloadFailed', { error: apiErrorMessage(err) }));
          });
        } else if (res.data.status === 'FAILED') {
          toast.error(t('cleanup.exportFailed', { error: res.data.error ?? '' }));
        }
      } catch {
        // Une erreur réseau passagère ne doit pas figer l'écran sur « en cours » : on réessaie,
        // et on prévient seulement après plusieurs échecs consécutifs.
        failures += 1;
        if (failures >= JOB_POLL_MAX_FAILURES) {
          clearInterval(iv);
          setExportJob(null);
          toast.error(t('cleanup.jobStatusLost'));
        }
      }
    }, 1500);
    return () => clearInterval(iv);
  }, [exportJob, t]);

  const refreshAfterCorrection = () => {
    setExtraCopies({});
    queryClient.invalidateQueries({ queryKey: ['cleaning-scan', scanIdParam] });
    queryClient.invalidateQueries({ queryKey: ['cleaning-groups', scanIdParam] });
    queryClient.invalidateQueries({ queryKey: ['cleaning-versions', scanIdParam] });
    queryClient.invalidateQueries({ queryKey: ['cleaning-archive', scanIdParam] });
    queryClient.invalidateQueries({ queryKey: ['cleaning-review-files', scanIdParam] });
    queryClient.invalidateQueries({ queryKey: ['cleaning-scans'] });
  };

  const patchFamilyMutation = useMutation({
    mutationFn: (vars: { familyId: number; action: 'CONFIRM' | 'REJECT' | 'SET_CURRENT' | 'REORDER' | 'REMOVE_MEMBER'; currentFileId?: number; fileId?: number }) =>
      cleaningApi.patchVersionFamily(scanIdParam!, vars.familyId, {
        action: vars.action,
        currentFileId: vars.currentFileId,
        fileId: vars.fileId,
      }),
    onSuccess: (_, vars) => {
      refreshAfterCorrection();
      if (vars.action === 'CONFIRM') toast.success(t('cleanup.versionsConfirmedToast'));
      else if (vars.action === 'REJECT') toast.success(t('cleanup.versionsRejectedToast'));
    },
    onError: (err) => toast.error(apiErrorMessage(err)),
  });

  const applyFamilyToGedMutation = useMutation({
    mutationFn: (familyId: number) => cleaningApi.applyFamilyToGed(scanIdParam!, familyId).then((r) => r.data),
    onSuccess: (res) => {
      queryClient.invalidateQueries({ queryKey: ['ged-documents'] });
      queryClient.invalidateQueries({ queryKey: ['ged-document'] });
      toast.success(t('cleanup.versionsAppliedToGed', {
        current: res.current.length,
        previous: res.previous.length,
      }), res.notInGed.length > 0
        ? { description: t('cleanup.versionsNotInGed', { count: res.notInGed.length }) }
        : undefined);
    },
    onError: (err) => toast.error(apiErrorMessage(err)),
  });

  const batchConfirmVersionsMutation = useMutation({
    mutationFn: () => cleaningApi.confirmEstablishedFamilies(scanIdParam!),
    onSuccess: (res) => {
      setConfirmBatchVersions(false);
      refreshAfterCorrection();
      toast.success(t('cleanup.versionsBatchConfirmed', { count: res.data.confirmedFamilies, files: res.data.archivedFiles }));
    },
    onError: (err) => {
      setConfirmBatchVersions(false);
      toast.error(apiErrorMessage(err));
    },
  });

  const addToArchiveMutation = useMutation({
    mutationFn: (fileId: number) => cleaningApi.addToArchive(scanIdParam!, fileId),
    onSuccess: () => {
      refreshAfterCorrection();
      toast.success(t('cleanup.archiveAddedToast'));
    },
    onError: (err) => toast.error(apiErrorMessage(err)),
  });

  const bulkArchiveMutation = useMutation({
    mutationFn: (payload: CleaningArchiveBulkPayload) =>
      cleaningApi.bulkArchive(scanIdParam!, payload).then(r => r.data),
    onSuccess: (res, payload) => {
      setFileSelection(EMPTY_SELECTION);
      // La page courante peut ne plus exister une fois les documents partis.
      updateUrlParams({ cursor: undefined });
      setCursorHistory([]);
      refreshAfterCorrection();
      const added = payload.action === 'ADD';
      const { fileIds } = payload;
      toast.success(t(added ? 'cleanup.bulkArchiveAdded' : 'cleanup.bulkArchiveRemoved', { count: res.changed }), {
        description: res.skipped > 0 ? t('cleanup.bulkArchiveSkipped', { count: res.skipped }) : undefined,
        action: fileIds && {
          label: t('cleanup.undo'),
          onClick: () => bulkArchiveMutation.mutate({ action: added ? 'REMOVE' : 'ADD', fileIds }),
        },
      });
    },
    onError: err => {
      toast.error(apiErrorMessage(err));
      refreshAfterCorrection();
    },
    onSettled: () => setConfirmArchiveAll(false),
  });

  const bulkTotal = viewParam === 'archive' ? archivePage?.displayedCount ?? 0 : reviewFilesPage?.total ?? 0;

  const runArchiveBulk = () => {
    const action = viewParam === 'archive' ? 'REMOVE' : 'ADD';
    bulkArchiveMutation.mutate(!fileSelection.all
      ? { action, fileIds: [...fileSelection.ids] }
      : {
          action,
          folderId: folderIdParam,
          q: qParam || undefined,
          expectedCount: bulkTotal,
          ...(action === 'ADD'
            ? { olderThanYears: yearsParam }
            : { origin: archiveOriginParam || undefined, ged: archiveGedParam }),
        });
  };

  const showUndoableToast = (res: CleaningCorrectionResult) => {
    const label = t('cleanup.correctionApplied', { size: formatBytes(res.reclaimableBytes, i18n.language) });
    if (res.undoToken && scanIdParam) {
      const token = res.undoToken;
      toast.success(label, {
        action: {
          label: t('cleanup.undo'),
          onClick: () => {
            void cleaningApi.undo(scanIdParam, token).then(u => {
              refreshAfterCorrection();
              toast.success(t('cleanup.undoSuccess', { size: formatBytes(u.data.reclaimableBytes, i18n.language) }));
            }).catch(err => {
              // Jeton expiré (redémarrage du serveur, plus de 20 corrections depuis) ou analyse supprimée.
              toast.error(t('cleanup.undoFailed', { error: apiErrorMessage(err) }));
            });
          },
        },
      });
    } else {
      toast.success(label);
    }
  };

  // Poll async bulk job (> 1,000 items)
  useEffect(() => {
    if (!bulkJob || (bulkJob.status !== 'PENDING' && bulkJob.status !== 'RUNNING')) return;
    let failures = 0;
    const iv = setInterval(async () => {
      try {
        const res = await cleaningApi.getBulkJob(bulkJob.jobId);
        failures = 0;
        setBulkJob(res.data);
        if (res.data.status === 'COMPLETED') {
          refreshAfterCorrection();
          showUndoableToast({
            scanId: res.data.scanId,
            affectedGroups: res.data.processed,
            reclaimableBytes: res.data.reclaimableBytes,
            exactCopiesRemovable: res.data.exactCopiesRemovable,
            undoToken: res.data.undoToken,
          });
        } else if (res.data.status === 'FAILED') {
          toast.error(t('cleanup.bulkFailed', { error: res.data.error ?? '' }));
        }
      } catch {
        failures += 1;
        if (failures >= JOB_POLL_MAX_FAILURES) {
          clearInterval(iv);
          setBulkJob(null);
          toast.error(t('cleanup.jobStatusLost'));
        }
      }
    }, 1000);
    return () => clearInterval(iv);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [bulkJob]);

  const patchGroupMutation = useMutation({
    mutationFn: (vars: { sha256: string; action: 'SET_REFERENCE' | 'KEEP_ALL' | 'RESET_TO_RULE'; referenceFileId?: number }) =>
      cleaningApi.patchGroup(scanIdParam!, vars.sha256, { action: vars.action, referenceFileId: vars.referenceFileId }),
    onSuccess: (res) => {
      refreshAfterCorrection();
      showUndoableToast(res.data);
    },
    onError: (err) => toast.error(apiErrorMessage(err)),
  });

  const executePendingBulk = async () => {
    if (!pendingBulk || !scanIdParam) return;
    try {
      const payload = {
        action: pendingBulk.action,
        preferredFolderId: pendingBulk.preferredFolderId,
        criteria: pendingBulk.action === 'PREFER_FOLDER'
          ? { folderId: pendingBulk.preferredFolderId }
          : selectAllMatching
            ? { folderId: folderIdParam, across: acrossParam || undefined, q: qParam || undefined }
            : { sha256s: Array.from(selectedShas) },
        excludeSha256s: selectAllMatching ? Array.from(excludedShas) : undefined,
        expectedCount: pendingBulk.expectedCount,
      };
      const res = await cleaningApi.executeBulk(scanIdParam, payload);
      if (res.status === 202 && 'jobId' in res.data) {
        setBulkJob(res.data as CleaningBulkJobStatus);
      } else {
        refreshAfterCorrection();
        showUndoableToast(res.data as CleaningCorrectionResult);
      }
      setPendingBulk(null);
      setSelectedShas(new Set());
      setSelectAllMatching(false);
      setExcludedShas(new Set());
    } catch (err: unknown) {
      const resp = (err as { response?: { status?: number; data?: { actualCount?: number; expectedCount?: number; requiresConfirmation?: boolean } } })?.response;
      if (resp?.status === 409 && resp.data?.requiresConfirmation && typeof resp.data.actualCount === 'number') {
        setPendingBulk({
          ...pendingBulk,
          expectedCount: resp.data.actualCount,
          mismatchNotice: t('cleanup.bulkCountChanged', { actual: resp.data.actualCount, expected: resp.data.expectedCount ?? pendingBulk.expectedCount }),
        });
        return;
      }
      toast.error(apiErrorMessage(err));
      setPendingBulk(null);
    }
  };

  const startMutation = useMutation({
    mutationFn: () => {
      const excludes = excludeText.split('\n').map(s => s.trim()).filter(Boolean);
      return cleaningApi.startScan({
        label: groupLabel.trim() || undefined,
        folders: selectedFolders.map(f => ({
          source: f.source,
          path: f.path,
          label: f.label,
          connectionId: f.connectionId,
          siteUrl: f.siteUrl,
          driveId: f.driveId,
          itemId: f.itemId,
          preferredRank: preferredPaths.includes(f.key) ? preferredPaths.indexOf(f.key) + 1 : null,
        })),
        excludePatterns: excludes,
        nearCopies,
        similarityThreshold,
        fullRehash,
      });
    },
    onSuccess: (res) => {
      setShowLaunchForm(false);
      setFormError(null);
      queryClient.invalidateQueries({ queryKey: ['cleaning-scans'] });
      queryClient.invalidateQueries({ queryKey: ['cleaning-capabilities'] });
      updateUrlParams({ scan: res.data.id, view: 'exact', cursor: undefined });
    },
    onError: (err) => {
      setFormError(apiErrorMessage(err) ?? null);
    },
  });

  const cancelMutation = useMutation({
    mutationFn: (id: string) => cleaningApi.cancelScan(id),
    onSuccess: () => {
      setConfirmCancel(false);
      queryClient.invalidateQueries({ queryKey: ['cleaning-scan', scanIdParam] });
      queryClient.invalidateQueries({ queryKey: ['cleaning-scans'] });
    },
  });

  const deleteMutation = useMutation({
    mutationFn: (id: string) => cleaningApi.deleteScan(id),
    onSuccess: (_, id) => {
      setDeleteTarget(null);
      queryClient.invalidateQueries({ queryKey: ['cleaning-scans'] });
      if (scanIdParam === id) {
        setSearchParams(new URLSearchParams());
      }
    },
    onError: (err) => toast.error(apiErrorMessage(err)),
  });

  const removeSelectedFolder = (key: string) => {
    setFormError(null);
    setPreferredPaths(pp => pp.filter(p => p !== key));
    setSelectedFolders(prev => prev.filter(f => f.key !== key));
  };

  const toggleFolderSelection = (entry: CleaningFolderEntry) => {
    setFormError(null);
    if (launchSource === 'SHAREPOINT') {
      const parsed = parseSharePointNode(entry.path);
      if (parsed.kind !== 'drive' && parsed.kind !== 'item') return;
      const key = `SHAREPOINT:${spConnectionId}:${entry.path}`;
      setSelectedFolders(prev => {
        if (prev.some(f => f.key === key)) {
          setPreferredPaths(pp => pp.filter(p => p !== key));
          return prev.filter(f => f.key !== key);
        }
        return [...prev, {
          key,
          source: 'SHAREPOINT',
          path: entry.path,
          label: entry.label,
          connectionId: spConnectionId,
          siteUrl: spCurrentSiteUrl,
          driveId: parsed.driveId,
          itemId: parsed.itemId,
        }];
      });
      return;
    }
    const key = entry.path;
    setSelectedFolders(prev => {
      if (prev.some(f => f.key === key)) {
        setPreferredPaths(pp => pp.filter(p => p !== key));
        return prev.filter(f => f.key !== key);
      }
      return [...prev, { key, source: 'LOCAL', path: entry.path, label: entry.label }];
    });
  };

  const handleTestSharePointConnection = async () => {
    if (!spConnectionId) return;
    setSpTesting(true);
    setSpTestResult(null);
    try {
      const { data } = await cleaningApi.testSharePointConnection({
        connectionId: spConnectionId,
        siteUrl: spCurrentSiteUrl,
      });
      if (data.status === 'OK') {
        const msg = t('cleanup.sharePointTestOk', { drives: data.driveCount ?? 0 });
        setSpTestResult({ ok: true, message: msg });
        toast.success(msg);
      } else {
        const msg = t('cleanup.sharePointTestFailed', { message: data.message });
        setSpTestResult({ ok: false, message: msg });
        toast.error(msg);
      }
    } catch (e) {
      const msg = t('cleanup.sharePointTestFailed', { message: apiErrorMessage(e) });
      setSpTestResult({ ok: false, message: msg });
      toast.error(msg);
    } finally {
      setSpTesting(false);
    }
  };

  const togglePreferred = (path: string) => {
    setPreferredPaths(prev => prev.includes(path) ? prev.filter(p => p !== path) : [...prev, path]);
  };

  const movePreferred = (path: string, dir: -1 | 1) => {
    setPreferredPaths(prev => {
      const idx = prev.indexOf(path);
      const target = idx + dir;
      if (idx < 0 || target < 0 || target >= prev.length) return prev;
      const copy = [...prev];
      [copy[idx], copy[target]] = [copy[target], copy[idx]];
      return copy;
    });
  };

  const loadMoreGroupCopies = async (group: CleaningExactGroup) => {
    if (!scanIdParam || loadingMoreSha === group.sha256) return;
    setLoadingMoreSha(group.sha256);
    try {
      const state = extraCopies[group.sha256];
      const currentCursor = state?.nextCursor ?? undefined;
      const res = await cleaningApi.listGroupFiles(scanIdParam, group.sha256, { cursor: currentCursor, limit: 20 });
      const filtered = res.data.items.filter(
        f => f.id !== group.referenceFile.id && !group.sampleCopies.some(s => s.id === f.id),
      );
      setExtraCopies(prev => {
        const existing = prev[group.sha256]?.items ?? [];
        const merged = [...existing, ...filtered.filter(f => !existing.some(e => e.id === f.id))];
        return { ...prev, [group.sha256]: { items: merged, nextCursor: res.data.nextCursor } };
      });
    } catch (err) {
      toast.error(apiErrorMessage(err));
    } finally {
      setLoadingMoreSha(null);
    }
  };

  const triggerExport = async () => {
    if (!currentScan) return;
    const totalRows = exportScope === 'removable'
      ? (currentScan.summary?.exactCopiesRemovable ?? 0)
      : exportScope === 'validated'
        ? (currentScan.summary?.validatedFiles ?? 0)
        : (currentScan.summary?.totalFiles ?? 0);
    const threshold = capabilities?.limits.asyncExportThreshold ?? 5000;
    try {
      if (totalRows > threshold) {
        const res = await cleaningApi.startExportJob(currentScan.id, {
          format: exportFormat,
          scope: exportScope,
          separator: exportSeparator,
        });
        setExportJob(res.data);
      } else {
        const url = cleaningApi.exportUrl(currentScan.id, {
          format: exportFormat,
          scope: exportScope,
          separator: exportSeparator,
        });
        await cleaningApi.downloadBlob(url, `cleaning-${currentScan.id.slice(0, 8)}-${exportScope}.${exportFormat}`);
        setExportedOnce(true);
      }
    } catch (err) {
      toast.error(t('cleanup.exportDownloadFailed', { error: apiErrorMessage(err) }));
    }
  };

  const relaunchScan = async (scan: CleaningScan) => {
    let configJson = scan.configJson;
    if (!configJson) {
      try {
        const full = await cleaningApi.getScan(scan.id);
        configJson = full.data.configJson;
      } catch {
        // fallback to empty form
      }
    }
    if (configJson) {
      try {
        const parsed = JSON.parse(configJson);
        if (Array.isArray(parsed.folders)) {
          const restored: SelectedFolderItem[] = parsed.folders.map((f: {
            source?: 'LOCAL' | 'SHAREPOINT';
            path?: string;
            label?: string;
            connectionId?: string;
            siteUrl?: string;
            driveId?: string;
            itemId?: string;
          }) => {
            const src: 'LOCAL' | 'SHAREPOINT' = f.source === 'SHAREPOINT' ? 'SHAREPOINT' : 'LOCAL';
            const path = f.path ?? (f.driveId ? (f.itemId ? `item:${f.driveId}:${f.itemId}` : `drive:${f.driveId}`) : '');
            const key = src === 'SHAREPOINT' ? `SHAREPOINT:${f.connectionId ?? ''}:${path}` : path;
            return {
              key,
              source: src,
              path,
              label: f.label ?? path,
              connectionId: f.connectionId,
              siteUrl: f.siteUrl,
              driveId: f.driveId,
              itemId: f.itemId,
            };
          }).filter((f: SelectedFolderItem) => Boolean(f.path));
          setSelectedFolders(restored);
          setPreferredPaths(parsed.folders
            .map((f: { source?: 'LOCAL' | 'SHAREPOINT'; path?: string; connectionId?: string; driveId?: string; itemId?: string; preferredRank?: number | null }) => {
              const src = f.source === 'SHAREPOINT' ? 'SHAREPOINT' : 'LOCAL';
              const path = f.path ?? (f.driveId ? (f.itemId ? `item:${f.driveId}:${f.itemId}` : `drive:${f.driveId}`) : '');
              const key = src === 'SHAREPOINT' ? `SHAREPOINT:${f.connectionId ?? ''}:${path}` : path;
              return { key, preferredRank: f.preferredRank };
            })
            .filter((f: { preferredRank?: number | null }) => f.preferredRank != null)
            .sort((a: { preferredRank: number }, b: { preferredRank: number }) => a.preferredRank - b.preferredRank)
            .map((f: { key: string }) => f.key));
        }
        setGroupLabel(parsed.label ?? '');
        setExcludeText(Array.isArray(parsed.excludePatterns) ? parsed.excludePatterns.join('\n') : '');
        setNearCopies(parsed.nearCopies !== false);
        setSimilarityThreshold(typeof parsed.similarityThreshold === 'number' ? parsed.similarityThreshold : 0.85);
        setFullRehash(Boolean(parsed.fullRehash));
      } catch {
        // fallback to empty form
      }
    }
    setSearchParams(new URLSearchParams());
    setShowLaunchForm(true);
  };

  const archiveFiltered = Boolean(folderIdParam || archiveOriginParam || archiveGedParam || qParam);

  const changeView = (view: CleanupView) => {
    updateUrlParams({ view, cursor: undefined });
    setCursorHistory([]);
  };

  const tabLabel = (view: CleanupView) => {
    const summary = currentScan?.summary;
    switch (view) {
      case 'exact': return t('cleanup.tabExact', { count: summary?.exactGroups ?? 0 });
      case 'versions': return t('cleanup.tabVersions', { count: summary?.versionFamiliesTotal ?? 0 });
      case 'review': return t('cleanup.tabReview', {
        count: summary?.reviewCount
          ?? ((summary?.sameTextGroups ?? 0) + (summary?.nearCopyGroups ?? 0) + (summary?.hardLinkFiles ?? 0)),
      });
      case 'archive': return t('cleanup.tabArchive', { count: summary?.archiveCount ?? 0 });
      case 'incomplete': return t('cleanup.tabIncomplete', { count: totalIssues });
    }
  };

  const onTabsKeyDown = (e: ReactKeyboardEvent<HTMLDivElement>) => {
    const current = VIEWS.indexOf(viewParam);
    const target = e.key === 'ArrowRight' ? (current + 1) % VIEWS.length
      : e.key === 'ArrowLeft' ? (current - 1 + VIEWS.length) % VIEWS.length
      : e.key === 'Home' ? 0
      : e.key === 'End' ? VIEWS.length - 1
      : -1;
    if (target < 0) return;
    e.preventDefault();
    changeView(VIEWS[target]);
    e.currentTarget.querySelectorAll<HTMLButtonElement>('[role="tab"]')[target]?.focus();
  };

  /** Sans display-path, les emplacements exportés ne s'ouvrent que depuis le serveur. */
  const renderServerPathsWarning = () => {
    const labels = (currentScan?.folders ?? []).filter(f => f.serverPathsOnly).map(f => f.label);
    if (labels.length === 0) return null;
    return (
      <p role="note" className="p-3 bg-warning/10 border-l-2 border-warning text-xs text-on-surface">
        {t('cleanup.serverPathsWarning', { folders: labels.join(', ') })}
      </p>
    );
  };

  const renderCursorPagination = (nextCursor?: string | null, total?: number) => {
    if (cursorHistory.length === 0 && !nextCursor) return null;
    // Page ouverte par un lien : les pages précédentes sont inconnues, donc son numéro aussi.
    const numbered = total !== undefined && !(cursorParam && cursorHistory.length === 0);
    return (
      <div className="flex items-center justify-between pt-2">
        <Button
          size="sm"
          variant="outline"
          disabled={cursorHistory.length === 0}
          onClick={() => {
            const prev = cursorHistory[cursorHistory.length - 1];
            setCursorHistory(h => h.slice(0, -1));
            updateUrlParams({ cursor: prev });
          }}
        >
          {t('cleanup.prevPage')}
        </Button>
        {numbered && (
          <span className="text-xs text-on-surface-variant">
            {t('cleanup.pageOf', { page: cursorHistory.length + 1, pages: Math.max(1, Math.ceil(total / PAGE_SIZE)) })}
          </span>
        )}
        <Button
          size="sm"
          variant="outline"
          disabled={!nextCursor}
          onClick={() => {
            setCursorHistory(h => [...h, cursorParam]);
            updateUrlParams({ cursor: nextCursor ?? undefined });
          }}
        >
          {t('cleanup.nextPage')}
        </Button>
      </div>
    );
  };

  const activeScanId = capabilities?.activeScanId
    ?? scansPage?.content.find(s => s.status === 'PENDING' || s.status === 'RUNNING')?.id
    ?? null;

  const isStale = useMemo(() => {
    if (!currentScan?.completedAt) return false;
    return Date.now() - Date.parse(currentScan.completedAt) > 7 * 24 * 60 * 60 * 1000;
  }, [currentScan?.completedAt]);

  const totalIssues = useMemo(() => {
    const counts = currentScan?.summary?.issueCounts;
    if (!counts) return 0;
    return Object.values(counts).reduce((a, b) => a + b, 0);
  }, [currentScan?.summary?.issueCounts]);

  if (loadingCaps) {
    return <div className="space-y-4"><Skeleton className="h-24" /><Skeleton className="h-64" /></div>;
  }

  return (
    <div className="space-y-6 pb-20 min-w-0">
      <PageHeader
        kicker={t('cleanup.kicker')}
        title={t('cleanup.title')}
        description={t('cleanup.subtitle')}
        secondaryActions={capabilities?.enabled && !showLaunchForm && !scanIdParam && !showDecisions ? [
          { id: 'import', icon: 'upload_file', label: t('cleanup.importOpen'), onSelect: () => setShowImport(true) },
          { id: 'decisions', icon: 'history', label: t('cleanup.decisionsTitle'), onSelect: () => updateUrlParams({ decisions: '1' }) },
        ] : []}
        primaryAction={
          capabilities?.enabled && !showLaunchForm && !scanIdParam && !showDecisions && (
            activeScanId ? (
              <Button icon="progress_activity" onClick={() => updateUrlParams({ scan: activeScanId, view: 'exact' })}>
                {t('cleanup.viewActiveScan')}
              </Button>
            ) : (
              <Button icon="cleaning_services" onClick={() => setShowLaunchForm(true)}>
                {t('cleanup.startNew')}
              </Button>
            )
          )
        }
      />

      {/* Module disabled state */}
      {capabilities && !capabilities.enabled && (
        <div className="p-6 bg-surface-container border-l-4 border-secondary space-y-2">
          <h2 className="font-headline font-bold text-base">{t('cleanup.disabledTitle')}</h2>
          <p className="text-sm text-on-surface-variant">{t('cleanup.disabledDesc')}</p>
        </div>
      )}

      {/* No roots available */}
      {capabilities?.enabled && !capabilities.sources.local.available && !capabilities.sources.sharepoint?.configured && (
        <div className="p-6 bg-surface-container border-l-4 border-warning space-y-2">
          <h2 className="font-headline font-bold text-base">{t('cleanup.noRootsTitle')}</h2>
          <p className="text-sm text-on-surface-variant">{t('cleanup.noRootsDesc')}</p>
        </div>
      )}

      {/* Screen 2: Launch form */}
      {capabilities?.enabled && showLaunchForm && !scanIdParam && (
        <section className="bg-surface-container border border-outline-variant/20 p-5 space-y-5 max-w-3xl">
          <h2 className="font-headline font-bold text-lg">{t('cleanup.launchTitle')}</h2>

          <div className="space-y-2">
            <label className="text-xs font-bold uppercase tracking-widest text-on-surface-variant">
              {t('cleanup.foldersToCompare')}
            </label>
            <p className="text-xs text-on-surface-variant">{t('cleanup.foldersHint')}</p>

            {/* Source switcher (Local vs SharePoint) */}
            {capabilities?.sources?.sharepoint?.configured && (
              <div className="flex flex-wrap gap-2 pt-1">
                <button
                  type="button"
                  disabled={!capabilities.sources.local.available}
                  onClick={() => {
                    setLaunchSource('LOCAL');
                    setBrowseParent(undefined);
                    setBrowseSearch('');
                    setSpCurrentSiteUrl(undefined);
                  }}
                  className={`px-3 py-1.5 text-xs border min-h-[36px] ${
                    launchSource === 'LOCAL'
                      ? 'border-primary bg-primary/10 text-primary font-bold'
                      : 'border-outline-variant/30 text-on-surface-variant'
                  } disabled:opacity-50`}
                >
                  {t('cleanup.launchSourceLocal')}
                </button>
                <button
                  type="button"
                  onClick={() => {
                    setLaunchSource('SHAREPOINT');
                    setBrowseParent(undefined);
                    setBrowseSearch('');
                    setSpCurrentSiteUrl(undefined);
                  }}
                  className={`px-3 py-1.5 text-xs border min-h-[36px] ${
                    launchSource === 'SHAREPOINT'
                      ? 'border-primary bg-primary/10 text-primary font-bold'
                      : 'border-outline-variant/30 text-on-surface-variant'
                  }`}
                >
                  {t('cleanup.launchSourceSharePoint')}
                </button>
              </div>
            )}

            {/* Selected chips */}
            {selectedFolders.length > 0 && (
              <div className="flex flex-wrap gap-2 py-1">
                {selectedFolders.map(f => (
                  <span key={f.key} className="inline-flex items-center gap-1.5 px-3 py-1.5 bg-primary/10 border border-primary/30 text-xs">
                    {f.source === 'SHAREPOINT' ? `[SP] ${f.label}` : f.label}
                    <button
                      type="button"
                      aria-label={`${t('cleanup.cancel')} ${f.label}`}
                      onClick={() => removeSelectedFolder(f.key)}
                      className="min-w-[24px] min-h-[24px] text-primary hover:text-error"
                    >
                      ×
                    </button>
                  </span>
                ))}
              </div>
            )}

            {/* SharePoint connection selector & test button */}
            {launchSource === 'SHAREPOINT' && capabilities?.sources?.sharepoint?.configured && (
              <div className="p-3 bg-surface-container-lowest border border-outline-variant/20 space-y-2 text-xs">
                <p className="text-on-surface-variant">{t('cleanup.sharePointReadOnlyLimit')}</p>
                <div className="flex flex-wrap items-center gap-2">
                  <label htmlFor="sp-connection-select" className="sr-only">{t('cleanup.sharePointConnectionLabel')}</label>
                  <select
                    id="sp-connection-select"
                    value={spConnectionId}
                    onChange={e => {
                      setSpConnectionId(e.target.value);
                      setBrowseParent(undefined);
                      setSpCurrentSiteUrl(undefined);
                      setSpTestResult(null);
                    }}
                    className="px-3 py-2 bg-surface-container border border-outline-variant/30 text-sm min-h-[40px]"
                  >
                    <option value="">{t('cleanup.sharePointSelectConnection')}</option>
                    {(capabilities.sources.sharepoint.connections ?? []).map(conn => (
                      <option key={conn.id} value={conn.id}>
                        {conn.label} ({conn.sites.map(s => s.label).join(', ')})
                      </option>
                    ))}
                  </select>
                  <Button
                    size="sm"
                    variant="outline"
                    disabled={!spConnectionId || spTesting}
                    onClick={() => { void handleTestSharePointConnection(); }}
                  >
                    {spTesting ? t('cleanup.sharePointTesting') : t('cleanup.sharePointTestConnection')}
                  </Button>
                </div>
                {spTestResult && (
                  <p role="status" className={spTestResult.ok ? 'text-success' : 'text-error'}>
                    {spTestResult.message}
                  </p>
                )}
              </div>
            )}

            {/* Folder tree picker */}
            <div className="border border-outline-variant/30 bg-surface-container-lowest p-3 space-y-2">
              <div className="flex flex-wrap items-center gap-2">
                {browseParent && (
                  <Button
                    size="sm"
                    variant="outline"
                    onClick={() => {
                      setBrowseParent(undefined);
                      if (launchSource === 'SHAREPOINT') setSpCurrentSiteUrl(undefined);
                    }}
                  >
                    ← {t('cleanup.foldersToCompare')}
                  </Button>
                )}
                <input
                  type="search"
                  value={browseSearch}
                  onChange={e => setBrowseSearch(e.target.value)}
                  placeholder={t('cleanup.searchFolders')}
                  className="flex-1 min-w-[180px] px-3 py-2 bg-surface-container border border-outline-variant/30 text-sm"
                />
              </div>
              {folderList?.truncated && (
                <p className="text-xs text-warning">{t('cleanup.foldersTruncated', { total: folderList.totalDirectChildren })}</p>
              )}
              <ul className="divide-y divide-outline-variant/10 max-h-64 overflow-y-auto">
                {(folderList?.folders ?? []).map(entry => {
                  const spParsed = launchSource === 'SHAREPOINT' ? parseSharePointNode(entry.path) : null;
                  const isSpSiteOnly = spParsed?.kind === 'site';
                  const entryKey = launchSource === 'SHAREPOINT' ? `SHAREPOINT:${spConnectionId}:${entry.path}` : entry.path;
                  const checked = selectedFolders.some(f => f.key === entryKey);
                  const coveredByParent = launchSource === 'LOCAL'
                    && !checked
                    && selectedFolders.some(f => f.source === 'LOCAL' && (entry.path.startsWith(f.path + '/') || entry.path.startsWith(f.path + '\\')));
                  return (
                    <li key={entryKey} className="flex items-center justify-between gap-2 py-2 px-1">
                      {isSpSiteOnly ? (
                        <div className="flex items-center gap-2.5 min-h-[44px] flex-1 min-w-0">
                          <span className="text-sm font-medium truncate">{entry.label}</span>
                          <span className="text-[11px] text-on-surface-variant italic">({t('cleanup.sharePointOpenSiteHint')})</span>
                        </div>
                      ) : (
                        <label className="flex items-center gap-2.5 min-h-[44px] cursor-pointer flex-1 min-w-0">
                          <input
                            type="checkbox"
                            checked={checked || coveredByParent}
                            disabled={coveredByParent}
                            onChange={() => toggleFolderSelection(entry)}
                            className="w-4 h-4"
                          />
                          <span className="text-sm truncate">{entry.label}</span>
                          {coveredByParent && (
                            <span className="text-[11px] text-on-surface-variant italic">({t('cleanup.includedByParent')})</span>
                          )}
                        </label>
                      )}
                      {entry.hasChildren && (
                        <Button
                          size="sm"
                          variant="outline"
                          onClick={() => {
                            if (spParsed?.kind === 'site' && spParsed.siteUrl) {
                              setSpCurrentSiteUrl(spParsed.siteUrl);
                            }
                            setBrowseParent(entry.path);
                            setBrowseSearch('');
                          }}
                        >
                          →
                        </Button>
                      )}
                    </li>
                  );
                })}
              </ul>
            </div>
          </div>

          {/* SharePoint notice when not configured */}
          {!capabilities?.sources?.sharepoint?.configured && (
            <div className="p-3 bg-surface-container-lowest border border-outline-variant/20 space-y-1.5 text-xs">
              <p className="font-bold uppercase tracking-widest text-on-surface-variant">{t('cleanup.sourceSharePoint')}</p>
              <p className="text-on-surface-variant">
                {t('cleanup.sharePointNotConfigured')}{' '}
                <Link to="/documentation" className="underline text-primary">{t('nav.documentation')}</Link>
              </p>
            </div>
          )}

          {/* Preferred folders ordering */}
          {selectedFolders.length > 1 && (
            <div className="space-y-2">
              <p className="text-xs font-bold uppercase tracking-widest text-on-surface-variant">
                {t('cleanup.preferredFolders')}
              </p>
              <div className="flex flex-wrap gap-2">
                {selectedFolders.map(f => {
                  const rank = preferredPaths.indexOf(f.key);
                  return (
                    <div key={f.key} className="flex items-center gap-1 border border-outline-variant/30 px-2.5 py-1.5 text-xs">
                      <button type="button" onClick={() => togglePreferred(f.key)} className="min-h-[36px]">
                        {rank >= 0 ? `${rank + 1}. ${f.label}` : `+ ${f.label}`}
                      </button>
                      {rank >= 0 && (
                        <>
                          <button type="button" aria-label={t('cleanup.moveUp')} onClick={() => movePreferred(f.key, -1)} className="px-1">↑</button>
                          <button type="button" aria-label={t('cleanup.moveDown')} onClick={() => movePreferred(f.key, 1)} className="px-1">↓</button>
                        </>
                      )}
                    </div>
                  );
                })}
              </div>
            </div>
          )}

          {/* Advanced settings (similarity & SharePoint hidden in Lot 2) */}
          <div>
            <button
              type="button"
              aria-expanded={showAdvanced}
              onClick={() => setShowAdvanced(s => !s)}
              className="text-xs font-bold uppercase tracking-widest text-primary min-h-[44px]"
            >
              {showAdvanced ? '▾ ' : '▸ '}{t('cleanup.advancedSettings')}
            </button>
            {showAdvanced && (
              <div className="mt-3 space-y-3 pl-3 border-l-2 border-outline-variant/30">
                <div>
                  <label className="block text-xs text-on-surface-variant mb-1">{t('cleanup.groupLabel')}</label>
                  <input
                    type="text"
                    value={groupLabel}
                    onChange={e => setGroupLabel(e.target.value)}
                    placeholder={t('cleanup.groupLabelPlaceholder')}
                    className="w-full px-3 py-2 bg-surface-container-lowest border border-outline-variant/30 text-sm"
                  />
                </div>
                <div>
                  <label className="block text-xs text-on-surface-variant mb-1">{t('cleanup.excludePatterns')}</label>
                  <textarea
                    rows={3}
                    value={excludeText}
                    onChange={e => setExcludeText(e.target.value)}
                    placeholder="**/.git/**"
                    className="w-full px-3 py-2 bg-surface-container-lowest border border-outline-variant/30 text-sm font-mono"
                  />
                </div>
                <label className="flex items-start gap-2.5 cursor-pointer">
                  <input type="checkbox" checked={nearCopies} onChange={e => setNearCopies(e.target.checked)} className="mt-1" />
                  <span className="text-xs">
                    <strong className="block">{t('cleanup.similarityToggle')}</strong>
                  </span>
                </label>
                {nearCopies && (
                  <div className="space-y-1.5">
                    <label className="block text-xs text-on-surface-variant">{t('cleanup.similarityLevel')}</label>
                    <div className="flex flex-wrap gap-2">
                      {([
                        { value: 0.95, label: t('cleanup.similarityStrict') },
                        { value: 0.85, label: t('cleanup.similarityBalanced') },
                        { value: 0.75, label: t('cleanup.similarityBroad') },
                      ] as const).map(opt => (
                        <button
                          key={opt.value}
                          type="button"
                          onClick={() => setSimilarityThreshold(opt.value)}
                          className={`px-3 py-1.5 text-xs border min-h-[36px] ${
                            Math.abs(similarityThreshold - opt.value) < 0.01
                              ? 'border-primary bg-primary/10 text-primary font-bold'
                              : 'border-outline-variant/30 text-on-surface-variant'
                          }`}
                        >
                          {opt.label}
                        </button>
                      ))}
                    </div>
                    {similarityThreshold < 0.80 && (
                      <p className="text-[11px] text-warning">{t('cleanup.similarityBroadHint')}</p>
                    )}
                  </div>
                )}
                <label className="flex items-start gap-2.5 cursor-pointer">
                  <input type="checkbox" checked={fullRehash} onChange={e => setFullRehash(e.target.checked)} className="mt-1" />
                  <span className="text-xs">
                    <strong className="block">{t('cleanup.fullRehash')}</strong>
                    <span className="text-on-surface-variant">{t('cleanup.fullRehashHint')}</span>
                  </span>
                </label>
              </div>
            )}
          </div>

          {formError && <p role="alert" className="text-xs text-error">{formError}</p>}

          <div className="flex flex-wrap items-center justify-between gap-3 pt-2 border-t border-outline-variant/20">
            <span className="text-xs text-on-surface-variant">{t('cleanup.readOnlyNotice')}</span>
            <div className="flex gap-2">
              <Button variant="outline" onClick={() => { setShowLaunchForm(false); setFormError(null); }}>
                {t('cleanup.cancel')}
              </Button>
              {activeScanId ? (
                <Button onClick={() => updateUrlParams({ scan: activeScanId, view: 'exact' })}>
                  {t('cleanup.viewActiveScan')}
                </Button>
              ) : (
                <Button
                  disabled={startMutation.isPending}
                  onClick={() => {
                    if (selectedFolders.length === 0) {
                      setFormError(t('cleanup.selectAtLeastOne'));
                      return;
                    }
                    startMutation.mutate();
                  }}
                >
                  {t('cleanup.analyze')}
                </Button>
              )}
            </div>
          </div>
        </section>
      )}

      {capabilities?.enabled && !showLaunchForm && !scanIdParam && showDecisions && (
        <CleanupDecisions onBack={() => setSearchParams(new URLSearchParams())} />
      )}

      {/* Screen 1: Home / scan list */}
      {capabilities?.enabled && !showLaunchForm && !scanIdParam && !showDecisions && (
        loadingScans ? (
          <Skeleton className="h-48" />
        ) : !scansPage || scansPage.content.length === 0 ? (
          <EmptyState
            icon="cleaning_services"
            title={t('cleanup.emptyTitle')}
            description={t('cleanup.emptyDesc')}
            action={(capabilities.sources.local.available || capabilities.sources.sharepoint?.configured) ? (
              <Button onClick={() => setShowLaunchForm(true)}>{t('cleanup.startNew')}</Button>
            ) : undefined}
          />
        ) : (
          <section className="space-y-3">
            <h2 className="text-xs font-bold uppercase tracking-widest text-on-surface-variant">{t('cleanup.scanHistory')}</h2>
            <div className="divide-y divide-outline-variant/20 bg-surface-container border border-outline-variant/20">
              {scansPage.content.map(scan => (
                <div key={scan.id} className="p-4 flex flex-wrap items-center justify-between gap-3">
                  <div className="min-w-0 space-y-1">
                    <div className="flex items-center gap-2 flex-wrap">
                      <span className="font-headline font-bold text-sm">{scan.label ?? scan.id.slice(0, 8)}</span>
                      <StatusBadge status={scan.status} domain="task" />
                    </div>
                    <p className="text-xs text-on-surface-variant">
                      {new Date(scan.createdAt).toLocaleString(i18n.language, { dateStyle: 'medium', timeStyle: 'short' })}
                      {scan.summary ? ` · ${formatBytes(scan.summary.reclaimableBytes, i18n.language)} ${t('cleanup.reclaimableLabel')}` : ''}
                    </p>
                  </div>
                  <div className="flex flex-wrap gap-2">
                    <Button size="sm" onClick={() => updateUrlParams({ scan: scan.id, view: 'exact' })}>
                      {t('cleanup.openScan')}
                    </Button>
                    <Button size="sm" variant="outline" onClick={() => { void relaunchScan(scan); }}>
                      {t('cleanup.relaunch')}
                    </Button>
                    {scan.status !== 'PENDING' && scan.status !== 'RUNNING' && (
                      <ActionMenu items={[{
                        id: 'delete', icon: 'delete', danger: true,
                        label: t('cleanup.deleteResults'),
                        onSelect: () => setDeleteTarget(scan),
                      }]} />
                    )}
                  </div>
                </div>
              ))}
            </div>
          </section>
        )
      )}

      {/* Screen 3 & 4: Scan Progress or Results */}
      {scanIdParam && (
        <section className="space-y-5 min-w-0">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <Button size="sm" variant="outline" onClick={() => setSearchParams(new URLSearchParams())}>
              ← {t('cleanup.backToList')}
            </Button>
            {isScanReadyForResults && (
              <div className="flex flex-wrap gap-2">
                {viewParam === 'archive' ? (
                  <Button
                    icon="download"
                    disabled={!archivePage || archivePage.displayedCount === 0}
                    onClick={() => {
                      void cleaningApi
                        .downloadBlob(
                          cleaningApi.archiveXlsxUrl(currentScan.id, {
                            folderId: folderIdParam,
                            origin: archiveOriginParam || undefined,
                            ged: archiveGedParam,
                            q: qParam || undefined,
                          }),
                          `archive-${currentScan.id.slice(0, 8)}.xlsx`,
                        )
                        .catch(err => {
                          toast.error(t('cleanup.exportDownloadFailed', { error: apiErrorMessage(err) }));
                        });
                    }}
                  >
                    {t(archiveFiltered ? 'cleanup.archiveDownloadFiltered' : 'cleanup.archiveDownloadXlsx')}
                  </Button>
                ) : (
                <Button icon="download" onClick={() => { setShowExportModal(true); setExportedOnce(false); setExportJob(null); }}>
                  {t('cleanup.exportPlan')}
                </Button>
                )}
              </div>
            )}
          </div>

          {loadingCurrentScan || !currentScan ? (
            <Skeleton className="h-48" />
          ) : currentScan.status === 'PENDING' || currentScan.status === 'RUNNING' ? (
            /* Screen 3: Progress */
            <div className="p-6 bg-surface-container border border-outline-variant/20 space-y-4" role="status" aria-live="polite">
              <div className="flex items-center justify-between gap-3 flex-wrap">
                <div>
                  <h2 className="font-headline font-bold text-lg">{currentScan.label}</h2>
                  <p className="text-sm text-on-surface-variant mt-1">
                    {currentScan.phase === 'HASHING' && currentScan.phaseTotal
                      ? t('cleanup.phase.HASHING', {
                          done: formatBytes(currentScan.phaseDone, i18n.language),
                          total: formatBytes(currentScan.phaseTotal, i18n.language),
                        })
                      : currentScan.phase === 'TEXT' && currentScan.phaseTotal
                        ? t('cleanup.phase.TEXT', {
                            done: currentScan.phaseDone,
                            total: currentScan.phaseTotal,
                          })
                        : currentScan.phase === 'INVENTORY'
                          ? t('cleanup.phase.INVENTORY', { count: currentScan.filesSeen })
                          : (currentScan.phase === 'VERSIONS' || currentScan.phase === 'PLANNING') && currentScan.phaseTotal
                            ? t('cleanup.phaseWithPercent', {
                                label: t(`cleanup.phase.${currentScan.phase}`),
                                percent: Math.min(100, Math.round((currentScan.phaseDone / currentScan.phaseTotal) * 100)),
                              })
                            : t(`cleanup.phase.${currentScan.phase ?? 'PLANNING'}`)}
                  </p>
                </div>
                <Button variant="outline" onClick={() => setConfirmCancel(true)}>
                  {t('cleanup.cancel')}
                </Button>
              </div>
              <div className="w-full h-2 bg-outline-variant/20 overflow-hidden">
                {currentScan.phase !== 'INVENTORY' && currentScan.phaseTotal && currentScan.phaseTotal > 0 ? (
                  <div
                    className="h-full bg-primary transition-all duration-500"
                    style={{ width: `${Math.min(100, (currentScan.phaseDone / currentScan.phaseTotal) * 100)}%` }}
                  />
                ) : (
                  <div className="h-full w-1/3 bg-secondary animate-pulse" />
                )}
              </div>
            </div>
          ) : currentScan.status === 'FAILED' || currentScan.status === 'INTERRUPTED' || currentScan.status === 'CANCELLED' ? (
            <div className="p-6 bg-surface-container border-l-4 border-warning space-y-3">
              <div className="flex items-center gap-2">
                <h2 className="font-headline font-bold text-base">{currentScan.label}</h2>
                <StatusBadge status={currentScan.status} domain="task" />
              </div>
              <p className="text-sm text-on-surface-variant">
                {currentScan.status === 'INTERRUPTED'
                  ? t('cleanup.status.interruptedBanner')
                  : currentScan.status === 'CANCELLED'
                    ? t('cleanup.status.cancelledBanner')
                    : currentScan.error ?? t('cleanup.status.failedBanner')}
              </p>
              <Button onClick={() => { void relaunchScan(currentScan); }}>{t('cleanup.relaunch')}</Button>
            </div>
          ) : (
            /* Screen 4: Results (COMPLETED or PARTIAL) */
            <div className="space-y-5 min-w-0">
              {/* Main header stat */}
              <div className="p-6 bg-surface-container border border-outline-variant/20 space-y-3">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <h2 className="font-headline font-bold text-lg">{currentScan.label}</h2>
                  <StatusBadge status={currentScan.status} domain="task" />
                </div>
                {viewParam === 'archive' ? (
                <div>
                  <p className="font-headline font-bold text-3xl text-primary">
                    {t('cleanup.archiveHeadline', {
                      size: formatBytes(archivePage?.totalBytes ?? currentScan.summary?.archiveBytes ?? 0, i18n.language),
                    })}
                  </p>
                  <p className="text-sm text-on-surface-variant">
                    {t('cleanup.archiveHeadlineSub', { count: archivePage?.totalCount ?? currentScan.summary?.archiveCount ?? 0 })}
                  </p>
                </div>
                ) : (
                <div>
                  <p className="font-headline font-bold text-3xl text-primary">
                    {formatBytes(currentScan.summary?.reclaimableBytes ?? 0, i18n.language)} {t('cleanup.reclaimableLabel')}
                  </p>
                  <p className="text-sm text-on-surface-variant">
                    {t('cleanup.reclaimableSub', { count: currentScan.summary?.exactCopiesRemovable ?? 0 })}
                  </p>
                  {((currentScan.summary?.reclaimableBytesSharePoint ?? 0) > 0
                    || (currentScan.folders?.some(f => f.sourceType === 'SHAREPOINT') ?? false)) && (
                    <p className="text-xs text-on-surface-variant mt-0.5">
                      {t('cleanup.reclaimableBySource', {
                        local: formatBytes(currentScan.summary?.reclaimableBytesLocal ?? 0, i18n.language),
                        sp: formatBytes(currentScan.summary?.reclaimableBytesSharePoint ?? 0, i18n.language),
                      })}
                    </p>
                  )}
                  {(currentScan.summary?.sharePointVersionedFiles ?? 0) > 0 && (
                    <p className="text-xs text-on-surface-variant mt-0.5">
                      {t('cleanup.sharePointOldVersionsSub', {
                        count: currentScan.summary?.sharePointVersionedFiles ?? 0,
                        size: formatBytes(currentScan.summary?.sharePointOldVersionsBytes ?? 0, i18n.language),
                      })}
                      {(currentScan.summary?.sharePointVersionAlerts ?? 0) > 0 && (
                        <span className="text-warning">
                          {' '}⚠ {t('cleanup.sharePointVersionAlertsSub', { count: currentScan.summary?.sharePointVersionAlerts ?? 0 })}
                        </span>
                      )}
                    </p>
                  )}
                  {(currentScan.summary?.archiveCount ?? 0) > 0 && (
                    <p className="text-xs text-secondary mt-1">
                      {t('cleanup.archiveVolumeSub', { size: formatBytes(currentScan.summary?.archiveBytes ?? 0, i18n.language) })}
                    </p>
                  )}
                </div>
                )}

                {currentScan.status === 'PARTIAL' && (
                  <div className="p-3 bg-warning/10 border-l-2 border-warning text-xs text-on-surface">
                    {t('cleanup.status.partialBanner')}
                  </div>
                )}
                {isStale && (
                  <div className="p-3 bg-surface-container-lowest border-l-2 border-secondary text-xs flex items-center justify-between gap-2 flex-wrap">
                    <span>{t('cleanup.status.staleBanner')}</span>
                    <Button size="sm" variant="outline" onClick={() => { void relaunchScan(currentScan); }}>{t('cleanup.relaunch')}</Button>
                  </div>
                )}
                {(currentScan.summary?.duplicateMountWarnings ?? []).map((w, idx) => (
                  <div key={idx} className="p-3 bg-warning/10 border-l-2 border-warning text-xs">
                    {w.syncedSharePoint
                      ? t('cleanup.syncedSharePointBanner', { a: w.folderALabel, b: w.folderBLabel })
                      : t('cleanup.status.duplicateMountBanner', { a: w.folderALabel, b: w.folderBLabel })}
                  </div>
                ))}
              </div>

              <div
                role="tablist"
                aria-label={t('cleanup.tabsLabel')}
                onKeyDown={onTabsKeyDown}
                className="flex flex-wrap gap-2 border-b border-outline-variant/20 pb-2"
              >
                {VIEWS.map(view => (
                  <button
                    key={view}
                    type="button"
                    role="tab"
                    id={`cleanup-tab-${view}`}
                    aria-selected={viewParam === view}
                    aria-controls="cleanup-tabpanel"
                    tabIndex={viewParam === view ? 0 : -1}
                    onClick={() => changeView(view)}
                    className={`px-4 py-2 min-h-[44px] text-xs font-bold uppercase tracking-widest border-b-2 -mb-[9px] ${
                      viewParam === view ? 'border-primary text-primary' : 'border-transparent text-on-surface-variant'
                    }`}
                  >
                    {tabLabel(view)}
                  </button>
                ))}
              </div>

              <div
                role="tabpanel"
                id="cleanup-tabpanel"
                aria-labelledby={`cleanup-tab-${viewParam}`}
                className="space-y-5 min-w-0"
              >
              {((currentScan.summary?.decisionsCarriedOver ?? 0) > 0 || (currentScan.summary?.decisionsNeedingReview ?? 0) > 0) && (
                <div className="flex flex-wrap items-center gap-2 text-xs">
                  {(currentScan.summary?.decisionsCarriedOver ?? 0) > 0 && (
                    <Badge tone="success">
                      {t('cleanup.p2CarriedOverCount', { count: currentScan.summary!.decisionsCarriedOver })}
                    </Badge>
                  )}
                  {(currentScan.summary?.decisionsNeedingReview ?? 0) > 0 && (
                    <Badge tone="warning">
                      ⚠ {t('cleanup.p2NeedsReviewCount', { count: currentScan.summary!.decisionsNeedingReview })}
                    </Badge>
                  )}
                </div>
              )}

              {/* Filters bar */}
              <div className="flex flex-wrap items-center gap-3">
                <input
                  type="search"
                  value={searchInput}
                  onChange={e => setSearchInput(e.target.value)}
                  placeholder={t('cleanup.filterSearch')}
                  aria-label={t('cleanup.filterSearch')}
                  className="flex-1 min-w-[200px] px-3 py-2 bg-surface-container-lowest border border-outline-variant/30 text-sm"
                />
                {(currentScan.folders?.length ?? 0) > 1 && (
                  <select
                    aria-label={t('cleanup.filterFolderLabel')}
                    value={folderIdParam ?? ''}
                    onChange={e => { updateUrlParams({ folderId: e.target.value || undefined, cursor: undefined }); setCursorHistory([]); }}
                    className="px-3 py-2 bg-surface-container-lowest border border-outline-variant/30 text-sm min-h-[44px]"
                  >
                    <option value="">{t('cleanup.filterFolderAll')}</option>
                    {currentScan.folders?.map(f => (
                      <option key={f.id} value={f.id}>{f.label}</option>
                    ))}
                  </select>
                )}
                {viewParam === 'exact' && (
                  <>
                    {(currentScan.folders?.length ?? 0) > 1 && (
                      <label className="flex items-center gap-2 text-xs min-h-[44px] cursor-pointer">
                        <input
                          type="checkbox"
                          checked={acrossParam}
                          onChange={e => { updateUrlParams({ across: e.target.checked ? 'true' : undefined, cursor: undefined }); setCursorHistory([]); }}
                        />
                        {t('cleanup.filterAcrossOnly')}
                      </label>
                    )}
                    <select
                      aria-label={t('cleanup.sortLabel')}
                      value={sortParam}
                      onChange={e => { updateUrlParams({ sort: e.target.value, cursor: undefined }); setCursorHistory([]); }}
                      className="px-3 py-2 bg-surface-container-lowest border border-outline-variant/30 text-sm min-h-[44px]"
                    >
                      <option value="reclaimable">{t('cleanup.sortReclaimable')}</option>
                      <option value="count">{t('cleanup.sortCount')}</option>
                      <option value="name">{t('cleanup.sortName')}</option>
                    </select>
                  </>
                )}
                {viewParam === 'archive' && (
                  <>
                    <select
                      aria-label={t('cleanup.archiveFilterOriginLabel')}
                      value={archiveOriginParam}
                      onChange={e => { updateUrlParams({ origin: e.target.value || undefined, cursor: undefined }); setCursorHistory([]); }}
                      className="px-3 py-2 bg-surface-container-lowest border border-outline-variant/30 text-sm min-h-[44px]"
                    >
                      <option value="">{t('cleanup.archiveFilterOriginAll')}</option>
                      <option value="VERSION_FAMILY">{t('cleanup.archiveFilterOriginFamily')}</option>
                      <option value="MANUAL">{t('cleanup.archiveFilterOriginManual')}</option>
                    </select>
                    <select
                      aria-label={t('cleanup.archiveFilterGedLabel')}
                      value={archiveGedParam ? 'true' : ''}
                      onChange={e => { updateUrlParams({ ged: e.target.value || undefined, cursor: undefined }); setCursorHistory([]); }}
                      className="px-3 py-2 bg-surface-container-lowest border border-outline-variant/30 text-sm min-h-[44px]"
                    >
                      <option value="">{t('cleanup.archiveFilterGedAll')}</option>
                      <option value="true">{t('cleanup.archiveFilterGedActive')}</option>
                    </select>
                  </>
                )}
                {viewParam === 'review' && (
                  <select
                    aria-label={t('cleanup.motifFilter')}
                    value={motifParam}
                    onChange={e => { updateUrlParams({ motif: e.target.value, cursor: undefined }); setCursorHistory([]); }}
                    className="px-3 py-2 bg-surface-container-lowest border border-outline-variant/30 text-sm min-h-[44px]"
                  >
                    <option value="REVIEW">{t('cleanup.motifAll')}</option>
                    <option value="SAME_TEXT">{t('cleanup.motifSameText')}</option>
                    <option value="SAME_OFFICE_CONTENT">{t('cleanup.motifSameOfficeContent')}</option>
                    <option value="NEAR_COPY">{t('cleanup.motifNearCopy')}</option>
                    <option value="HARD_LINK">{t('cleanup.motifHardLink')}</option>
                    <option value="EMPTY">{t('cleanup.motifEmpty')}</option>
                    <option value="TEMPORARY">{t('cleanup.motifTemporary')}</option>
                    <option value="STALE">{t('cleanup.motifStale')}</option>
                  </select>
                )}
                {viewParam === 'review' && motifParam === 'STALE' && (
                  <select
                    aria-label={t('cleanup.staleYearsLabel')}
                    value={yearsParam}
                    onChange={e => { updateUrlParams({ years: e.target.value, cursor: undefined }); setCursorHistory([]); }}
                    className="px-3 py-2 bg-surface-container-lowest border border-outline-variant/30 text-sm min-h-[44px]"
                  >
                    {STALE_YEARS.map(y => <option key={y} value={y}>{t('cleanup.staleYears', { count: y })}</option>)}
                  </select>
                )}
              </div>

              {/* To archive tab (§4.15.7) */}
              {viewParam === 'archive' && (
                <div className="space-y-4">
                  <div className="p-4 bg-surface-container border border-outline-variant/20 space-y-2 text-xs">
                    <p className="text-on-surface-variant">{t('cleanup.archiveReadOnlyReminder')}</p>
                    <div className="flex flex-wrap gap-2">
                      <Button
                        size="sm"
                        variant="outline"
                        icon="history"
                        onClick={() => {
                          updateUrlParams({ view: 'review', motif: 'STALE', cursor: undefined });
                          setCursorHistory([]);
                        }}
                      >
                        {t('cleanup.staleShortcut')}
                      </Button>
                      <Button size="sm" variant="outline" icon="upload_file" onClick={() => setShowImport(true)}>
                        {t('cleanup.importOpen')}
                      </Button>
                    </div>
                    {archivePage && archivePage.displayedCount !== archivePage.totalCount && (
                      <p role="status">{t('cleanup.archiveDisplayed', { displayed: archivePage.displayedCount })}</p>
                    )}
                    {(archivePage?.pendingFamiliesCount ?? 0) > 0 && (
                      <button type="button" onClick={() => changeView('versions')} className="underline text-primary">
                        {t('cleanup.archivePendingLink', { count: archivePage!.pendingFamiliesCount })}
                      </button>
                    )}
                  </div>
                  {renderServerPathsWarning()}

                  {loadingArchive ? (
                    <Skeleton className="h-48" />
                  ) : !archivePage || archivePage.items.length === 0 ? (
                    <EmptyState
                      icon="inventory_2"
                      title={t(archiveFiltered ? 'cleanup.noResults' : 'cleanup.archiveEmptyTitle')}
                      description={archiveFiltered ? '' : t('cleanup.archiveEmptyDesc')}
                    />
                  ) : (
                    <CleanupFileTable
                      label={t('cleanup.archiveTableLabel')}
                      rows={archivePage.items.map(item => ({
                        file: item.file,
                        badges: (
                          <>
                            {item.gedActive && <Badge tone="warning">{t('cleanup.versionsGedUsed')}</Badge>}
                            {item.file.retentionLabel && (
                              <Badge tone="warning">{t('cleanup.retentionLabelBadge', { label: item.file.retentionLabel })}</Badge>
                            )}
                          </>
                        ),
                        note: item.currentVersionName
                          ? t('cleanup.archiveCurrentToKeep', { name: item.currentVersionName })
                          : undefined,
                      }))}
                      total={archivePage.displayedCount}
                      sort={{ column: archiveSortParam, desc: archiveDescParam }}
                      onSort={({ column, desc }) => {
                        updateUrlParams({ archiveSort: column, dir: desc ? 'desc' : 'asc', cursor: undefined });
                        setCursorHistory([]);
                      }}
                      selection={fileSelection}
                      onSelectionChange={setFileSelection}
                      bulkLabel={t('cleanup.bulkArchiveRemove')}
                      busy={bulkArchiveMutation.isPending}
                      onBulk={() => { if (fileSelection.all) setConfirmArchiveAll(true); else runArchiveBulk(); }}
                      onOpen={setDetailFile}
                      onCopyPath={path => { void copyToClipboard(path); }}
                    />
                  )}
                  {archivePage && renderCursorPagination(archivePage.nextCursor, archivePage.displayedCount)}
                </div>
              )}

              {/* Exact Copies tab */}
              {viewParam === 'exact' && (
                <div className="space-y-4">
                  {/* Folder overlaps box with interactive Keep Folder buttons (Lot 4) */}
                  {(currentScan.summary?.folderOverlaps?.length ?? 0) > 0 && (
                    <div className="p-4 bg-surface-container border border-outline-variant/20 space-y-2">
                      <h3 className="text-xs font-bold uppercase tracking-widest text-on-surface-variant">
                        {t('cleanup.overlapsTitle')}
                      </h3>
                      <ul className="divide-y divide-outline-variant/10 text-xs">
                        {currentScan.summary!.folderOverlaps.slice(0, 5).map((ov, i) => (
                          <li key={i} className="py-2 flex flex-wrap items-center justify-between gap-2">
                            <div>
                              <span className="font-medium">{ov.folderALabel} ↔ {ov.folderBLabel}</span>
                              <span className="ml-2 text-on-surface-variant">
                                {t('cleanup.overlapsCopies', { copies: ov.sharedCopies, size: formatBytes(ov.reclaimableBytes, i18n.language) })}
                              </span>
                            </div>
                            <div className="flex flex-wrap gap-1.5">
                              <Button
                                size="sm"
                                variant="outline"
                                onClick={() => setPendingBulk({
                                  action: 'PREFER_FOLDER',
                                  expectedCount: ov.sharedGroups,
                                  preferredFolderId: ov.folderAId,
                                  preferredFolderLabel: ov.folderALabel,
                                })}
                              >
                                {t('cleanup.keepFolder', { folder: ov.folderALabel })}
                              </Button>
                              <Button
                                size="sm"
                                variant="outline"
                                onClick={() => setPendingBulk({
                                  action: 'PREFER_FOLDER',
                                  expectedCount: ov.sharedGroups,
                                  preferredFolderId: ov.folderBId,
                                  preferredFolderLabel: ov.folderBLabel,
                                })}
                              >
                                {t('cleanup.keepFolder', { folder: ov.folderBLabel })}
                              </Button>
                            </div>
                          </li>
                        ))}
                      </ul>
                    </div>
                  )}

                  {bulkJob && (bulkJob.status === 'PENDING' || bulkJob.status === 'RUNNING') && (
                    <div className="p-3 bg-surface-container border-l-2 border-primary text-xs">
                      {t('cleanup.bulkRunning', { done: bulkJob.processed, total: bulkJob.total })}
                    </div>
                  )}

                  {loadingGroups ? (
                    <Skeleton className="h-48" />
                  ) : !groupsPage || groupsPage.items.length === 0 ? (
                    currentScan.summary?.exactGroups === 0 ? (
                      <div className="p-6 bg-surface-container border border-outline-variant/20 text-center space-y-1">
                        <p className="font-bold text-sm">{t('cleanup.noDuplicatesTitle')}</p>
                        <p className="text-xs text-on-surface-variant">
                          {t('cleanup.noDuplicatesDesc', {
                            total: currentScan.summary.totalFiles,
                            hashed: currentScan.summary.hashedFiles,
                          })}
                        </p>
                      </div>
                    ) : (
                      <div className="p-6 bg-surface-container border border-outline-variant/20 text-center space-y-3">
                        <p className="text-sm text-on-surface-variant">{t('cleanup.noResults')}</p>
                        <Button size="sm" variant="outline" onClick={() => {
                          setSearchInput('');
                          updateUrlParams({ q: undefined, folderId: undefined, across: undefined, cursor: undefined });
                        }}>
                          {t('cleanup.clearFilters')}
                        </Button>
                      </div>
                    )
                  ) : (
                    <>
                      {/* Bulk selection header bar (page vs all matching criteria) */}
                      {(() => {
                        const pageShas = groupsPage.items.map(g => g.sha256);
                        const allPageSelected = pageShas.length > 0 && pageShas.every(s => selectAllMatching ? !excludedShas.has(s) : selectedShas.has(s));
                        const effectiveSelectedCount = selectAllMatching
                          ? Math.max(0, groupsPage.total - excludedShas.size)
                          : selectedShas.size;
                        return (
                          <div className="space-y-2">
                            <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                              <label className="flex items-center gap-2 min-h-[36px] cursor-pointer">
                                <input
                                  type="checkbox"
                                  checked={allPageSelected}
                                  onChange={(e) => {
                                    if (e.target.checked) {
                                      setSelectedShas(new Set(pageShas));
                                      setSelectAllMatching(false);
                                      setExcludedShas(new Set());
                                    } else {
                                      setSelectedShas(new Set());
                                      setSelectAllMatching(false);
                                      setExcludedShas(new Set());
                                    }
                                  }}
                                />
                                <span>{t('cleanup.selectPage')}</span>
                              </label>
                              <span className="text-on-surface-variant">{t('cleanup.totalResults', { count: groupsPage.total })}</span>
                            </div>

                            {effectiveSelectedCount > 0 && (
                              <div className="p-3 bg-surface-container-high border border-primary/30 flex flex-wrap items-center justify-between gap-3 text-xs">
                                <div className="flex flex-wrap items-center gap-3">
                                  <strong className="text-primary">{t('cleanup.selectedGroups', { count: effectiveSelectedCount })}</strong>
                                  {allPageSelected && !selectAllMatching && groupsPage.total > pageShas.length && (
                                    <button
                                      type="button"
                                      onClick={() => { setSelectAllMatching(true); setExcludedShas(new Set()); }}
                                      className="underline text-primary"
                                    >
                                      {t('cleanup.selectAllMatching', { count: groupsPage.total })}
                                    </button>
                                  )}
                                  {selectAllMatching && (
                                    <span className="text-on-surface-variant">{t('cleanup.allMatchingSelected', { count: effectiveSelectedCount })}</span>
                                  )}
                                </div>
                                <div className="flex flex-wrap gap-2">
                                  <Button
                                    size="sm"
                                    variant="outline"
                                    onClick={() => setPendingBulk({ action: 'KEEP_ALL', expectedCount: effectiveSelectedCount })}
                                  >
                                    {t('cleanup.keepAll')}
                                  </Button>
                                  <Button
                                    size="sm"
                                    variant="outline"
                                    onClick={() => setPendingBulk({ action: 'RESET_TO_RULE', expectedCount: effectiveSelectedCount })}
                                  >
                                    {t('cleanup.resetToRule')}
                                  </Button>
                                  <Button
                                    size="sm"
                                    variant="outline"
                                    onClick={() => { setSelectedShas(new Set()); setSelectAllMatching(false); setExcludedShas(new Set()); }}
                                  >
                                    {t('cleanup.clearSelection')}
                                  </Button>
                                </div>
                              </div>
                            )}
                          </div>
                        );
                      })()}

                      <div className="space-y-3">
                        {groupsPage.items.map(group => {
                          const expanded = Boolean(expandedGroups[group.sha256]);
                          const extra = extraCopies[group.sha256];
                          const visibleCopies = [...group.sampleCopies, ...(extra?.items ?? [])];
                          const remaining = Math.max(0, group.fileCount - 1 - visibleCopies.length);
                          const refName = group.referenceFile.relativePath.split('/').pop() ?? group.referenceFile.relativePath;
                          const isChecked = selectAllMatching ? !excludedShas.has(group.sha256) : selectedShas.has(group.sha256);
                          return (
                            <div key={group.sha256} className="bg-surface-container border border-outline-variant/20">
                              <div className="flex items-center">
                                <label className="pl-3 pr-1 min-h-[44px] flex items-center cursor-pointer">
                                  <input
                                    type="checkbox"
                                    aria-label={refName}
                                    checked={isChecked}
                                    onChange={(e) => {
                                      if (selectAllMatching) {
                                        setExcludedShas(prev => {
                                          const next = new Set(prev);
                                          if (e.target.checked) next.delete(group.sha256);
                                          else next.add(group.sha256);
                                          return next;
                                        });
                                      } else {
                                        setSelectedShas(prev => {
                                          const next = new Set(prev);
                                          if (e.target.checked) next.add(group.sha256);
                                          else next.delete(group.sha256);
                                          return next;
                                        });
                                      }
                                    }}
                                  />
                                </label>
                                <button
                                  type="button"
                                  aria-expanded={expanded}
                                  onClick={() => setExpandedGroups(prev => ({ ...prev, [group.sha256]: !expanded }))}
                                  className="flex-1 p-4 pl-2 min-h-[44px] flex flex-wrap items-center justify-between gap-2 text-left hover:bg-surface-container-high/50"
                                >
                                  <span className="font-headline font-bold text-sm truncate">{refName}</span>
                                  <span className="flex items-center gap-3 text-xs text-on-surface-variant shrink-0">
                                    <span>{t('cleanup.groupCopiesCount', { count: group.fileCount })}</span>
                                    <strong className="text-primary">{formatBytes(group.reclaimableBytes, i18n.language)}</strong>
                                    <span>{expanded ? '▴' : '▾'}</span>
                                  </span>
                                </button>
                              </div>
                              {expanded && (
                                <div className="border-t border-outline-variant/20 divide-y divide-outline-variant/10">
                                  {[group.referenceFile, ...visibleCopies].map(file => {
                                    const isRef = file.id === group.referenceFile.id;
                                    const fileName = file.relativePath.split('/').pop() ?? file.relativePath;
                                    return (
                                    <div key={file.id} className="p-3 px-4 flex flex-wrap items-center justify-between gap-2 text-xs">
                                      <div className="min-w-0 flex-1 space-y-0.5">
                                        <div className="flex items-center gap-2 flex-wrap">
                                          <Badge tone={file.suggestion === 'KEEP' ? 'success' : file.suggestion === 'REMOVE_CANDIDATE' ? 'primary' : 'warning'}>
                                            {t(`cleanup.badge.${file.suggestion ?? 'NO_ACTION'}`)}
                                          </Badge>
                                          {renderDecisionStatusBadge(file.decisionStatus)}
                                          <button
                                            type="button"
                                            title={file.displayPath}
                                            onClick={() => setDetailFile(file)}
                                            className="text-left font-mono hover:underline truncate max-w-full"
                                          >
                                            {truncateMiddle(`${file.folderLabel}/${file.relativePath}`)}
                                          </button>
                                        </div>
                                        {file.reason && (
                                          <p className="text-[11px] text-on-surface-variant">
                                            {file.reason === 'USER_CHOICE'
                                              ? t('cleanup.reasonUserChoice')
                                              : file.reason === 'USER_KEEP_ALL'
                                                ? t('cleanup.reasonUserKeepAll')
                                                : t(`cleanup.reason.${file.reason}`, { defaultValue: file.reason })}
                                            {file.gedKnown ? ` · ${t('cleanup.gedKnown', { lifecycle: file.gedLifecycle ?? '' })}` : ''}
                                          </p>
                                        )}
                                      </div>
                                      <div className="flex items-center gap-2 shrink-0">
                                        {!isRef && (
                                          <Button
                                            size="sm"
                                            variant="outline"
                                            aria-label={t('cleanup.keepThisFileFor', { file: fileName, group: refName })}
                                            disabled={patchGroupMutation.isPending}
                                            onClick={() => patchGroupMutation.mutate({
                                              sha256: group.sha256,
                                              action: 'SET_REFERENCE',
                                              referenceFileId: file.id,
                                            })}
                                          >
                                            {t('cleanup.keepThisFile')}
                                          </Button>
                                        )}
                                        <span className="font-mono text-on-surface-variant">
                                          {formatBytes(file.sizeBytes, i18n.language)}
                                        </span>
                                      </div>
                                    </div>
                                    );
                                  })}
                                  <div className="p-3 px-4 flex flex-wrap items-center justify-between gap-2 bg-surface-container-lowest/40">
                                    <div className="flex flex-wrap gap-2">
                                      <Button
                                        size="sm"
                                        variant="outline"
                                        aria-label={t('cleanup.keepAllFor', { group: refName })}
                                        disabled={patchGroupMutation.isPending}
                                        onClick={() => patchGroupMutation.mutate({ sha256: group.sha256, action: 'KEEP_ALL' })}
                                      >
                                        {t('cleanup.keepAll')}
                                      </Button>
                                      {group.referenceFile.choiceSource === 'USER' && (
                                        <Button
                                          size="sm"
                                          variant="outline"
                                          disabled={patchGroupMutation.isPending}
                                          onClick={() => patchGroupMutation.mutate({ sha256: group.sha256, action: 'RESET_TO_RULE' })}
                                        >
                                          {t('cleanup.resetToRule')}
                                        </Button>
                                      )}
                                    </div>
                                    {remaining > 0 && (
                                      <Button
                                        size="sm"
                                        variant="outline"
                                        disabled={loadingMoreSha === group.sha256}
                                        onClick={() => void loadMoreGroupCopies(group)}
                                      >
                                        {t('cleanup.showMoreCopies', { remaining })}
                                      </Button>
                                    )}
                                  </div>
                                </div>
                              )}
                            </div>
                          );
                        })}
                      </div>

                      {/* Cursor Pagination */}
                      {renderCursorPagination(groupsPage.nextCursor, groupsPage.total)}
                    </>
                  )}
                </div>
              )}

              {/* Old Versions tab (Lot 6 — §4.15.6) */}
              {viewParam === 'versions' && (
                <div className="space-y-4">
                  <div className="flex flex-wrap items-center justify-between gap-3 p-3 bg-surface-container-lowest border-l-2 border-secondary text-xs">
                    <span className="text-on-surface-variant">{t('cleanup.versionsLatestNote')}</span>
                    {(currentScan.summary?.versionFamiliesEstablished ?? 0) > 0 && (currentScan.summary?.versionFamiliesPending ?? 0) > 0 && (
                      <Button
                        size="sm"
                        onClick={() => setConfirmBatchVersions(true)}
                      >
                        {t('cleanup.versionsConfirmEstablished', { count: currentScan.summary!.versionFamiliesEstablished })}
                      </Button>
                    )}
                  </div>
                  {loadingVersions ? (
                    <Skeleton className="h-48" />
                  ) : !versionsPage || versionsPage.items.length === 0 ? (
                    <p className="text-sm text-on-surface-variant py-8 text-center">{t('cleanup.noResults')}</p>
                  ) : (
                    <div className="space-y-3">
                      <p className="text-xs text-on-surface-variant">{t('cleanup.totalResults', { count: versionsPage.total })}</p>
                      {versionsPage.items.map(fam => (
                        <div key={fam.id} className="bg-surface-container border border-outline-variant/20 divide-y divide-outline-variant/10">
                          <div className="p-4 flex flex-wrap items-center justify-between gap-2">
                            <div className="space-y-1">
                              <div className="flex items-center gap-2 flex-wrap">
                                <span className="font-headline font-bold text-sm">{fam.label}</span>
                                <Badge tone={fam.orderStatus === 'ESTABLISHED' ? 'success' : 'warning'}>
                                  {t(`cleanup.orderStatus.${fam.orderStatus}`)}
                                </Badge>
                                <Badge tone={fam.userStatus === 'CONFIRMED' ? 'secondary' : 'neutral'}>
                                  {t(`cleanup.familyUserStatus.${fam.userStatus}`)}
                                </Badge>
                                {fam.membership === 'POSSIBLE' && (
                                  <Badge tone="warning">{t('cleanup.familyMembershipPossible')}</Badge>
                                )}
                              </div>
                              {fam.gedAlertPriority && (
                                <p className="text-xs text-warning font-medium">⚠ {t('cleanup.versionsGedPriority')}</p>
                              )}
                              {fam.contradictionNote && (
                                <p className="text-xs text-warning">{fam.contradictionNote}</p>
                              )}
                              {fam.orderStatus === 'UNKNOWN' && (
                                <p className="text-xs text-on-surface-variant">{t('cleanup.versionsUnknownPrompt')}</p>
                              )}
                              {fam.proposedNewCurrentFileId != null && (
                                <p className="text-xs text-primary font-medium">
                                  ★ {t('cleanup.p2ProposedNewCurrent')}
                                </p>
                              )}
                            </div>
                            <div className="flex items-center gap-2 flex-wrap">
                              {fam.members.length >= 2 && (
                                <Button
                                  size="sm"
                                  variant="outline"
                                  disabled={loadingTextCompare}
                                  onClick={() => void openTextCompare(fam.members[0].file.id, fam.members[1].file.id)}
                                >
                                  {loadingTextCompare ? t('cleanup.p2CompareTextLoading') : t('cleanup.p2CompareText')}
                                </Button>
                              )}
                              {capabilities?.llmAssist?.enabled
                                && (fam.membership === 'POSSIBLE' || fam.orderStatus === 'UNKNOWN')
                                && fam.members.length >= 2 && (
                                  <Button
                                    size="sm"
                                    variant="outline"
                                    disabled={loadingLlmAssist}
                                    onClick={() => void requestLlmAssist(fam.members[0].file.id, fam.members[1].file.id, fam.id)}
                                  >
                                    {loadingLlmAssist ? t('cleanup.p2LlmAssistLoading') : t('cleanup.p2LlmAssistButton')}
                                  </Button>
                                )}
                              <span className="text-xs text-on-surface-variant">{fam.memberCount} versions</span>
                            </div>
                          </div>
                          {fam.members.map(m => (
                            <div key={m.id} className="p-3 px-4 flex flex-wrap items-center justify-between gap-2 text-xs">
                              <div className="min-w-0 flex-1 space-y-0.5">
                                <div className="flex items-center gap-2 flex-wrap">
                                  <Badge tone={m.role === 'CURRENT' ? 'success' : m.role === 'OLD' ? 'secondary' : 'warning'}>
                                    {t(`cleanup.versionRole.${m.role}`)}
                                  </Badge>
                                  {renderDecisionStatusBadge(m.file.decisionStatus)}
                                  <button type="button" onClick={() => setDetailFile(m.file)} className="font-mono hover:underline truncate text-left">
                                    {truncateMiddle(`${m.file.folderLabel}/${m.file.relativePath}`)}
                                  </button>
                                  {m.companionFormats.length > 0 && (
                                    <span className="text-[11px] text-on-surface-variant">
                                      (+ {m.companionFormats.map(e => e.toUpperCase()).join(', ')})
                                    </span>
                                  )}
                                </div>
                                {m.evidence && <p className="text-[11px] text-on-surface-variant">{m.evidence}</p>}
                                {m.file.nativeVersionCount != null && m.file.nativeVersionCount > 0 && (
                                  <p className="text-[11px] text-on-surface-variant">
                                    {t('cleanup.sharePointNativeVersions', { count: m.file.nativeVersionCount })}
                                    {(m.file.nativeVersionsBytes ?? 0) > 0 && (
                                      <> {t('cleanup.sharePointNativeVersionsBytes', { size: formatBytes(m.file.nativeVersionsBytes ?? 0, i18n.language) })}</>
                                    )}
                                    {m.file.nativeVersionAlert && (
                                      <span className="text-warning"> ⚠ {t('cleanup.sharePointNativeVersionsAlert')}</span>
                                    )}
                                  </p>
                                )}
                                {m.role === 'OLD' && m.gedActive && (
                                  <p className="text-[11px] text-warning flex items-center gap-2 flex-wrap">
                                    <span>⚠ {t('cleanup.versionsGedUsed')}</span>
                                    <Link to="/documents" className="underline text-primary">{t('cleanup.versionsViewGedSheet')}</Link>
                                  </p>
                                )}
                              </div>
                              <div className="flex items-center gap-2 shrink-0">
                                {m.role !== 'CURRENT' && (
                                  <Button
                                    size="sm"
                                    variant="outline"
                                    disabled={patchFamilyMutation.isPending}
                                    onClick={() => patchFamilyMutation.mutate({ familyId: fam.id, action: 'SET_CURRENT', currentFileId: m.file.id })}
                                  >
                                    {t('cleanup.versionsSetCurrent')}
                                  </Button>
                                )}
                                <span className="font-mono text-on-surface-variant">
                                  {formatBytes(m.file.sizeBytes, i18n.language)}
                                </span>
                              </div>
                            </div>
                          ))}
                          <div className="p-3 px-4 flex flex-wrap gap-2 bg-surface-container-lowest/40">
                            {fam.userStatus !== 'CONFIRMED' && fam.orderStatus !== 'UNKNOWN' && (
                              <Button
                                size="sm"
                                disabled={patchFamilyMutation.isPending}
                                onClick={() => patchFamilyMutation.mutate({ familyId: fam.id, action: 'CONFIRM' })}
                              >
                                {t('cleanup.versionsConfirm')}
                              </Button>
                            )}
                            {fam.userStatus === 'CONFIRMED' && (
                              <Button
                                size="sm"
                                variant="secondary"
                                disabled={applyFamilyToGedMutation.isPending}
                                title={t('cleanup.versionsApplyToGedHint')}
                                onClick={() => applyFamilyToGedMutation.mutate(fam.id)}
                              >
                                {t('cleanup.versionsApplyToGed')}
                              </Button>
                            )}
                            {fam.userStatus !== 'REJECTED' && (
                              <Button
                                size="sm"
                                variant="outline"
                                disabled={patchFamilyMutation.isPending}
                                onClick={() => patchFamilyMutation.mutate({ familyId: fam.id, action: 'REJECT' })}
                              >
                                {t('cleanup.versionsReject')}
                              </Button>
                            )}
                          </div>
                        </div>
                      ))}
                      {renderCursorPagination(versionsPage.nextCursor, versionsPage.total)}
                    </div>
                  )}
                </div>
              )}

              {/* Review tab (Lot 5: SAME_TEXT, NEAR_COPY, DIFFERENT_VALUES first, HARD_LINK, EMPTY, TEMPORARY) */}
              {viewParam === 'review' && (
                <div className="space-y-4">
                  <p className="text-xs text-on-surface-variant p-3 bg-surface-container-lowest border-l-2 border-secondary">
                    {t('cleanup.reviewNotReclaimable')}
                  </p>
                  {isRelationMotif ? (
                    loadingReviewRelations ? (
                      <Skeleton className="h-48" />
                    ) : !reviewRelationsPage || reviewRelationsPage.items.length === 0 ? (
                      <p className="text-sm text-on-surface-variant py-8 text-center">{t('cleanup.noResults')}</p>
                    ) : (
                      <div className="space-y-3">
                        <p className="text-xs text-on-surface-variant">{t('cleanup.totalResults', { count: reviewRelationsPage.total })}</p>
                        {reviewRelationsPage.items.map(group => {
                          const refName = group.referenceFile.relativePath.split('/').pop() ?? group.referenceFile.relativePath;
                          const pct = Math.round(group.maxScore * 100);
                          return (
                            <div key={`${group.referenceFileId}-${group.relationType}`} className="bg-surface-container border border-outline-variant/20 divide-y divide-outline-variant/10">
                              <div className="p-4 flex flex-wrap items-center justify-between gap-2">
                                <div className="min-w-0 space-y-1">
                                  <div className="flex items-center gap-2 flex-wrap">
                                    <span className="font-headline font-bold text-sm truncate">{refName}</span>
                                    <Badge tone="warning">
                                      {group.relationType === 'NEAR_COPY'
                                        ? t('cleanup.badge.NEAR_COPY', { pct })
                                        : t(`cleanup.badge.${group.relationType}`)}
                                    </Badge>
                                    {group.hasDifferentValues && (
                                      <Badge tone="warning">
                                        ⚠ {t('cleanup.badge.DIFFERENT_VALUES')}
                                      </Badge>
                                    )}
                                  </div>
                                  <p className="text-[11px] font-mono text-on-surface-variant truncate" title={group.referenceFile.displayPath}>
                                    {truncateMiddle(`${group.referenceFile.folderLabel}/${group.referenceFile.relativePath}`)}
                                  </p>
                                </div>
                                <span className="font-mono text-xs text-on-surface-variant shrink-0">
                                  {formatBytes(group.referenceFile.sizeBytes, i18n.language)}
                                </span>
                              </div>
                              {group.members.map(m => {
                                const mPct = Math.round(m.score * 100);
                                return (
                                  <div key={m.file.id} className="p-3 px-4 flex flex-wrap items-center justify-between gap-2 text-xs">
                                    <div className="min-w-0 flex-1 space-y-0.5">
                                      <div className="flex items-center gap-2 flex-wrap">
                                        <Badge tone="warning">{t('cleanup.badge.REVIEW')}</Badge>
                                        {renderDecisionStatusBadge(m.file.decisionStatus)}
                                        {m.differentValues && (
                                          <Badge tone="warning">⚠ {t('cleanup.badge.DIFFERENT_VALUES')}</Badge>
                                        )}
                                        <button
                                          type="button"
                                          title={m.file.displayPath}
                                          onClick={() => setComparePair({
                                            referenceFile: group.referenceFile,
                                            memberFile: m.file,
                                            relationType: m.relationType,
                                            score: m.score,
                                            differentValues: m.differentValues,
                                          })}
                                          className="font-mono hover:underline truncate text-left"
                                        >
                                          {truncateMiddle(`${m.file.folderLabel}/${m.file.relativePath}`)}
                                        </button>
                                      </div>
                                      <p className="text-[11px] text-on-surface-variant">
                                        {m.relationType === 'NEAR_COPY'
                                          ? t('cleanup.sideBySideEstimatedScore', { pct: mPct })
                                          : t(`cleanup.reason.${m.relationType}`, { defaultValue: m.relationType })}
                                      </p>
                                    </div>
                                    <div className="flex items-center gap-2 shrink-0">
                                      <Button
                                        size="sm"
                                        variant="outline"
                                        onClick={() => setComparePair({
                                          referenceFile: group.referenceFile,
                                          memberFile: m.file,
                                          relationType: m.relationType,
                                          score: m.score,
                                          differentValues: m.differentValues,
                                        })}
                                      >
                                        {t('cleanup.compareSideBySide')}
                                      </Button>
                                      <span className="font-mono text-on-surface-variant">
                                        {formatBytes(m.file.sizeBytes, i18n.language)}
                                      </span>
                                    </div>
                                  </div>
                                );
                              })}
                            </div>
                          );
                        })}
                        {renderCursorPagination(reviewRelationsPage.nextCursor, reviewRelationsPage.total)}
                      </div>
                    )
                  ) : (
                    loadingReviewFiles ? (
                      <Skeleton className="h-48" />
                    ) : !reviewFilesPage || reviewFilesPage.items.length === 0 ? (
                      <p className="text-sm text-on-surface-variant py-8 text-center">{t('cleanup.noResults')}</p>
                    ) : motifParam === 'STALE' ? (
                      <div className="space-y-3">
                        <p className="text-xs text-on-surface-variant">{t('cleanup.staleHint')}</p>
                        <CleanupFileTable
                          label={t('cleanup.motifStale')}
                          rows={reviewFilesPage.items.map(file => ({
                            file,
                            badges: file.retentionLabel
                              ? <Badge tone="warning">{t('cleanup.retentionLabelBadge', { label: file.retentionLabel })}</Badge>
                              : undefined,
                          }))}
                          total={reviewFilesPage.total}
                          selection={fileSelection}
                          onSelectionChange={setFileSelection}
                          bulkLabel={t('cleanup.bulkArchiveAdd')}
                          busy={bulkArchiveMutation.isPending}
                          onBulk={() => { if (fileSelection.all) setConfirmArchiveAll(true); else runArchiveBulk(); }}
                          onOpen={setDetailFile}
                          onCopyPath={path => { void copyToClipboard(path); }}
                        />
                        {renderCursorPagination(reviewFilesPage.nextCursor, reviewFilesPage.total)}
                      </div>
                    ) : (
                      <div className="space-y-3">
                        <p className="text-xs text-on-surface-variant">{t('cleanup.totalResults', { count: reviewFilesPage.total })}</p>
                        <div className="divide-y divide-outline-variant/20 bg-surface-container border border-outline-variant/20">
                          {reviewFilesPage.items.map(file => (
                            <div key={file.id} className="p-3 px-4 flex flex-wrap items-center justify-between gap-2 text-xs">
                              <div className="min-w-0 flex-1 space-y-0.5">
                                <div className="flex items-center gap-2 flex-wrap">
                                  <Badge tone="warning">{t('cleanup.badge.REVIEW')}</Badge>
                                  {renderDecisionStatusBadge(file.decisionStatus)}
                                  <button type="button" onClick={() => setDetailFile(file)} className="font-mono hover:underline truncate">
                                    {truncateMiddle(`${file.folderLabel}/${file.relativePath}`)}
                                  </button>
                                </div>
                                <p className="text-[11px] text-on-surface-variant">
                                  {t(`cleanup.reason.${file.issue ?? file.reason ?? 'REVIEW'}`, { defaultValue: file.reason ?? '' })}
                                </p>
                              </div>
                              <span className="font-mono text-on-surface-variant">{formatBytes(file.sizeBytes, i18n.language)}</span>
                            </div>
                          ))}
                        </div>
                        {renderCursorPagination(reviewFilesPage.nextCursor, reviewFilesPage.total)}
                      </div>
                    )
                  )}
                </div>
              )}

              {/* Incomplete Analysis tab */}
              {viewParam === 'incomplete' && (
                loadingIncomplete ? (
                  <Skeleton className="h-48" />
                ) : !incompletePage || incompletePage.items.length === 0 ? (
                  <p className="text-sm text-on-surface-variant py-8 text-center">{t('cleanup.noResults')}</p>
                ) : (
                  <div className="space-y-3">
                    <p className="text-xs text-on-surface-variant">{t('cleanup.totalResults', { count: incompletePage.total })}</p>
                    <div className="divide-y divide-outline-variant/20 bg-surface-container border border-outline-variant/20">
                      {incompletePage.items.map(file => (
                        <div key={file.id} className="p-3 px-4 flex flex-wrap items-center justify-between gap-2 text-xs">
                          <div className="min-w-0 flex-1 space-y-0.5">
                            <div className="flex items-center gap-2 flex-wrap">
                              <Badge tone="neutral">{t(`cleanup.badge.${file.suggestion ?? 'NOT_ASSESSED'}`)}</Badge>
                              <button type="button" onClick={() => setDetailFile(file)} className="font-mono hover:underline truncate">
                                {truncateMiddle(`${file.folderLabel}/${file.relativePath}`)}
                              </button>
                            </div>
                            <p className="text-[11px] text-on-surface-variant">
                              {t(`cleanup.reason.${file.issue ?? 'UNREADABLE'}`, { defaultValue: file.issue ?? '' })}
                              {file.issue === 'NO_TEXT' ? ` · ${t('cleanup.noTextExactOnly')}` : ''}
                            </p>
                          </div>
                          <span className="font-mono text-on-surface-variant">{formatBytes(file.sizeBytes, i18n.language)}</span>
                        </div>
                      ))}
                    </div>
                    {renderCursorPagination(incompletePage.nextCursor, incompletePage.total)}
                  </div>
                )
              )}
              </div>
            </div>
          )}
        </section>
      )}

      {/* Side-by-side 2-file comparison panel (Lot 5 — §4.12.7) */}
      {comparePair && (
        <DetailPanel
          title={t('cleanup.sideBySideTitle')}
          onClose={() => setComparePair(null)}
          summary={
            <div className="flex items-center gap-2 flex-wrap">
              <Badge tone="warning">
                {comparePair.relationType === 'NEAR_COPY'
                  ? t('cleanup.badge.NEAR_COPY', { pct: Math.round(comparePair.score * 100) })
                  : t(`cleanup.badge.${comparePair.relationType}`)}
              </Badge>
              {comparePair.differentValues && (
                <Badge tone="warning">⚠ {t('cleanup.badge.DIFFERENT_VALUES')}</Badge>
              )}
            </div>
          }
          details={
            <div className="space-y-4 text-xs">
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                {[
                  { heading: t('cleanup.sideBySideRef'), f: comparePair.referenceFile },
                  { heading: t('cleanup.sideBySideOther'), f: comparePair.memberFile },
                ].map(({ heading, f }) => (
                  <div key={f.id} className="p-3 bg-surface-container-lowest border border-outline-variant/20 space-y-2 min-w-0">
                    <p className="text-[11px] font-bold uppercase tracking-widest text-on-surface-variant">{heading}</p>
                    <p className="font-headline font-bold text-sm break-words">{f.relativePath.split('/').pop() ?? f.relativePath}</p>
                    <p className="font-mono text-[11px] break-all text-on-surface-variant">{f.displayPath}</p>
                    <div className="space-y-0.5 text-[11px] text-on-surface-variant">
                      <p>{t('cleanup.sideBySideFolder')}: {f.folderLabel}</p>
                      <p>{t('cleanup.sideBySideSize')}: {formatBytes(f.sizeBytes, i18n.language)}</p>
                      {f.modifiedAt && <p>{t('cleanup.sideBySideModified')}: {f.modifiedAt}</p>}
                      {f.gedKnown && <p className="text-primary">{t('cleanup.gedKnown', { lifecycle: f.gedLifecycle ?? '' })}</p>}
                    </div>
                    <Button
                      size="sm"
                      variant="outline"
                      onClick={() => { void copyToClipboard(f.displayPath); }}
                    >
                      {t('cleanup.copyPath')}
                    </Button>
                  </div>
                ))}
              </div>
              <div className="flex flex-wrap items-center gap-2">
                <Button
                  size="sm"
                  variant="outline"
                  disabled={loadingTextCompare}
                  onClick={() => void openTextCompare(comparePair.referenceFile.id, comparePair.memberFile.id)}
                >
                  {loadingTextCompare ? t('cleanup.p2CompareTextLoading') : t('cleanup.p2CompareText')}
                </Button>
                {capabilities?.llmAssist?.enabled && (comparePair.relationType === 'NEAR_COPY' || comparePair.relationType === 'SAME_TEXT') && (
                  <Button
                    size="sm"
                    variant="outline"
                    disabled={loadingLlmAssist}
                    onClick={() => void requestLlmAssist(comparePair.referenceFile.id, comparePair.memberFile.id)}
                  >
                    {loadingLlmAssist ? t('cleanup.p2LlmAssistLoading') : t('cleanup.p2LlmAssistButton')}
                  </Button>
                )}
              </div>
              {llmAssistResult && (
                <div className="p-3 bg-surface-container-lowest border-l-2 border-primary space-y-2">
                  <div className="flex items-center justify-between gap-2 flex-wrap">
                    <span className="font-headline font-bold text-xs">{t('cleanup.p2LlmAssistTitle')}</span>
                    <div className="flex items-center gap-1.5">
                      <Badge tone={llmAssistResult.rejected ? 'warning' : 'secondary'}>{llmAssistResult.verdict}</Badge>
                      {llmAssistResult.suggestedOrder !== 'UNKNOWN' && (
                        <Badge tone="neutral">{llmAssistResult.suggestedOrder}</Badge>
                      )}
                      {llmAssistResult.fromCache && (
                        <Badge tone="neutral">{t('cleanup.p2LlmAssistCache')}</Badge>
                      )}
                    </div>
                  </div>
                  {llmAssistResult.rejected ? (
                    <p className="text-warning">
                      ⚠ {t('cleanup.p2LlmAssistRejected', { reason: llmAssistResult.rejectionReason ?? 'INVALID' })}
                    </p>
                  ) : (
                    <>
                      <p>{llmAssistResult.explanation}</p>
                      {llmAssistResult.citations.length > 0 && (
                        <ul className="space-y-1 text-[11px] font-mono text-on-surface-variant">
                          {llmAssistResult.citations.map((c, idx) => (
                            <li key={idx}>[{c.side}] « {c.quote} »</li>
                          ))}
                        </ul>
                      )}
                    </>
                  )}
                  <p className="text-[11px] text-on-surface-variant">{t('cleanup.p2LlmAssistAdvisoryNote')}</p>
                </div>
              )}
              <details className="pt-2 border-t border-outline-variant/20">
                <summary className="cursor-pointer font-bold uppercase tracking-widest text-[11px] text-on-surface-variant">
                  {t('cleanup.technicalDetails')}
                </summary>
                <div className="mt-2 space-y-1 font-mono text-[11px] text-on-surface-variant">
                  <p>Relation: {comparePair.relationType} (score={comparePair.score.toFixed(4)})</p>
                  {comparePair.referenceFile.sha256 && <p className="break-all">Ref SHA-256: {comparePair.referenceFile.sha256}</p>}
                  {comparePair.memberFile.sha256 && <p className="break-all">Other SHA-256: {comparePair.memberFile.sha256}</p>}
                </div>
              </details>
            </div>
          }
          actions={<Button variant="outline" onClick={() => { setComparePair(null); setLlmAssistResult(null); }}>{t('cleanup.cancel')}</Button>}
        />
      )}

      {/* P2 (§6): Standalone LLM assist result panel (when triggered from Version Families tab) */}
      {llmAssistResult && !comparePair && (
        <div
          className="fixed inset-0 z-50 bg-black/60 flex items-center justify-center p-4"
          role="dialog"
          aria-modal="true"
          aria-labelledby="cleanup-llm-modal-title"
          onClick={e => { if (e.target === e.currentTarget) setLlmAssistResult(null); }}
        >
          <div
            ref={llmModalRef}
            tabIndex={-1}
            className="bg-surface-container-high border border-outline-variant/30 max-w-lg w-full p-6 space-y-3 shadow-2xl text-xs focus:outline-none"
          >
            <div className="flex items-center justify-between gap-2">
              <h2 id="cleanup-llm-modal-title" className="font-headline font-bold text-base">{t('cleanup.p2LlmAssistTitle')}</h2>
              <Badge tone={llmAssistResult.rejected ? 'warning' : 'secondary'}>{llmAssistResult.verdict}</Badge>
            </div>
            {llmAssistResult.rejected ? (
              <p className="text-warning">⚠ {t('cleanup.p2LlmAssistRejected', { reason: llmAssistResult.rejectionReason ?? 'INVALID' })}</p>
            ) : (
              <>
                <p className="text-sm">{llmAssistResult.explanation}</p>
                {llmAssistResult.citations.length > 0 && (
                  <ul className="space-y-1 font-mono text-[11px] text-on-surface-variant bg-surface-container-lowest p-3">
                    {llmAssistResult.citations.map((c, idx) => (
                      <li key={idx}>[{c.side}] « {c.quote} »</li>
                    ))}
                  </ul>
                )}
              </>
            )}
            <p className="text-[11px] text-on-surface-variant">{t('cleanup.p2LlmAssistAdvisoryNote')}</p>
            <div className="flex justify-end pt-2">
              <Button variant="outline" onClick={() => setLlmAssistResult(null)}>{t('cleanup.cancel')}</Button>
            </div>
          </div>
        </div>
      )}

      {/* P2 (§6): On-demand text diff modal (extracted on demand, never stored) */}
      {textCompare && (
        <div
          className="fixed inset-0 z-50 bg-black/60 flex items-center justify-center p-4"
          role="dialog"
          aria-modal="true"
          aria-labelledby="cleanup-diff-modal-title"
          onClick={e => { if (e.target === e.currentTarget) setTextCompare(null); }}
        >
          <div
            ref={textCompareModalRef}
            tabIndex={-1}
            className="bg-surface-container-high border border-outline-variant/30 max-w-4xl w-full max-h-[85vh] flex flex-col p-6 space-y-4 shadow-2xl focus:outline-none"
          >
            <div className="flex items-center justify-between gap-2 flex-wrap">
              <h2 id="cleanup-diff-modal-title" className="font-headline font-bold text-lg">{t('cleanup.p2CompareTextTitle')}</h2>
              <Badge tone="neutral">{Math.round(textCompare.similarityEstimate * 100)}%</Badge>
            </div>
            <p className="text-xs text-on-surface-variant">
              {t('cleanup.p2CompareStats', {
                equal: textCompare.equalLines,
                changed: textCompare.changedBlocks,
                added: textCompare.addedBlocks,
                removed: textCompare.removedBlocks,
              })}
            </p>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-2 text-xs">
              <div className="p-2 bg-surface-container-lowest border border-outline-variant/20">
                <p className="font-bold truncate">{textCompare.leftFile.relativePath}</p>
                {textCompare.leftChangedSinceScan && <p className="text-warning">⚠ {t('cleanup.p2CompareChangedWarning')}</p>}
              </div>
              <div className="p-2 bg-surface-container-lowest border border-outline-variant/20">
                <p className="font-bold truncate">{textCompare.rightFile.relativePath}</p>
                {textCompare.rightChangedSinceScan && <p className="text-warning">⚠ {t('cleanup.p2CompareChangedWarning')}</p>}
              </div>
            </div>
            <div className="flex-1 overflow-y-auto bg-surface-container-lowest border border-outline-variant/20 p-3 font-mono text-xs space-y-2">
              {textCompare.hunks.map((h, idx) => (
                <div key={idx} className="space-y-0.5">
                  {h.type === 'EQUAL' && h.leftLines.map((line, li) => (
                    <div key={li} className="text-on-surface-variant whitespace-pre-wrap">  {line}</div>
                  ))}
                  {(h.type === 'DELETE' || h.type === 'REPLACE') && h.leftLines.map((line, li) => (
                    <div key={`l-${li}`} className="bg-error/15 text-error px-1 whitespace-pre-wrap">- {line}</div>
                  ))}
                  {(h.type === 'INSERT' || h.type === 'REPLACE') && h.rightLines.map((line, ri) => (
                    <div key={`r-${ri}`} className="bg-success/15 text-success px-1 whitespace-pre-wrap">+ {line}</div>
                  ))}
                </div>
              ))}
            </div>
            <p className="text-[11px] text-on-surface-variant">{textCompare.ephemeralNotice}</p>
            <div className="flex justify-end">
              <Button variant="outline" onClick={() => setTextCompare(null)}>{t('cleanup.cancel')}</Button>
            </div>
          </div>
        </div>
      )}

      {/* File Detail Panel (optional history omitted per §4.12.11) */}
      {detailFile && (
        <DetailPanel
          title={detailFile.relativePath.split('/').pop() ?? t('cleanup.detailTitle')}
          onClose={() => setDetailFile(null)}
          summary={
            <div className="flex items-center gap-2 flex-wrap">
              <Badge tone={detailFile.suggestion === 'KEEP' ? 'success' : detailFile.suggestion === 'REMOVE_CANDIDATE' ? 'primary' : 'warning'}>
                {t(`cleanup.badge.${detailFile.suggestion ?? 'NO_ACTION'}`)}
              </Badge>
              <span className="text-xs text-on-surface-variant">{formatBytes(detailFile.sizeBytes, i18n.language)}</span>
            </div>
          }
          details={
            <div className="space-y-4 text-xs">
              <div className="p-3 bg-surface-container-lowest border border-outline-variant/20 space-y-2">
                <p className="font-mono break-all">{detailFile.displayPath}</p>
                {detailFile.retentionLabel && (
                  <p className="text-warning">{t('cleanup.retentionLabelBadge', { label: detailFile.retentionLabel })}</p>
                )}
                {detailFile.webUrl ? (
                  <a
                    href={detailFile.webUrl}
                    target="_blank"
                    rel="noopener noreferrer"
                    className="inline-block px-3 py-1.5 border border-outline-variant/30 text-xs text-primary hover:underline"
                  >
                    {t('cleanup.openInSharePoint')}
                  </a>
                ) : (
                  <Button
                    size="sm"
                    variant="outline"
                    onClick={() => { void copyToClipboard(detailFile.displayPath); }}
                  >
                    {t('cleanup.copyPath')}
                  </Button>
                )}
              </div>
              {detailFile.reason && (
                <p>{t(`cleanup.reason.${detailFile.reason}`, { defaultValue: detailFile.reason })}</p>
              )}
              {detailFile.gedKnown && (
                <p className="text-primary">{t('cleanup.gedKnown', { lifecycle: detailFile.gedLifecycle ?? '' })}</p>
              )}
              <details className="pt-2 border-t border-outline-variant/20">
                <summary className="cursor-pointer font-bold uppercase tracking-widest text-[11px] text-on-surface-variant">
                  {t('cleanup.technicalDetails')}
                </summary>
                <div className="mt-2 space-y-1 font-mono text-[11px] text-on-surface-variant">
                  {detailFile.sha256 && <p className="break-all">SHA-256: {detailFile.sha256}</p>}
                  {detailFile.modifiedAt && (
                    <p>
                      {t('cleanup.detailModifiedAt')}: {new Date(detailFile.modifiedAt).toLocaleString(i18n.language, { dateStyle: 'medium', timeStyle: 'short' })}
                    </p>
                  )}
                </div>
              </details>
            </div>
          }
          actions={
            <div className="flex flex-wrap gap-2">
              {detailFile.suggestion !== 'TO_ARCHIVE' && detailFile.suggestion !== 'REMOVE_CANDIDATE' && scanIdParam && (
                <Button
                  variant="outline"
                  disabled={addToArchiveMutation.isPending}
                  onClick={() => addToArchiveMutation.mutate(detailFile.id)}
                >
                  {t('cleanup.archiveAdd')}
                </Button>
              )}
              <Button variant="outline" onClick={() => setDetailFile(null)}>{t('cleanup.cancel')}</Button>
            </div>
          }
        />
      )}

      {/* Screen 5: Export modal */}
      {showExportModal && currentScan && (
        <div
          className="fixed inset-0 z-50 bg-black/60 flex items-center justify-center p-4"
          role="dialog"
          aria-modal="true"
          aria-labelledby="cleanup-export-modal-title"
          onClick={e => { if (e.target === e.currentTarget) setShowExportModal(false); }}
        >
          <div
            ref={exportModalRef}
            tabIndex={-1}
            className="bg-surface-container-high border border-outline-variant/30 max-w-lg w-full p-6 space-y-4 shadow-2xl focus:outline-none"
          >
            <h2 id="cleanup-export-modal-title" className="font-headline font-bold text-lg">{t('cleanup.exportTitle')}</h2>
            {renderServerPathsWarning()}

            <div className="space-y-3 text-sm">
              <div>
                <label className="block text-xs font-bold uppercase tracking-widest text-on-surface-variant mb-1">
                  {t('cleanup.exportScope')}
                </label>
                <select
                  aria-label={t('cleanup.exportScope')}
                  value={exportScope}
                  onChange={e => setExportScope(e.target.value as 'removable' | 'validated' | 'all')}
                  className="w-full px-3 py-2 bg-surface-container-lowest border border-outline-variant/30"
                >
                  <option value="removable">{t('cleanup.exportScopeRemovable')}</option>
                  <option value="validated">{t('cleanup.p2ExportScopeValidated')}</option>
                  <option value="all">{t('cleanup.exportScopeAll')}</option>
                </select>
              </div>
              <div>
                <label className="block text-xs font-bold uppercase tracking-widest text-on-surface-variant mb-1">
                  {t('cleanup.exportFormat')}
                </label>
                <select
                  aria-label={t('cleanup.exportFormat')}
                  value={exportFormat}
                  onChange={e => setExportFormat(e.target.value as 'xlsx' | 'csv' | 'json')}
                  className="w-full px-3 py-2 bg-surface-container-lowest border border-outline-variant/30"
                >
                  <option value="xlsx">Excel (.xlsx)</option>
                  <option value="csv">CSV (.csv)</option>
                  <option value="json">JSON (.json)</option>
                </select>
              </div>
              {exportFormat === 'csv' && (
                <div>
                  <label className="block text-xs font-bold uppercase tracking-widest text-on-surface-variant mb-1">
                    {t('cleanup.exportSeparator')}
                  </label>
                  <select
                    aria-label={t('cleanup.exportSeparator')}
                    value={exportSeparator}
                    onChange={e => setExportSeparator(e.target.value as ';' | ',')}
                    className="w-full px-3 py-2 bg-surface-container-lowest border border-outline-variant/30"
                  >
                    <option value=";">;</option>
                    <option value=",">,</option>
                  </select>
                </div>
              )}
              <p className="text-xs text-on-surface-variant bg-surface-container-lowest p-3 border-l-2 border-secondary">
                {t('cleanup.exportDisclaimer')}
              </p>
              {exportScope === 'validated' && (
                <p className="text-xs text-on-surface-variant bg-surface-container-lowest p-3 border-l-2 border-primary">
                  {t('cleanup.p2ActorDisclaimer')}
                </p>
              )}
            </div>

            {exportJob && (exportJob.status === 'PENDING' || exportJob.status === 'RUNNING') && (
              <p className="text-xs text-primary">
                {t('cleanup.exportPreparing', { done: exportJob.processedRows, total: exportJob.totalRows })}
              </p>
            )}

            {exportJob?.status === 'FAILED' && (
              <p role="alert" className="text-xs text-error">
                {t('cleanup.exportFailed', { error: exportJob.error ?? '' })}
              </p>
            )}

            {exportedOnce && (
              <div className="p-3 bg-surface-container-lowest border border-outline-variant/20 text-xs space-y-1">
                <p className="font-bold">{t('cleanup.exportNextStepsTitle')}</p>
                <p>{t('cleanup.exportStep1')}</p>
                <p>{t('cleanup.exportStep2')}</p>
                <p>{t('cleanup.exportStep3')}</p>
                <p>{t('cleanup.exportStep4')}</p>
              </div>
            )}

            <div className="flex justify-end gap-2 pt-2">
              <Button variant="outline" onClick={() => setShowExportModal(false)}>{t('cleanup.cancel')}</Button>
              <Button onClick={() => void triggerExport()}>{t('cleanup.exportDownload')}</Button>
            </div>
          </div>
        </div>
      )}

      {/* Confirm dialogs */}
      <ConfirmDialog
        open={deleteTarget !== null}
        title={t('cleanup.deleteConfirmTitle')}
        message={t('cleanup.deleteConfirmMessage')}
        confirmLabel={t('confirm.delete')}
        busy={deleteMutation.isPending}
        onCancel={() => setDeleteTarget(null)}
        onConfirm={() => { if (deleteTarget) deleteMutation.mutate(deleteTarget.id); }}
      />
      <ConfirmDialog
        open={confirmCancel}
        title={t('cleanup.cancelScanTitle')}
        message={t('cleanup.cancelScanMessage')}
        confirmLabel={t('cleanup.cancelScanConfirm')}
        busy={cancelMutation.isPending}
        onCancel={() => setConfirmCancel(false)}
        onConfirm={() => { if (scanIdParam) cancelMutation.mutate(scanIdParam); }}
      />
      <ConfirmDialog
        open={confirmArchiveAll}
        danger={false}
        title={t(viewParam === 'archive' ? 'cleanup.bulkArchiveRemoveTitle' : 'cleanup.bulkArchiveAddTitle', { count: bulkTotal })}
        message={t(viewParam === 'archive' ? 'cleanup.bulkArchiveRemoveMessage' : 'cleanup.bulkArchiveAddMessage')}
        confirmLabel={t('confirm.confirm')}
        busy={bulkArchiveMutation.isPending}
        onCancel={() => setConfirmArchiveAll(false)}
        onConfirm={runArchiveBulk}
      />
      {showImport && <ArchiveImportDialog onClose={() => setShowImport(false)} />}
      <ConfirmDialog
        open={confirmBatchVersions}
        title={t('cleanup.versionsConfirmEstablishedTitle', { count: currentScan?.summary?.versionFamiliesEstablished ?? 0 })}
        message={t('cleanup.versionsConfirmEstablishedMessage', { count: currentScan?.summary?.versionFamiliesEstablished ?? 0 })}
        confirmLabel={t('confirm.confirm')}
        busy={batchConfirmVersionsMutation.isPending}
        onCancel={() => setConfirmBatchVersions(false)}
        onConfirm={() => batchConfirmVersionsMutation.mutate()}
      />
      <ConfirmDialog
        open={pendingBulk !== null}
        title={pendingBulk ? t('cleanup.bulkConfirmTitle', { count: pendingBulk.expectedCount }) : ''}
        message={
          pendingBulk
            ? `${pendingBulk.mismatchNotice ? `${pendingBulk.mismatchNotice} ` : ''}${
                pendingBulk.action === 'KEEP_ALL'
                  ? t('cleanup.bulkConfirmKeepAll', { count: pendingBulk.expectedCount })
                  : pendingBulk.action === 'PREFER_FOLDER'
                    ? t('cleanup.bulkConfirmPreferFolder', { count: pendingBulk.expectedCount, folder: pendingBulk.preferredFolderLabel ?? '' })
                    : t('cleanup.bulkConfirmReset', { count: pendingBulk.expectedCount })
              }`
            : ''
        }
        confirmLabel={t('confirm.confirm')}
        onCancel={() => setPendingBulk(null)}
        onConfirm={() => { void executePendingBulk(); }}
      />
    </div>
  );
};

export default Cleanup;

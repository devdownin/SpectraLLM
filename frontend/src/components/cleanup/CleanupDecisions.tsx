import { useEffect, useState } from 'react';
import type { FC } from 'react';
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import ConfirmDialog from '../ConfirmDialog';
import Skeleton from '../Skeleton';
import { Badge, Button, EmptyState, Table, TableBody, TableHead, TableRow, Td, Th } from '../ui';
import { apiErrorMessage } from '../../lib/apiError';
import { cleaningApi } from '../../services/cleaningApi';
import type { CleaningDecisionItem } from '../../types/cleaning';

const KINDS: CleaningDecisionItem['decision'][] = ['KEEP', 'REMOVE_PLANNED', 'IGNORE_GROUP', 'VERSION_OF', 'NOT_A_VERSION'];
const PAGE_SIZE = 50;

/** Décisions reprises d'une analyse à l'autre : les relire, les chercher, les supprimer. */
export const CleanupDecisions: FC<{ onBack: () => void }> = ({ onBack }) => {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const [search, setSearch] = useState('');
  const [q, setQ] = useState('');
  const [kind, setKind] = useState('');
  const [page, setPage] = useState(0);
  const [target, setTarget] = useState<CleaningDecisionItem | null>(null);

  useEffect(() => {
    const handle = setTimeout(() => { setQ(search.trim()); setPage(0); }, 300);
    return () => clearTimeout(handle);
  }, [search]);

  const { data, isLoading, error } = useQuery({
    queryKey: ['cleaning-decisions', q, kind, page],
    queryFn: () => cleaningApi
      .listDecisions({ q: q || undefined, decision: kind || undefined, page, size: PAGE_SIZE })
      .then(r => r.data),
    placeholderData: keepPreviousData,
  });

  const remove = useMutation({
    mutationFn: (id: number) => cleaningApi.deleteDecision(id),
    onSuccess: () => {
      toast.success(t('cleanup.decisionDeleted'));
      // Dernière ligne de la dernière page : revenir à une page qui existe.
      if (data?.content.length === 1 && page > 0) setPage(page - 1);
      void queryClient.invalidateQueries({ queryKey: ['cleaning-decisions'] });
    },
    onError: err => toast.error(apiErrorMessage(err)),
    onSettled: () => setTarget(null),
  });

  const pages = Math.max(1, Math.ceil((data?.totalElements ?? 0) / PAGE_SIZE));
  return (
    <section className="space-y-4 min-w-0">
      <Button size="sm" variant="outline" onClick={onBack}>← {t('cleanup.backToList')}</Button>
      <div>
        <h2 className="font-headline font-bold text-lg">{t('cleanup.decisionsTitle')}</h2>
        <p className="text-sm text-on-surface-variant">{t('cleanup.decisionsHelp')}</p>
      </div>
      <div className="flex flex-wrap items-center gap-3">
        <input
          type="search"
          value={search}
          onChange={e => setSearch(e.target.value)}
          placeholder={t('cleanup.filterSearch')}
          aria-label={t('cleanup.filterSearch')}
          className="flex-1 min-w-[200px] px-3 py-2 bg-surface-container-lowest border border-outline-variant/30 text-sm"
        />
        <select
          aria-label={t('cleanup.decisionKindLabel')}
          value={kind}
          onChange={e => { setKind(e.target.value); setPage(0); }}
          className="px-3 py-2 bg-surface-container-lowest border border-outline-variant/30 text-sm min-h-[44px]"
        >
          <option value="">{t('cleanup.decisionKindAll')}</option>
          {KINDS.map(k => <option key={k} value={k}>{t(`cleanup.decisionKind.${k}`)}</option>)}
        </select>
      </div>

      {isLoading ? <Skeleton className="h-48" /> : error ? (
        <p role="alert" className="text-sm text-error">{apiErrorMessage(error)}</p>
      ) : !data || data.content.length === 0 ? (
        <EmptyState
          icon="history"
          title={t(q || kind ? 'cleanup.noResults' : 'cleanup.decisionsEmpty')}
          description={q || kind ? '' : t('cleanup.decisionsEmptyHint')}
        />
      ) : (
        <>
          <p role="status" className="text-xs text-on-surface-variant">{t('cleanup.totalResults', { count: data.totalElements })}</p>
          <Table aria-label={t('cleanup.decisionsTitle')} scrollContainerClassName="overflow-auto max-h-[70vh]">
            <TableHead>
              <tr>
                {['decisionColFile', 'decisionKindLabel', 'decisionColBy', 'colActions'].map(key => (
                  <Th key={key} className="sticky top-0 z-10 bg-(--color-surface-container-high) px-3!">
                    {key === 'colActions' ? <span className="sr-only">{t('cleanup.colActions')}</span> : t(`cleanup.${key}`)}
                  </Th>
                ))}
              </tr>
            </TableHead>
            <TableBody>
              {data.content.map(d => (
                <TableRow key={d.id}>
                  <Td className="px-3! py-1.5! font-mono text-[11px] break-all min-w-[12rem]">
                    {d.realPath}
                    {d.targetRealPath && <p className="text-on-surface-variant">→ {d.targetRealPath}</p>}
                  </Td>
                  <Td className="px-3! py-1.5!"><Badge tone="neutral">{t(`cleanup.decisionKind.${d.decision}`)}</Badge></Td>
                  <Td className="px-3! py-1.5! whitespace-nowrap">
                    {d.actor} · {new Date(d.decidedAt).toLocaleDateString(i18n.language)}
                  </Td>
                  <Td className="px-3! py-1.5! text-right">
                    <Button
                      size="sm"
                      variant="ghost"
                      icon="delete"
                      aria-label={`${t('cleanup.decisionDelete')} : ${d.realPath}`}
                      title={t('cleanup.decisionDelete')}
                      onClick={() => setTarget(d)}
                    />
                  </Td>
                </TableRow>
              ))}
            </TableBody>
          </Table>
          {pages > 1 && (
            <div className="flex items-center justify-between">
              <Button size="sm" variant="outline" disabled={page === 0} onClick={() => setPage(page - 1)}>{t('cleanup.prevPage')}</Button>
              <span className="text-xs text-on-surface-variant">{t('cleanup.pageOf', { page: page + 1, pages })}</span>
              <Button size="sm" variant="outline" disabled={page + 1 >= pages} onClick={() => setPage(page + 1)}>{t('cleanup.nextPage')}</Button>
            </div>
          )}
          <p className="text-xs text-on-surface-variant">{t('cleanup.p2ActorDisclaimer')}</p>
        </>
      )}

      <ConfirmDialog
        open={target !== null}
        title={t('cleanup.decisionDeleteTitle')}
        message={t('cleanup.decisionDeleteMessage')}
        confirmLabel={t('cleanup.decisionDelete')}
        busy={remove.isPending}
        onCancel={() => setTarget(null)}
        onConfirm={() => { if (target) remove.mutate(target.id); }}
      />
    </section>
  );
};

export default CleanupDecisions;

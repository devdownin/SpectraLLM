import { useState } from 'react';
import type { FC } from 'react';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { Badge, Button, Table, TableBody, TableHead, TableRow, Td, Th } from '../ui';
import type { BadgeTone } from '../ui';
import { useFocusTrap } from '../../hooks/useFocusTrap';
import { apiErrorMessage } from '../../lib/apiError';
import { cleaningApi } from '../../services/cleaningApi';
import type { CleaningArchiveImportStatus } from '../../types/cleaning';

const TONES: Record<CleaningArchiveImportStatus, BadgeTone> = {
  READY: 'secondary',
  ARCHIVED: 'success',
  ALREADY_ARCHIVED: 'neutral',
  NOT_IN_GED: 'neutral',
  COPY_PENDING: 'warning',
  INVALID_DATE: 'warning',
  NO_FINGERPRINT: 'warning',
  FAILED: 'error',
};

/** Relit l'Excel complété : aperçu ligne par ligne, puis archivage dans la GED après confirmation. */
export const ArchiveImportDialog: FC<{ onClose: () => void }> = ({ onClose }) => {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [file, setFile] = useState<File | null>(null);
  const modalRef = useFocusTrap<HTMLDivElement>(true, onClose);

  const mutation = useMutation({
    mutationFn: (vars: { file: File; apply: boolean }) =>
      cleaningApi.importArchive(vars.file, vars.apply).then(r => r.data),
    onSuccess: res => {
      if (!res.applied) return;
      for (const key of ['ged-documents', 'ged-document', 'cleaning-archive']) {
        void queryClient.invalidateQueries({ queryKey: [key] });
      }
    },
  });
  const result = mutation.data;
  const ready = result && !result.applied ? result.counts.READY ?? 0 : 0;

  return (
    <div
      className="fixed inset-0 z-50 bg-black/60 flex items-center justify-center p-4"
      role="dialog"
      aria-modal="true"
      aria-labelledby="cleanup-import-title"
      onClick={e => { if (e.target === e.currentTarget) onClose(); }}
    >
      <div
        ref={modalRef}
        tabIndex={-1}
        className="bg-surface-container-high border border-outline-variant/30 max-w-3xl w-full max-h-[90vh] overflow-y-auto p-6 space-y-4 shadow-2xl focus:outline-none"
      >
        <h2 id="cleanup-import-title" className="font-headline font-bold text-lg">{t('cleanup.importTitle')}</h2>
        <p className="text-sm text-on-surface-variant">{t('cleanup.importHelp')}</p>
        <input
          type="file"
          accept=".xlsx"
          aria-label={t('cleanup.importFile')}
          disabled={mutation.isPending}
          className="block w-full text-sm"
          onChange={e => {
            const picked = e.target.files?.[0] ?? null;
            setFile(picked);
            mutation.reset();
            if (picked) mutation.mutate({ file: picked, apply: false });
          }}
        />

        {mutation.isPending && <p role="status" className="text-sm text-on-surface-variant">{t('cleanup.importReading')}</p>}
        {mutation.isError && <p role="alert" className="text-sm text-error">{apiErrorMessage(mutation.error)}</p>}

        {result && result.filledRows === 0 && <p role="status" className="text-sm">{t('cleanup.importNothing')}</p>}
        {result && result.filledRows > 0 && (
          <div className="space-y-3">
            <p role="status" className="text-sm font-medium">
              {result.applied
                ? t('cleanup.importDone', { count: result.counts.ARCHIVED ?? 0 })
                : t('cleanup.importPreview', { filled: result.filledRows, ready })}
            </p>
            <ul className="flex flex-wrap gap-2">
              {(Object.entries(result.counts) as Array<[CleaningArchiveImportStatus, number]>).map(([status, count]) => (
                <li key={status}><Badge tone={TONES[status]}>{t(`cleanup.importStatus.${status}`)} · {count}</Badge></li>
              ))}
            </ul>
            <Table aria-label={t('cleanup.importTitle')} scrollContainerClassName="overflow-auto max-h-[40vh]">
              <TableHead>
                <tr>
                  {['importColRow', 'colName', 'importColDate', 'importColStatus'].map(key => (
                    <Th key={key} className="sticky top-0 z-10 bg-(--color-surface-container-high) px-3!">{t(`cleanup.${key}`)}</Th>
                  ))}
                </tr>
              </TableHead>
              <TableBody>
                {result.rows.map((row, i) => (
                  <TableRow key={`${row.row}-${i}`}>
                    <Td className="px-3! py-1.5! tabular-nums">{row.row}</Td>
                    <Td className="px-3! py-1.5! break-all">
                      {row.fileName}
                      {row.newLocation && <p className="font-mono text-[11px] text-on-surface-variant">→ {row.newLocation}</p>}
                    </Td>
                    <Td className="px-3! py-1.5! whitespace-nowrap">{row.archivedOn}</Td>
                    <Td className="px-3! py-1.5!">
                      <Badge tone={TONES[row.status]}>{t(`cleanup.importStatus.${row.status}`)}</Badge>
                      {row.detail && <p className="text-[11px] text-error">{row.detail}</p>}
                    </Td>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
            {result.truncated && <p className="text-xs text-on-surface-variant">{t('cleanup.importTruncated', { count: result.rows.length })}</p>}
            {ready > 0 && <p className="text-xs border-l-2 border-secondary pl-3 text-on-surface-variant">{t('cleanup.importEffect')}</p>}
          </div>
        )}

        <div className="flex justify-end gap-2">
          <Button variant="outline" onClick={onClose}>{t(result?.applied ? 'cleanup.close' : 'cleanup.cancel')}</Button>
          {ready > 0 && file && (
            <Button loading={mutation.isPending} onClick={() => mutation.mutate({ file, apply: true })}>
              {t('cleanup.importApply', { count: ready })}
            </Button>
          )}
        </div>
      </div>
    </div>
  );
};

export default ArchiveImportDialog;

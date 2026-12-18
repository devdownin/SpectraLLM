import type { FC, ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Button, Table, TableBody, TableHead, TableRow, Td, Th } from '../ui';
import { formatBytes } from '../../lib/formatBytes';
import type { CleaningFileItem } from '../../types/cleaning';

export type CleanupSortColumn = 'name' | 'folder' | 'date' | 'size';
export interface CleanupSort { column: CleanupSortColumn; desc: boolean }

/** Cases cochées, ou « tout ce qui correspond aux filtres » au-delà de la page. */
export interface CleanupSelection { ids: Set<number>; all: boolean }
export const EMPTY_SELECTION: CleanupSelection = { ids: new Set(), all: false };

/** Limite du serveur pour une action sur des documents cochés. */
const MAX_PICKED = 1000;

interface CleanupFileTableProps {
  label: string;
  rows: Array<{ file: CleaningFileItem; badges?: ReactNode; note?: ReactNode }>;
  total: number;
  /** Absent : la liste a un ordre fixe. */
  sort?: CleanupSort;
  onSort?: (sort: CleanupSort) => void;
  selection: CleanupSelection;
  onSelectionChange: (selection: CleanupSelection) => void;
  bulkLabel: string;
  busy: boolean;
  onBulk: () => void;
  onOpen: (file: CleaningFileItem) => void;
  onCopyPath: (path: string) => void;
}

/** Tableau dense de documents : en-tête fixe, tri par colonne, sélection et action en lot. */
export const CleanupFileTable: FC<CleanupFileTableProps> = ({
  label, rows, total, sort, onSort, selection, onSelectionChange, bulkLabel, busy, onBulk, onOpen, onCopyPath,
}) => {
  const { t, i18n } = useTranslation();
  const pageIds = rows.map(r => r.file.id);
  const pageChecked = selection.all || pageIds.every(id => selection.ids.has(id));
  const pagePartly = !pageChecked && pageIds.some(id => selection.ids.has(id));
  const count = selection.all ? total : selection.ids.size;

  const toggle = (ids: number[], on: boolean) => {
    const next = new Set(selection.all ? pageIds : selection.ids);
    for (const id of ids) {
      if (!on) next.delete(id);
      else if (next.size < MAX_PICKED) next.add(id);
    }
    onSelectionChange({ ids: next, all: false });
  };

  const header = (column: CleanupSortColumn, text: string, className = '') => {
    const active = sort?.column === column;
    return (
      <Th
        className={`sticky top-0 z-10 bg-(--color-surface-container-high) px-2! sm:px-3! ${className}`}
        aria-sort={active ? (sort.desc ? 'descending' : 'ascending') : undefined}
      >
        {onSort ? (
          <button
            type="button"
            className="inline-flex items-center gap-1 uppercase hover:text-on-surface"
            onClick={() => onSort({ column, desc: active ? !sort.desc : column === 'size' })}
          >
            {text}
            <span aria-hidden="true" className={`material-symbols-outlined text-[14px] ${active ? '' : 'opacity-0'}`}>
              {active && sort.desc ? 'arrow_downward' : 'arrow_upward'}
            </span>
          </button>
        ) : text}
      </Th>
    );
  };

  return (
    <div className="space-y-2">
      <div className="flex flex-wrap items-center gap-2 text-xs min-h-8" role="status">
        {count === 0 ? (
          <span className="text-on-surface-variant">{t('cleanup.totalResults', { count: total })}</span>
        ) : (
          <>
            <span className="font-medium">{t('cleanup.selectedDocs', { count })}</span>
            <Button size="sm" loading={busy} onClick={onBulk}>{bulkLabel}</Button>
            {!selection.all && pageChecked && total > selection.ids.size && (
              <Button size="sm" variant="ghost" onClick={() => onSelectionChange({ ids: new Set(), all: true })}>
                {t('cleanup.selectAllDocs', { count: total })}
              </Button>
            )}
            <Button size="sm" variant="ghost" onClick={() => onSelectionChange(EMPTY_SELECTION)}>
              {t('cleanup.clearSelection')}
            </Button>
          </>
        )}
      </div>
      <Table aria-label={label} scrollContainerClassName="overflow-auto max-h-[70vh]">
        <TableHead>
          <tr>
            <Th className="sticky top-0 z-10 bg-(--color-surface-container-high) px-2! sm:px-3! w-10">
              <input
                type="checkbox"
                aria-label={t('cleanup.selectPage')}
                checked={pageChecked}
                ref={el => { if (el) el.indeterminate = pagePartly; }}
                onChange={e => toggle(pageIds, e.target.checked)}
              />
            </Th>
            {header('name', t('cleanup.colName'))}
            {header('folder', t('cleanup.colLocation'), 'hidden md:table-cell')}
            {header('date', t('cleanup.colModified'), 'hidden sm:table-cell')}
            {header('size', t('cleanup.colSize'), 'text-right')}
            <Th className="sticky top-0 z-10 bg-(--color-surface-container-high) px-2! sm:px-3!"><span className="sr-only">{t('cleanup.colActions')}</span></Th>
          </tr>
        </TableHead>
        <TableBody>
          {rows.map(({ file, badges, note }) => {
            const name = file.relativePath.split('/').pop() ?? file.relativePath;
            // Le nom a déjà sa colonne : l'emplacement montre le dossier, le chemin complet reste au survol et à la copie.
            const folder = file.displayPath.endsWith(name) ? file.displayPath.slice(0, -name.length) : file.displayPath;
            return (
              <TableRow key={file.id}>
                <Td className="px-2! sm:px-3! py-1.5!">
                  <input
                    type="checkbox"
                    aria-label={t('cleanup.selectDoc', { name })}
                    checked={selection.all || selection.ids.has(file.id)}
                    onChange={e => toggle([file.id], e.target.checked)}
                  />
                </Td>
                <Td className="px-2! sm:px-3! py-1.5! max-w-[22rem]">
                  <div className="flex items-center gap-1.5 flex-wrap">
                    <button type="button" onClick={() => onOpen(file)} className="font-medium text-left break-words min-w-0 hover:underline">
                      {name}
                    </button>
                    {badges}
                  </div>
                  <p className="md:hidden font-mono text-[11px] break-all text-on-surface-variant">{file.displayPath}</p>
                  {note && <p className="text-[11px] text-on-surface-variant">{note}</p>}
                </Td>
                <Td className="px-2! sm:px-3! py-1.5! hidden md:table-cell font-mono text-[11px] break-all text-on-surface-variant" title={file.displayPath}>{folder}</Td>
                <Td className="px-2! sm:px-3! py-1.5! hidden sm:table-cell whitespace-nowrap">
                  {file.modifiedAt ? new Date(file.modifiedAt).toLocaleDateString(i18n.language) : '—'}
                </Td>
                <Td className="px-2! sm:px-3! py-1.5! text-right whitespace-nowrap tabular-nums">{formatBytes(file.sizeBytes, i18n.language)}</Td>
                <Td className="px-2! sm:px-3! py-1.5! text-right">
                  {file.webUrl ? (
                    <a
                      href={file.webUrl}
                      target="_blank"
                      rel="noopener noreferrer"
                      aria-label={`${t('cleanup.openInSharePoint')} : ${name}`}
                      title={t('cleanup.openInSharePoint')}
                      className="inline-flex h-8 px-3 items-center text-primary"
                    >
                      <span aria-hidden="true" className="material-symbols-outlined text-[16px]">open_in_new</span>
                    </a>
                  ) : (
                    <Button
                      size="sm"
                      variant="ghost"
                      icon="content_copy"
                      aria-label={`${t('cleanup.copyPath')} : ${name}`}
                      title={t('cleanup.copyPath')}
                      onClick={() => onCopyPath(file.displayPath)}
                    />
                  )}
                </Td>
              </TableRow>
            );
          })}
        </TableBody>
      </Table>
    </div>
  );
};

export default CleanupFileTable;

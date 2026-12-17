import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { toast } from 'sonner';
import { gedApi } from '../services/api';
import { apiErrorMessage } from '../lib/apiError';
import type { ApprovalStatus, IngestedFile, RankingSignals } from '../types/api';
import { Button, Field, Input, Select } from './ui';

type Tri = '' | 'true' | 'false';

const toTri = (v: boolean | null | undefined): Tri => (v == null ? '' : v ? 'true' : 'false');

/**
 * Signaux de classement d'un document (version en vigueur, date d'effet, approbation).
 * Ils ne changent la recherche que si le bonus GED est activé côté serveur.
 */
export function RankingSignalsEditor({ doc }: { doc: IngestedFile }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [current, setCurrent] = useState<Tri>(toTri(doc.currentVersion));
  const [effective, setEffective] = useState(doc.effectiveDate ?? '');
  const [approval, setApproval] = useState<ApprovalStatus | ''>(doc.approvalStatus ?? '');

  useEffect(() => {
    setCurrent(toTri(doc.currentVersion));
    setEffective(doc.effectiveDate ?? '');
    setApproval(doc.approvalStatus ?? '');
  }, [doc.sha256, doc.currentVersion, doc.effectiveDate, doc.approvalStatus]);

  const dirty = current !== toTri(doc.currentVersion)
    || effective !== (doc.effectiveDate ?? '')
    || approval !== (doc.approvalStatus ?? '');

  const mutation = useMutation({
    mutationFn: (signals: RankingSignals) => gedApi.updateRanking(doc.sha256, signals),
    onSuccess: () => {
      toast.success(t('documents.ranking.saved'));
      queryClient.invalidateQueries({ queryKey: ['ged-document'] });
      queryClient.invalidateQueries({ queryKey: ['ged-documents'] });
    },
    onError: (err) => toast.error(t('documents.ranking.failed'), { description: apiErrorMessage(err) }),
  });

  const fromCleaning = doc.versionFamily?.startsWith('cleaning:');

  return (
    <section className="space-y-3" aria-labelledby="ranking-signals-title">
      <h4 id="ranking-signals-title" className="text-[11px] font-bold uppercase tracking-widest text-outline">
        {t('documents.ranking.title')}
      </h4>
      <p className="text-xs text-on-surface-variant">{t('documents.ranking.help')}</p>
      <div className="grid grid-cols-1 sm:grid-cols-3 gap-3">
        <Field
          label={t('documents.ranking.currentVersion')}
          description={fromCleaning ? t('documents.ranking.fromCleaning') : undefined}
        >
          {(p) => (
            <Select {...p} value={current} onChange={(e) => setCurrent(e.target.value as Tri)}>
              <option value="">{t('documents.ranking.unset')}</option>
              <option value="true">{t('documents.ranking.yes')}</option>
              <option value="false">{t('documents.ranking.no')}</option>
            </Select>
          )}
        </Field>
        <Field label={t('documents.ranking.effectiveDate')}>
          {(p) => <Input {...p} type="date" value={effective} onChange={(e) => setEffective(e.target.value)} />}
        </Field>
        <Field label={t('documents.ranking.approval')}>
          {(p) => (
            <Select {...p} value={approval} onChange={(e) => setApproval(e.target.value as ApprovalStatus | '')}>
              <option value="">{t('documents.ranking.unset')}</option>
              <option value="DRAFT">{t('documents.ranking.draft')}</option>
              <option value="APPROVED">{t('documents.ranking.approved')}</option>
            </Select>
          )}
        </Field>
      </div>
      <Button
        size="sm"
        disabled={!dirty || mutation.isPending}
        onClick={() => mutation.mutate({
          currentVersion: current === '' ? null : current === 'true',
          effectiveDate: effective || null,
          approvalStatus: approval || null,
        })}
      >
        {t('documents.ranking.save')}
      </Button>
    </section>
  );
}

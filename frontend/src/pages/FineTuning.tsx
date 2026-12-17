import { useContextSearchParams } from '../hooks/useContextSearchParams';
import { useViewState } from '../hooks/useViewState';
import { useState, useEffect, useMemo, useRef, useCallback } from 'react';
import type { FC } from 'react';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import { Link, useLocation } from 'react-router-dom';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import * as z from 'zod';
import { toast } from 'sonner';
import { useSse } from '../hooks/useSse';
import type { TrainingLog } from '../types/api';
import { configApi, fineTuningApi, recipeApi } from '../services/api';
import { resolveTrainableBase, shouldReplace, suggestModelName } from '../lib/fineTuningPrefill';
import {
  progressOfLogLine, mergeLossPoint, epochInProgress, trainingProgressPercent,
} from '../lib/trainingProgress';
import type { LossPoint } from '../lib/trainingProgress';
import { PIPELINE_STEPS, stepStates, isTerminal } from '../lib/fineTuningSteps';
import type { JobStatus } from '../lib/fineTuningSteps';
import { apiErrorMessage } from '../lib/apiError';
import { etaMs, formatEta } from '../hooks/useGlobalTasks';
import LossChart from '../components/charts/LossChart';
import ConfirmDialog from '../components/ConfirmDialog';
import { PageHeader, Button, StatusBadge, WorkList, WorkListRow, ListFeedback, ListTools, CountUp } from '../components/ui';

// ── Types ────────────────────────────────────────────────────────────────────

interface FineTuningJob {
  jobId: string;
  status: JobStatus;
  modelName: string;
  baseModel: string;
  datasetSize: number;
  currentStep: string;
  currentEpoch: number | null;
  totalEpochs: number;
  loss: number | null;
  evalLoss: number | null;
  outputPath: string | null;
  error: string | null;
  /** Phase atteinte à l'échec — situe l'échec sur la barre d'étapes. Null avant introduction. */
  failedPhase: JobStatus | null;
  /**
   * Évaluation enchaînée après l'enregistrement du modèle. Null si elle n'a pas été demandée —
   * ou si le job est antérieur au chaînage.
   */
  evaluationId: string | null;
  createdAt: string;
  completedAt: string | null;
  parameters: {
    loraRank: number;
    loraAlpha: number;
    epochs: number;
    learningRate: number;
    minConfidence: number;
    valSplit: number;
    packingEnabled?: boolean;
    dpoEnabled?: boolean;
    orpoEnabled?: boolean;
    exportGguf?: boolean;
    autoEvaluate?: boolean;
    ggufQuantization?: 'Q4_K_M' | 'Q5_K_M' | 'Q8_0';
  };
}

interface QuantizationOption {
  id: 'Q4_K_M' | 'Q5_K_M' | 'Q8_0';
  bitsPerWeight: number;
  relativeSizeRatio: number;
  estimatedSizeGb7B: number;
  qualityRetentionPct: number;
  defaultOption: boolean;
  recommendedUse: string;
}

interface ModelLineageEntry {
  id: string;
  modelName: string;
  version: number;
  jobId: string | null;
  baseModel: string | null;
  quantization: string | null;
  ggufSizeBytes: number | null;
  datasetSize: number;
  corpusDocumentCount: number;
  trainingLoss: number | null;
  evalLoss: number | null;
  evaluationId: string | null;
  evaluationScore: number | null;
  createdAt: string;
}

const DEFAULT_QUANTIZATIONS: QuantizationOption[] = [
  { id: 'Q4_K_M', bitsPerWeight: 4.85, relativeSizeRatio: 0.57, estimatedSizeGb7B: 4.4, qualityRetentionPct: 96.5, defaultOption: false, recommendedUse: '' },
  { id: 'Q5_K_M', bitsPerWeight: 5.69, relativeSizeRatio: 0.67, estimatedSizeGb7B: 5.1, qualityRetentionPct: 98.5, defaultOption: false, recommendedUse: '' },
  { id: 'Q8_0', bitsPerWeight: 8.50, relativeSizeRatio: 1.00, estimatedSizeGb7B: 7.6, qualityRetentionPct: 99.9, defaultOption: true, recommendedUse: '' },
];

// ── Pipeline step bar ─────────────────────────────────────────────────────
// Les étapes et leur état vivent dans lib/fineTuningSteps : la règle était intestable tant
// qu'elle tenait dans des ternaires du JSX — et le jalon final n'était jamais allumé (S6).

interface StepBarProps { job: FineTuningJob }

const StepBar: FC<StepBarProps> = ({ job }) => {
  const { t } = useTranslation();
  const states = stepStates(job.status, job.failedPhase);

  return (
    <div className="flex items-center w-full">
      {PIPELINE_STEPS.map((step, i) => {
        const isDone    = states[i] === 'done';
        const isActive  = states[i] === 'active';
        const isFailed  = states[i] === 'failed';
        const isStopped = states[i] === 'stopped';
        const isTraining = isActive && step.status === 'TRAINING';
        // Flow connector: the connector right before the active step
        const isFlowConnector = isDone && states[i + 1] === 'active';

        return (
          <div key={step.status} className="flex items-center flex-1 last:flex-none">
            <div className="flex flex-col items-center gap-1.5">
              <div className="relative">
                {/* Double radar rings for active step */}
                {isActive && (
                  <>
                    <div className="absolute -inset-[6px] border border-secondary/55 ripple-ring pointer-events-none" />
                    <div className="absolute -inset-[6px] border border-secondary/25 ripple-ring-delayed pointer-events-none" />
                  </>
                )}
                {/* Slow orbit ring for TRAINING specifically */}
                {isTraining && (
                  <div className="absolute -inset-[4px] border-t border-primary/50 orbit-ring pointer-events-none" />
                )}
                <div
                  aria-current={isActive ? 'step' : undefined}
                  className={`w-9 h-9 flex items-center justify-center border transition-all relative z-10 ${
                    isFailed  ? 'border-error bg-error/10 text-error' :
                    isStopped ? 'border-on-surface-variant bg-surface-variant/40 text-on-surface-variant' :
                    isDone    ? 'border-primary bg-primary/10 text-primary' :
                    isActive  ? 'border-secondary bg-secondary/10 text-secondary' :
                                'border-outline-variant/30 text-outline'
                  }`}>
                  <span aria-hidden="true" className="material-symbols-outlined text-sm">{step.icon}</span>
                </div>
              </div>
              <span className={`font-label text-[10px] uppercase tracking-widest ${
                isFailed  ? 'text-error' :
                isStopped ? 'text-on-surface-variant' :
                isDone    ? 'text-primary' :
                isActive  ? 'text-secondary' :
                            'text-outline'
              }`}>{t(`fineTuning.steps.${step.status}`)}</span>
            </div>
            {i < PIPELINE_STEPS.length - 1 && (
              <div className={`relative flex-1 h-px mx-1 mb-5 overflow-hidden ${
                isDone ? 'bg-primary/30' : 'bg-outline-variant/20'
              }`}>
                {/* Solid primary fill for fully completed segments */}
                {isDone && !isFlowConnector && (
                  <div className="absolute inset-0 bg-primary" />
                )}
                {/* Animated flow particle on the segment leading to active step */}
                {isFlowConnector && (
                  <div className="absolute inset-0 flow-connector" />
                )}
              </div>
            )}
          </div>
        );
      })}
    </div>
  );
};

// ── Job status color ─────────────────────────────────────────────────────────

/** Durée écoulée d'un job, en millisecondes (jusqu'à sa fin s'il est terminé). */
const jobDurationMs = (job: { createdAt: string; completedAt: string | null }, now: number) => {
  const start = Date.parse(job.createdAt);
  if (Number.isNaN(start)) return null;
  const end = job.completedAt ? Date.parse(job.completedAt) : now;
  return Number.isNaN(end) || end < start ? null : end - start;
};

// ── Validation Schema ────────────────────────────────────────────────────────
// Construit avec t() pour que les messages de validation suivent la langue.

const makeTrainingSchema = (t: TFunction) => z.object({
  modelName: z.string()
    .min(3, t('fineTuning.nameMin'))
    .regex(/^[a-z0-9-_]+$/, t('fineTuning.namePattern')),
  baseModel: z.string().min(1, t('fineTuning.baseRequired')),
  epochs: z.number().min(1).max(50),
  loraRank: z.number().min(4).max(256),
  minConfidence: z.number().min(0).max(1),
  valSplit: z.number().min(0).max(0.5),
  packingEnabled: z.boolean().optional(),
  dpoEnabled: z.boolean().optional(),
  orpoEnabled: z.boolean().optional(),
  exportGguf: z.boolean().optional(),
  autoEvaluate: z.boolean().optional(),
  ggufQuantization: z.enum(['Q4_K_M', 'Q5_K_M', 'Q8_0']).optional(),
});

type TrainingFormValues = z.infer<ReturnType<typeof makeTrainingSchema>>;

interface Recipe {
  name: string;
  displayName: string;
  description: string;
}

// ── Main component ───────────────────────────────────────────────────────────

const FineTuning: FC = () => {
  const { t, i18n } = useTranslation();
  const [logs, setLogs] = useState<TrainingLog[]>([]);
  const listRef = useRef<HTMLDivElement>(null);
  const [autoScroll, setAutoScroll] = useState(true);

  const [jobsLoading, setJobsLoading] = useState(true);
  const [jobsError, setJobsError] = useState(false);
  const [historySearch, setHistorySearch] = useViewState('training.search', '');
  const [historyStatus, setHistoryStatus] = useViewState('training.status', 'all');
  const [historySort, setHistorySort] = useViewState('training.sort', 'recent');
  const [jobs, setJobs] = useState<FineTuningJob[]>([]);
  const [targetParams, setTargetParams] = useContextSearchParams();
  const location = useLocation();
  const targetJob = targetParams.get('job');
  const [targetMissing, setTargetMissing] = useState(false);
  const [activeJob, setActiveJob] = useState<FineTuningJob | null>(null);
  const [showForm, setShowForm] = useState(false);
  const jobRestoredRef = useRef(false);
  const [submitting, setSubmitting] = useState(false);
  const [confirmingCancel, setConfirmingCancel] = useState(false);
  const [cancelling, setCancelling] = useState(false);
  const [loadingTelemetry, setLoadingTelemetry] = useState(false);
  /** La trace affichée n'est qu'une queue : le journal complet est plus long sur disque. */
  const [telemetryTruncated, setTelemetryTruncated] = useState(false);
  const [lossHistory, setLossHistory] = useState<LossPoint[]>([]);
  /** Disponibilité de l'exécuteur, connue AVANT la soumission (S18). */
  const [unavailableReason, setUnavailableReason] = useState<string | null>(null);
  /** Horloge : le suivi doit vieillir en continu, le sondage seul ne rafraîchit rien entre deux ticks. */
  const [now, setNow] = useState(() => Date.now());

  const trainingSchema = useMemo(() => makeTrainingSchema(t), [t]);

  const { register, handleSubmit, watch, reset, setValue, getValues, formState: { errors } } = useForm<TrainingFormValues>({
    resolver: zodResolver(trainingSchema),
    defaultValues: {
      modelName: localStorage.getItem('spectra_ft_name') || 'spectra-domain',
      baseModel: localStorage.getItem('spectra_ft_base') || 'phi3',
      epochs: parseInt(localStorage.getItem('spectra_ft_epochs') || '3'),
      loraRank: parseInt(localStorage.getItem('spectra_ft_lora') || '64'),
      minConfidence: parseFloat(localStorage.getItem('spectra_ft_conf') || '0.8'),
      valSplit: parseFloat(localStorage.getItem('spectra_ft_valsplit') || '0.1'),
      packingEnabled: false,
      dpoEnabled: false,
      orpoEnabled: false,
      exportGguf: false,
      autoEvaluate: false,
      ggufQuantization: 'Q8_0',
    }
  });

  const [recipes, setRecipes] = useState<Recipe[]>([]);
  const [loadingRecipe, setLoadingRecipe] = useState(false);
  const [quantizations, setQuantizations] = useState<QuantizationOption[]>(DEFAULT_QUANTIZATIONS);
  const [lineage, setLineage] = useState<ModelLineageEntry[]>([]);

  useEffect(() => {
    recipeApi.list().then(r => setRecipes(r.data ?? [])).catch(() => {});
    fineTuningApi.getQuantizations?.()?.then(r => {
      if (Array.isArray(r.data) && r.data.length > 0) setQuantizations(r.data);
    }).catch(() => {});
    fineTuningApi.getLineage?.()?.then(r => {
      if (Array.isArray(r.data)) setLineage(r.data);
    }).catch(() => {});
    // Le motif d'indisponibilité nomme la commande à lancer : l'afficher avant que l'utilisateur
    // n'ait rempli le formulaire vaut mieux qu'après.
    fineTuningApi.getAvailability()
      .then(r => setUnavailableReason(r.data?.available ? null : (r.data?.reason ?? null)))
      .catch(() => {});
  }, []);

  // Une seconde suffit pour un temps écoulé, et l'horloge ne tourne que s'il y a à compter.
  const jobRunning = activeJob != null && !isTerminal(activeJob.status);
  useEffect(() => {
    if (!jobRunning) return;
    const id = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(id);
  }, [jobRunning]);

  // ── Modèle actif → affichage + préremplissage des champs de nom ────────────
  // Le GGUF actuellement servi n'est PAS ré-entraînable : le champ baseModel doit
  // référencer une base du catalogue (base_models.json) ou un repo HF. On affiche
  // donc le modèle actif et on en dérive : (1) un nom suggéré pour le modèle
  // fine-tuné, (2) la base entraînable la plus plausible — métadonnée baseModel
  // d'un modèle déjà fine-tuné, correspondance hfRepo, ou alias du catalogue
  // contenu dans le nom. Une valeur SAISIE par l'utilisateur n'est jamais écrasée :
  // seuls les défauts génériques et nos propres suggestions précédentes le sont.
  const [activeModel, setActiveModel] = useState('');
  const [suggestedBase, setSuggestedBase] = useState('');
  /** Catalogue des bases entraînables (base_models.json) : alimente la datalist du champ. */
  const [baseCatalog, setBaseCatalog] = useState<{ alias: string; hfRepo?: string; description?: string }[]>([]);

  useEffect(() => {
    (async () => {
      try {
        const [cfgRes, modelsRes, catalogRes] = await Promise.all([
          configApi.getModelConfig(),
          configApi.getModels().catch(() => ({ data: [] as any[] })),
          fineTuningApi.getBaseModels().catch(() => ({ data: [] as any[] })),
        ]);
        const catalog: any[] = Array.isArray(catalogRes.data) ? catalogRes.data : [];
        setBaseCatalog(catalog.filter(c => c?.alias));

        const active: string = cfgRes.data?.model ?? '';
        if (!active) return;
        setActiveModel(active);

        const registry: any[] = Array.isArray(modelsRes.data) ? modelsRes.data : [];
        const base = resolveTrainableBase(active, registry, catalog);
        if (base) setSuggestedBase(base);

        const suggestedName = suggestModelName(active);
        const prevName = localStorage.getItem('spectra_ft_suggested_name');
        if (shouldReplace(getValues('modelName'), 'spectra-domain', prevName)) {
          setValue('modelName', suggestedName, { shouldValidate: true });
        }
        localStorage.setItem('spectra_ft_suggested_name', suggestedName);

        if (base) {
          const prevBase = localStorage.getItem('spectra_ft_suggested_base');
          if (shouldReplace(getValues('baseModel'), 'phi3', prevBase)) {
            setValue('baseModel', base, { shouldValidate: true });
          }
          localStorage.setItem('spectra_ft_suggested_base', base);
        }
      } catch { /* API indisponible : le formulaire garde ses défauts */ }
    })();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const loadRecipe = async (name: string) => {
    setLoadingRecipe(true);
    try {
      const res = await recipeApi.get(name);
      const r = res.data;
      reset({
        modelName: formValues.modelName, // keep user-chosen name
        baseModel: r.baseModel ?? 'phi3',
        epochs: r.epochs ?? 3,
        loraRank: r.loraRank ?? 64,
        minConfidence: r.minConfidence ?? 0.8,
        valSplit: r.valSplit ?? 0.1,
        packingEnabled: r.packingEnabled ?? false,
        dpoEnabled: r.dpoEnabled ?? false,
        orpoEnabled: r.orpoEnabled ?? false,
      });
    } catch {
      // Action utilisateur explicite : signaler l'échec plutôt que de ne rien faire.
      toast.error(t('fineTuning.recipeLoadFailed'));
    }
    finally { setLoadingRecipe(false); }
  };

  const exportRecipe = async () => {
    try {
      const res = await recipeApi.export({
        modelName: formValues.modelName,
        baseModel: formValues.baseModel,
        loraRank: formValues.loraRank,
        loraAlpha: formValues.loraRank * 2,
        epochs: formValues.epochs,
        learningRate: 0.0002,
        minConfidence: formValues.minConfidence,
        packingEnabled: formValues.packingEnabled ?? false,
        dpoEnabled: formValues.dpoEnabled ?? false,
      });
      const url = URL.createObjectURL(new Blob([res.data]));
      const a = document.createElement('a');
      a.href = url;
      a.download = `${formValues.modelName || 'recipe'}.yml`;
      a.click();
      URL.revokeObjectURL(url);
    } catch {
      toast.error(t('fineTuning.exportRecipeFailed'));
    }
  };

  const formValues = watch();

  useEffect(() => {
    localStorage.setItem('spectra_ft_name', formValues.modelName || '');
    localStorage.setItem('spectra_ft_base', formValues.baseModel || '');
    localStorage.setItem('spectra_ft_epochs', (formValues.epochs || 3).toString());
    localStorage.setItem('spectra_ft_lora', (formValues.loraRank || 64).toString());
    localStorage.setItem('spectra_ft_conf', (formValues.minConfidence || 0.8).toString());
    localStorage.setItem('spectra_ft_valsplit', (formValues.valSplit ?? 0.1).toString());
  }, [formValues]);

  // ── SSE logs + loss extraction ────────────────────────────────────────────
  // Mirror the current epoch in a ref so this effect depends ONLY on newLog. Depending on
  // currentEpoch made it re-run on every epoch tick, re-appending the same log line and
  // recording the previous message's loss under the new epoch (phantom loss point).
  const currentEpochRef = useRef<number | null | undefined>(activeJob?.currentEpoch);
  currentEpochRef.current = activeJob?.currentEpoch;
  // Même raison pour le job affiché : le flux est global, il faut écarter les lignes d'un AUTRE
  // job — sans quoi consulter un job terminé lui attribue la sortie du run en cours.
  const activeJobIdRef = useRef<string | undefined>(activeJob?.jobId);
  activeJobIdRef.current = activeJob?.jobId;

  /**
   * Traite UNE ligne de télémétrie. Branché sur le rappel de `useSse` et non sur son dernier
   * message : deux évènements arrivés entre deux rendus n'en laissaient qu'un seul observable,
   * si bien que le compteur « N events » affirmait une complétude qu'il ne pouvait pas tenir.
   * Tout passe par des mises à jour fonctionnelles — le rappel n'a besoin d'aucun état frais.
   */
  const handleLogLine = useCallback((line: TrainingLog) => {
    // Une ligne sans jobId est un message global : elle concerne tout le monde.
    if (line.jobId && activeJobIdRef.current && line.jobId !== activeJobIdRef.current) return;
    setLogs(prev => [...prev.slice(-999), line]);
    // Valeurs fournies par le trainer si celui-ci les émet, relues dans le texte sinon.
    const parsed = progressOfLogLine(line);
    if (!parsed) return;
    // L'époque de la LIGNE prime sur celle du job : le sondage a jusqu'à 4 s de retard, et
    // rattachait donc la loss à la mauvaise abscisse. Elle est fractionnaire, ce qui donne un
    // point par étape au lieu d'un seul par époque — l'ancien code écrasait tout le reste.
    const epoch = parsed.epoch ?? currentEpochRef.current;
    if (epoch == null) return;
    const point: LossPoint = { epoch };
    if (parsed.loss !== undefined) point.loss = parsed.loss;
    if (parsed.evalLoss !== undefined) point.evalLoss = parsed.evalLoss;
    setLossHistory(prev => mergeLossPoint(prev, point));
  }, []);

  const { status: sseStatus } = useSse<TrainingLog>('/api/sse/training-logs', {
    onMessage: handleLogLine,
  });

  useEffect(() => {
    if (autoScroll && listRef.current) {
      listRef.current.scrollTop = listRef.current.scrollHeight;
    }
  }, [logs, autoScroll]);

  /**
   * Sélectionne un job à suivre, en **repartant d'un moniteur vide**. Sans cette remise à zéro,
   * cliquer sur un job de l'historique lui attribuait la courbe et les lignes du job précédent :
   * les deux séries vivent dans l'état de la page, rien ne les rattachait au job affiché.
   */
  const selectJob = useCallback((job: FineTuningJob) => {
    // Comparaison via la ref (et non l'état capturé) pour que le rappel reste stable, et mise à
    // jour immédiate de celle-ci : une ligne SSE arrivant avant le prochain rendu doit déjà être
    // filtrée sur le NOUVEAU job.
    const changed = activeJobIdRef.current !== job.jobId;
    if (changed) {
      setLogs([]);
      setLossHistory([]);
    }
    activeJobIdRef.current = job.jobId;
    setActiveJob(job);
    if (changed) loadTelemetry(job.jobId);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  /**
   * Recharge la trace persistée du job : le flux SSE ne rejoue rien, ni à un client qui arrive en
   * cours de route, ni pour un job terminé. Sans cet appel, un simple rechargement de page
   * effaçait définitivement le suivi d'un run de plusieurs heures.
   *
   * Les lignes déjà écrites ne sont pas rediffusées par le SSE : pas de doublon à craindre.
   */
  const loadTelemetry = async (jobId: string) => {
    setLoadingTelemetry(true);
    try {
      const res = await fineTuningApi.getTelemetry(jobId);
      const { logs: persisted = [], losses = [], totalLogLines = 0, capped = false } = res.data ?? {};
      // La trace ne remplace l'état courant que si le job affiché n'a pas changé entre-temps
      // (l'utilisateur peut cliquer deux fois plus vite que le réseau ne répond).
      if (activeJobIdRef.current !== jobId) return;
      setLogs(persisted.map((l: { timestamp: string; level: string; message: string }) => ({
        timestamp: l.timestamp,
        level: (l.level as TrainingLog['level']) ?? 'INFO',
        message: l.message,
        jobId,
      })));
      setLossHistory(losses.map((p: LossPoint) => ({
        epoch: p.epoch,
        ...(p.loss != null ? { loss: p.loss } : {}),
        ...(p.evalLoss != null ? { evalLoss: p.evalLoss } : {}),
      })));
      setTelemetryTruncated(capped || totalLogLines > persisted.length);
    } catch {
      // Trace indisponible (job purgé, API occupée) : le direct prend le relais, rien à signaler.
    } finally {
      setLoadingTelemetry(false);
    }
  };

  // ── Load job history ──────────────────────────────────────────────────────
  const loadJobs = useCallback(async () => {
    setJobsError(false);
    try {
      const res = await fineTuningApi.getJobs();
      const list: FineTuningJob[] = res.data;
      const sorted = list.sort((a, b) => b.createdAt.localeCompare(a.createdAt));
      setJobs(sorted);
      // Restore active job once on initial load (page reload while a job is running)
      if (!jobRestoredRef.current && sorted.length > 0) {
        jobRestoredRef.current = true;
        if (!targetJob) { const inFlight = sorted.find(j => !isTerminal(j.status)); if (inFlight) selectJob(inFlight); }
      }
    } catch { setJobsError(true); } finally { setJobsLoading(false); }
  }, [selectJob, targetJob]);

  useEffect(() => { loadJobs(); }, [loadJobs]);

  useEffect(() => {
    if (!targetJob) return;
    let current = true;
    setTargetMissing(false); setActiveJob(null);
    fineTuningApi.getJob(targetJob).then(response => { if (current) selectJob(response.data); }).catch(() => { if (current) setTargetMissing(true); });
    return () => { current = false; };
  }, [targetJob, selectJob]);

  // ── Poll active job ───────────────────────────────────────────────────────
  useEffect(() => {
    if (!activeJob) return;
    if (isTerminal(activeJob.status)) return;

    let failures = 0;
    const interval = setInterval(async () => {
      try {
        const res = await fineTuningApi.getJob(activeJob.jobId);
        failures = 0;
        const job: FineTuningJob = res.data;
        setActiveJob(job);
        // Filet de sécurité quand le flux SSE est coupé : le sondage alimente la courbe à partir
        // de l'état du job. La FUSION est essentielle — remplacer le point effaçait l'eval_loss
        // déjà déposée par le SSE, c'est-à-dire la seule courbe qui signale le sur-apprentissage.
        if (job.currentEpoch !== null && (job.loss !== null || job.evalLoss !== null)) {
          const point: LossPoint = { epoch: job.currentEpoch };
          if (job.loss !== null) point.loss = job.loss;
          if (job.evalLoss !== null) point.evalLoss = job.evalLoss;
          setLossHistory(prev => mergeLossPoint(prev, point));
        }
        if (isTerminal(job.status)) {
          clearInterval(interval);
          loadJobs();
          if (job.status === 'CANCELLED') {
            // Ni succès ni incident : l'utilisateur sait déjà ce qui s'est passé, il l'a demandé.
            toast.info(i18n.t('fineTuning.cancelled'), {
              description: i18n.t('fineTuning.cancelledDesc', { name: job.modelName }),
            });
          } else if (job.status === 'COMPLETED') {
            // Le job produit un adaptateur LoRA sur disque ; l'export GGUF + l'enregistrement
            // dans llama-server sont des étapes distinctes (ne pas prétendre qu'il est déployé).
            toast.success(i18n.t('fineTuning.complete'), {
              description: i18n.t('fineTuning.completeDesc', { name: job.modelName }),
            });
          } else {
            toast.error(i18n.t('fineTuning.failed'), { description: job.error ?? undefined });
          }
        }
      } catch {
        // Tolérer les erreurs transitoires (API occupée pendant l'entraînement CPU) :
        // ne stopper le monitoring qu'après plusieurs échecs consécutifs.
        if (++failures >= 5) clearInterval(interval);
      }
    }, 4000);

    return () => clearInterval(interval);
  }, [activeJob?.jobId, activeJob?.status, loadJobs, i18n]);

  // ── Submit new job ────────────────────────────────────────────────────────
  const onFormSubmit = async (data: TrainingFormValues) => {
    setSubmitting(true);
    try {
      const res = await fineTuningApi.createJob(data);
      const job: FineTuningJob = res.data;
      selectJob(job);   // remet à zéro courbe et télémétrie du job précédent
      setShowForm(false);
      toast.success(t('fineTuning.submitted'), { description: t('fineTuning.submittedId', { id: job.jobId.slice(0, 8) }) });
    } catch (err: unknown) {
      // apiErrorMessage lit aussi « error » : le refus 409 (« un entraînement est déjà en
      // cours ») était sinon remplacé par « Request failed with status code 409 ».
      toast.error(t('fineTuning.submitError'), { description: apiErrorMessage(err) });
    } finally {
      setSubmitting(false);
    }
  };

  // ── Annuler le job en cours ───────────────────────────────────────────────
  // L'API et le centre d'activité global le permettaient déjà ; la page dédiée au fine-tuning
  // était le seul endroit d'où l'on ne pouvait PAS arrêter un entraînement qui monopolise la
  // machine pendant des heures et bloque toute autre soumission.
  const cancelActiveJob = async () => {
    if (!activeJob) return;
    setCancelling(true);
    try {
      await fineTuningApi.cancelJob(activeJob.jobId);
      toast.info(t('fineTuning.cancelRequested'), { description: activeJob.modelName });
      loadJobs();   // le sondage bascule le job en FAILED/« Annulé » au tick suivant
    } catch (err: unknown) {
      toast.error(t('fineTuning.cancelFailed'), { description: apiErrorMessage(err) });
    } finally {
      setCancelling(false);
      setConfirmingCancel(false);
    }
  };

  /** Copie le journal affiché : le diagnostic d'un échec commence souvent par un copier-coller. */
  const copyLogs = async () => {
    const text = logs.map(l => `[${l.timestamp}] [${l.level}] ${l.message}`).join('\n');
    try {
      await navigator.clipboard.writeText(text);
      toast.success(t('fineTuning.logsCopied'));
    } catch {
      toast.error(t('fineTuning.copyLogs'));
    }
  };

  // ── Derived progress ──────────────────────────────────────────────────────
  // `!= null` et non la véracité : une époque à 0 est une progression CONNUE (0 %). Testée pour
  // sa véracité, elle masquait tout le bloc pendant la première époque — le tiers d'un run par
  // défaut, et le moment où l'utilisateur a le plus besoin de voir que ça avance.
  const epochProgress = trainingProgressPercent(activeJob?.currentEpoch, activeJob?.totalEpochs);
  const elapsedMs = activeJob ? jobDurationMs(activeJob, now) : null;
  // Réutilise l'extrapolation du centre d'activité : une seule règle d'ETA dans l'application.
  const remainingMs = activeJob && !isTerminal(activeJob.status)
    ? etaMs({
        status: 'running',
        progress: epochProgress !== null ? epochProgress / 100 : null,
        startedAt: activeJob.createdAt,
      }, now)
    : null;

  const openJob = (job: FineTuningJob) => { selectJob(job); const next = new URLSearchParams(targetParams); next.set('job', job.jobId); setTargetParams(next); };
  const visibleJobs = jobs.filter(job => (historyStatus === 'all' || (historyStatus === 'RUNNING' ? !isTerminal(job.status) && job.status !== 'PENDING' : job.status === historyStatus)) && `${job.modelName} ${job.jobId} ${job.baseModel}`.toLowerCase().includes(historySearch.toLowerCase())).sort((a, b) => historySort === 'name' ? a.modelName.localeCompare(b.modelName) : b.createdAt.localeCompare(a.createdAt));
  const prepareRestart = (job: FineTuningJob) => {
    reset({ ...getValues(), ...job.parameters, modelName: job.modelName, baseModel: job.baseModel, packingEnabled: job.parameters?.packingEnabled ?? false, dpoEnabled: job.parameters?.dpoEnabled ?? false, orpoEnabled: job.parameters?.orpoEnabled ?? false, exportGguf: job.parameters?.exportGguf ?? false, autoEvaluate: job.parameters?.autoEvaluate ?? false, ggufQuantization: job.parameters?.ggufQuantization ?? 'Q8_0' });
    setShowForm(true);
    toast.info(t('workList.restartHint'));
    window.scrollTo({ top: 0, behavior: 'smooth' });
  };

  return (
    <div className="space-y-6 animate-in fade-in duration-700">

      {/* Header */}
      {targetMissing && <p role="alert">{t('detail.missingTarget')}</p>}
      <PageHeader
        kicker={t('fineTuning.kicker')}
        title={t('fineTuning.title')}
        primaryAction={
          <Button
            variant={showForm ? 'secondary' : 'primary'}
            icon={showForm ? 'close' : 'add'}
            onClick={() => setShowForm(v => !v)}
          >
            {showForm ? t('fineTuning.cancel') : t('fineTuning.newJob')}
          </Button>
        }
      />

      {/* ── New Job Form ── */}
      {showForm && (
        <section className="bg-surface-container p-8 border-l-4 border-primary animate-in slide-in-from-top-2 duration-300">
          <div className="flex items-center justify-between mb-6">
            <h3 className="font-headline text-lg font-bold uppercase tracking-tight">{t('fineTuning.configure')}</h3>
            <button type="button" onClick={exportRecipe}
              className="text-[11px] font-label uppercase tracking-widest text-on-surface-variant hover:text-on-surface flex items-center gap-1 transition-colors">
              <span className="material-symbols-outlined text-sm">download</span>{t('fineTuning.exportRecipe')}
            </button>
          </div>

          {unavailableReason && (
            <div role="alert" className="mb-6 p-4 bg-error/10 border border-error/30 space-y-1">
              <p className="font-label text-[11px] uppercase tracking-widest text-error">
                {t('fineTuning.unavailable')}
              </p>
              {/* Le motif du backend nomme la commande à lancer : le rendre tel quel. */}
              <p className="text-[11px] text-on-surface-variant leading-relaxed">{unavailableReason}</p>
            </div>
          )}

          {activeModel && (
            <div className="mb-6 flex flex-wrap items-center gap-2">
              <span className="material-symbols-outlined text-sm text-primary">memory</span>
              <span className="font-label text-[10px] uppercase tracking-widest text-on-surface-variant">{t('fineTuning.activeModel')}</span>
              <span className="text-[11px] font-mono text-primary">{activeModel}</span>
              {suggestedBase && (
                <span className="text-[10px] text-outline">— {t('fineTuning.prefilledHint', { base: suggestedBase })}</span>
              )}
            </div>
          )}

          {recipes.length > 0 && (
            <div className="mb-6 p-4 bg-surface-container-high/50 border border-outline-variant/20">
              <p className="font-label text-[10px] uppercase tracking-widest text-on-surface-variant mb-3">
                {t('fineTuning.recipes')} {loadingRecipe ? t('fineTuning.recipesLoading') : ''}
              </p>
              <div className="flex flex-wrap gap-2">
                {recipes.map(r => (
                  <button key={r.name} type="button" onClick={() => loadRecipe(r.name)}
                    title={r.description}
                    className="px-3 py-1.5 border border-outline-variant/40 font-label text-[11px] uppercase tracking-widest
                               hover:border-primary hover:text-primary transition-colors">
                    {r.displayName}
                  </button>
                ))}
              </div>
            </div>
          )}

          <form onSubmit={handleSubmit(onFormSubmit)} className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-6">

            <div className="space-y-2">
              <label className="font-label text-[11px] uppercase tracking-widest text-on-surface-variant">{t('fineTuning.modelName')}</label>
              <input
                type="text" {...register('modelName')}
                className={`w-full bg-surface-container-lowest border ${errors.modelName ? 'border-error' : 'border-outline-variant/30'} px-4 py-2.5 text-sm font-label focus:outline-none focus:border-primary transition-colors`}
                placeholder="spectra-domain"
              />
              {errors.modelName && <p className="text-[10px] text-error uppercase tracking-wider">{errors.modelName.message}</p>}
            </div>

            <div className="space-y-2">
              <label className="font-label text-[11px] uppercase tracking-widest text-on-surface-variant">{t('fineTuning.baseModel')}</label>
              {/* Datalist plutôt que <select> : les alias du catalogue (base_models.json)
                  sont proposés avec leur description, tout en gardant la saisie libre
                  d'un repo HuggingFace complet (« org/nom »), accepté par le backend. */}
              <input
                type="text" {...register('baseModel')} list="base-model-catalog"
                className={`w-full bg-surface-container-lowest border ${errors.baseModel ? 'border-error' : 'border-outline-variant/30'} px-4 py-2.5 text-sm font-label focus:outline-none focus:border-primary transition-colors`}
                placeholder="phi3"
              />
              <datalist id="base-model-catalog">
                {baseCatalog.map(c => (
                  <option key={c.alias} value={c.alias}>
                    {c.description ?? c.hfRepo ?? ''}
                  </option>
                ))}
              </datalist>
              {baseCatalog.length > 0 && (
                <p className="text-[10px] text-outline">{t('fineTuning.baseCatalogHint', { aliases: baseCatalog.map(c => c.alias).join(', ') })}</p>
              )}
              {errors.baseModel && <p className="text-[10px] text-error uppercase tracking-wider">{errors.baseModel.message}</p>}
            </div>

            <div className="space-y-2">
              <label className="font-label text-[11px] uppercase tracking-widest text-on-surface-variant">
                {t('fineTuning.epochs')} — <span className="text-primary font-bold">{formValues.epochs}</span>
              </label>
              <input
                type="range" min={1} max={10} {...register('epochs', { valueAsNumber: true })}
                className="w-full accent-primary mt-3"
              />
            </div>

            <div className="space-y-2">
              <label className="font-label text-[11px] uppercase tracking-widest text-on-surface-variant">
                {t('fineTuning.loraRank')} — <span className="text-primary font-bold">{formValues.loraRank}</span>
              </label>
              <input
                type="range" min={8} max={128} step={8} {...register('loraRank', { valueAsNumber: true })}
                className="w-full accent-primary mt-3"
              />
            </div>

            <div className="space-y-2">
              <label className="font-label text-[11px] uppercase tracking-widest text-on-surface-variant">
                {t('fineTuning.minConfidence')} — <span className="text-primary font-bold">{(formValues.minConfidence || 0).toFixed(1)}</span>
              </label>
              <input
                type="range" min={0.5} max={1.0} step={0.05} {...register('minConfidence', { valueAsNumber: true })}
                className="w-full accent-primary mt-3"
              />
            </div>

            <div className="space-y-2">
              <label className="font-label text-[11px] uppercase tracking-widest text-on-surface-variant">
                {t('fineTuning.valSplit')} — <span className="text-primary font-bold">{(formValues.valSplit ?? 0).toFixed(2)}</span>
              </label>
              <input
                type="range" min={0} max={0.5} step={0.05} {...register('valSplit', { valueAsNumber: true })}
                className="w-full accent-primary mt-3"
              />
              <p className="text-[10px] text-outline">{t('fineTuning.valSplitHint')}</p>
            </div>

            <div className="space-y-3">
              <label className="font-label text-[11px] uppercase tracking-widest text-on-surface-variant">{t('fineTuning.options')}</label>
              <label className="flex items-center gap-2 cursor-pointer select-none">
                <input type="checkbox" {...register('packingEnabled')} className="accent-primary" />
                <span className="font-label text-[11px] uppercase tracking-widest">{t('fineTuning.multipacking')}</span>
                <span className="text-[10px] text-on-surface-variant">{t('fineTuning.multipackingHint')}</span>
              </label>
              <label className="flex items-center gap-2 cursor-pointer select-none">
                <input
                  type="checkbox" {...register('dpoEnabled')} className="accent-secondary"
                  onChange={(e) => {
                    setValue('dpoEnabled', e.target.checked);
                    if (e.target.checked) setValue('orpoEnabled', false);
                  }}
                />
                <span className="font-label text-[11px] uppercase tracking-widest">{t('fineTuning.dpoAlignment')}</span>
                <span className="text-[10px] text-on-surface-variant">{t('fineTuning.dpoHint')}</span>
              </label>
              <label className="flex items-center gap-2 cursor-pointer select-none">
                {/* DPO et ORPO consomment le même dataset de préférence et s'excluent : cocher
                    l'un décoche l'autre, plutôt que de laisser le backend arbitrer en silence. */}
                <input
                  type="checkbox" {...register('orpoEnabled')} className="accent-secondary"
                  onChange={(e) => {
                    setValue('orpoEnabled', e.target.checked);
                    if (e.target.checked) setValue('dpoEnabled', false);
                  }}
                />
                <span className="font-label text-[11px] uppercase tracking-widest">{t('fineTuning.orpoAlignment')}</span>
                <span className="text-[10px] text-on-surface-variant">{t('fineTuning.orpoHint')}</span>
              </label>
              <label className="flex items-center gap-2 cursor-pointer select-none">
                <input
                  type="checkbox"
                  className="accent-primary"
                  checked={watch('exportGguf') ?? false}
                  onChange={e => {
                    setValue('exportGguf', e.target.checked);
                    // L'évaluation exige un modèle enregistré : décocher l'export la décoche
                    // aussi, plutôt que de laisser une case active que le serveur refusera.
                    if (!e.target.checked) setValue('autoEvaluate', false);
                  }}
                />
                <span className="font-label text-[11px] uppercase tracking-widest">{t('fineTuning.exportGguf')}</span>
                <span className="text-[10px] text-on-surface-variant">{t('fineTuning.exportGgufHint')}</span>
              </label>
              <label
                className={`flex items-center gap-2 select-none ${
                  watch('exportGguf') ? 'cursor-pointer' : 'cursor-not-allowed opacity-50'
                }`}
                title={watch('exportGguf') ? undefined : t('fineTuning.autoEvaluateRequiresExport')}
              >
                <input
                  type="checkbox"
                  {...register('autoEvaluate')}
                  className="accent-primary"
                  disabled={!watch('exportGguf')}
                />
                <span className="font-label text-[11px] uppercase tracking-widest">{t('fineTuning.autoEvaluate')}</span>
                <span className="text-[10px] text-on-surface-variant">{t('fineTuning.autoEvaluateHint')}</span>
              </label>
              {watch('exportGguf') && (
                <div className="pt-2 space-y-2 border-t border-outline-variant/20">
                  <div className="flex flex-wrap items-baseline justify-between gap-2">
                    <span className="font-label text-[11px] uppercase tracking-widest text-on-surface">
                      {t('fineTuning.quantizationLabel')}
                    </span>
                    <span className="text-[10px] text-on-surface-variant">
                      {t('fineTuning.quantizationHint')}
                    </span>
                  </div>
                  <div role="radiogroup" aria-label={t('fineTuning.quantizationLabel')} className="grid grid-cols-1 sm:grid-cols-3 gap-2">
                    {quantizations.map(opt => {
                      const selected = (watch('ggufQuantization') ?? 'Q8_0') === opt.id;
                      return (
                        <label
                          key={opt.id}
                          className={`p-2.5 border cursor-pointer text-xs space-y-1 transition-colors ${
                            selected
                              ? 'border-primary bg-primary/10 text-on-surface'
                              : 'border-outline-variant/30 bg-surface-container-lowest text-on-surface-variant hover:border-outline'
                          }`}
                        >
                          <div className="flex items-center justify-between gap-2">
                            <span className="flex items-center gap-1.5 font-mono font-bold text-on-surface">
                              <input
                                type="radio"
                                name="ggufQuantization"
                                value={opt.id}
                                checked={selected}
                                onChange={() => setValue('ggufQuantization', opt.id)}
                                className="accent-primary"
                              />
                              {opt.id}
                            </span>
                            {opt.defaultOption && (
                              <span className="text-[10px] uppercase tracking-widest text-primary font-bold">
                                {t('fineTuning.quantDefault')}
                              </span>
                            )}
                          </div>
                          <div className="flex justify-between text-[11px] tabular-nums">
                            <span>{t('fineTuning.quantSize7B')}: ~{opt.estimatedSizeGb7B.toFixed(1)} GB</span>
                            <span>{t('fineTuning.quantQuality')}: {opt.qualityRetentionPct.toFixed(1)}%</span>
                          </div>
                          <p className="text-[10px] text-on-surface-variant">
                            {t(`fineTuning.quantDesc${opt.id}`, { defaultValue: opt.recommendedUse })}
                          </p>
                        </label>
                      );
                    })}
                  </div>
                </div>
              )}
            </div>

            <div className="flex items-end">
              <Button type="submit" size="lg" disabled={submitting} className="w-full">
                <span aria-hidden="true" className={`material-symbols-outlined text-[16px] ${submitting ? 'animate-spin' : ''}`}>
                  {submitting ? 'sync' : 'rocket_launch'}
                </span>
                {submitting ? t('fineTuning.submitting') : t('fineTuning.launch')}
              </Button>
            </div>

          </form>
        </section>
      )}

      {/* ── Active Job Monitor ── */}
      <section className="bg-surface-container p-8 relative overflow-hidden">
        <div className="absolute top-0 right-0 p-4 flex items-center gap-4">
          <button
            onClick={() => setAutoScroll(v => !v)}
            className={`text-[10px] font-bold uppercase tracking-widest px-2 py-1 border transition-colors ${
              autoScroll ? 'bg-primary/10 border-primary text-primary' : 'border-outline text-outline'
            }`}
          >
            {t('fineTuning.autoScroll', { state: autoScroll ? t('fineTuning.on') : t('fineTuning.off') })}
          </button>
          {activeJob && !isTerminal(activeJob.status) && (
            <div className="flex items-center gap-3">
              <div className="flex items-center gap-2">
                <div className="w-2 h-2 bg-secondary animate-pulse"></div>
                <span className="text-[11px] font-bold text-secondary uppercase tracking-widest">{t('fineTuning.live')}</span>
              </div>
              <button
                type="button"
                onClick={() => setConfirmingCancel(true)}
                disabled={cancelling}
                title={t('fineTuning.cancelJob')}
                className="flex items-center gap-1 px-2 py-1 border border-outline text-outline
                           text-[10px] font-bold uppercase tracking-widest
                           hover:border-error hover:text-error transition-colors disabled:opacity-50"
              >
                <span aria-hidden="true" className="material-symbols-outlined text-[14px]">stop_circle</span>
                {t('fineTuning.cancelJob')}
              </button>
            </div>
          )}
        </div>

        {!activeJob ? (
          <div className="py-12 flex flex-col items-center justify-center gap-3">
            <span className="material-symbols-outlined text-4xl text-outline">model_training</span>
            <p className="text-[12px] text-on-surface-variant text-center leading-relaxed">
              {t('fineTuning.noActiveJob1')}<br />{t('fineTuning.noActiveJob2')}
            </p>
          </div>
        ) : (
          <div className="space-y-8">
            {/* Pipeline step bar */}
            <StepBar job={activeJob} />

            <div className="grid grid-cols-1 lg:grid-cols-4 gap-8">
              {/* Left: Job details */}
              <div className="lg:col-span-1 space-y-5">
                <div>
                  <p className="font-label text-[10px] uppercase tracking-widest text-on-surface-variant mb-1">{t('fineTuning.model')}</p>
                  <h3 className="font-headline text-lg font-bold uppercase">{activeJob.modelName}</h3>
                  <p className="text-[11px] text-on-surface-variant">{t('fineTuning.fromBase', { base: activeJob.baseModel })}</p>
                </div>

                <div>
                  <p className="font-label text-[10px] uppercase tracking-widest text-on-surface-variant mb-1">{t('fineTuning.status')}</p>
                  {/* Libellé traduit, et non l'énumération brute : on lisait « EXPORTING_DATASET »
                      à côté d'une étape traduite « Export », dans les deux langues. */}
                  <StatusBadge status={activeJob.status} />
                </div>

                <div>
                  <p className="font-label text-[10px] uppercase tracking-widest text-on-surface-variant mb-1">{t('fineTuning.currentStep')}</p>
                  {/* `currentStep` est produit en français par le backend : on affiche la forme
                      traduite dérivée du statut, et on garde le texte serveur en info-bulle. */}
                  <p className="text-xs font-label" title={activeJob.currentStep}>
                    {activeJob.status === 'TRAINING' && activeJob.currentEpoch != null
                      ? t('fineTuning.epochOf', {
                          current: epochInProgress(activeJob.currentEpoch, activeJob.totalEpochs),
                          total: activeJob.totalEpochs,
                        })
                      : t(`fineTuning.steps.${activeJob.status}`, { defaultValue: activeJob.currentStep })}
                  </p>
                </div>

                {activeJob.datasetSize > 0 && (
                  <div>
                    <p className="font-label text-[10px] uppercase tracking-widest text-on-surface-variant mb-1">{t('fineTuning.dataset')}</p>
                    <p className="font-headline font-bold text-xl"><CountUp to={activeJob.datasetSize} /> <span className="text-xs font-label text-on-surface-variant">{t('fineTuning.pairs')}</span></p>
                  </div>
                )}

                {epochProgress !== null && (
                  <div className="space-y-2">
                    <div className="flex justify-between items-end">
                      <span className="text-[10px] font-label uppercase text-on-surface-variant">{t('fineTuning.trainingProgress')}</span>
                      <span className="font-headline font-bold text-sm">{epochProgress.toFixed(0)}%</span>
                    </div>
                    {/* role/aria-* : sans eux, la progression n'existait tout simplement pas pour
                        un lecteur d'écran — la barre n'était qu'un div coloré. */}
                    <div
                      role="progressbar"
                      aria-valuenow={Math.round(epochProgress)}
                      aria-valuemin={0}
                      aria-valuemax={100}
                      aria-label={t('fineTuning.trainingProgress')}
                      className="w-full bg-outline-variant/20 h-1.5 relative"
                    >
                      <div className="absolute top-0 left-0 h-full bg-secondary transition-all" style={{ width: `${epochProgress}%` }} />
                    </div>
                    <div className="flex justify-between text-[10px] text-outline">
                      <span>{t('fineTuning.epochOf', {
                        current: epochInProgress(activeJob.currentEpoch ?? 0, activeJob.totalEpochs),
                        total: activeJob.totalEpochs,
                      })}</span>
                      {activeJob.loss !== null && <span>{t('fineTuning.loss', { value: activeJob.loss.toFixed(4) })}</span>}
                    </div>
                  </div>
                )}

                {/* Temps écoulé — et estimation du restant tant que le job tourne. L'ETA
                    s'extrapole depuis la création : elle inclut donc l'export du dataset et le
                    téléchargement du modèle de base, d'où le « ~ » et le mot « estimé ». */}
                {elapsedMs !== null && (
                  <div className="flex justify-between text-[10px]">
                    <span className="font-label uppercase tracking-widest text-on-surface-variant">
                      {t('fineTuning.elapsed')}
                    </span>
                    <span className="tabular-nums text-on-surface">
                      {formatEta(elapsedMs)}
                      {remainingMs !== null && (
                        <span className="text-outline"> · {t('fineTuning.eta', { time: formatEta(remainingMs) })}</span>
                      )}
                    </span>
                  </div>
                )}

                {activeJob.error && (
                  <div className="p-3 bg-error/10 border border-error/30">
                    <p className="text-[11px] text-error break-words">{activeJob.error}</p>
                  </div>
                )}

                {activeJob.status === 'COMPLETED' && activeJob.outputPath && (
                  <div className="p-3 bg-primary/5 border border-primary/20 space-y-2">
                    <p className="font-label text-[10px] uppercase tracking-widest text-on-surface-variant mb-1">{t('fineTuning.output')}</p>
                    <p className="text-[11px] text-primary break-all">{activeJob.outputPath}</p>
                    {/* Le parcours s'arrêtait juste avant la mise en service, qui en est pourtant
                        l'objet : le toast disait « exportez puis enregistrez » sans rien pour le
                        faire, et aucun lien vers l'écran qui le propose. */}
                    <Link
                      to="/model-hub"
                      className="inline-flex items-center gap-1 text-[10px] font-label uppercase tracking-widest
                                 text-primary hover:underline"
                    >
                      <span aria-hidden="true" className="material-symbols-outlined text-[14px]">rocket_launch</span>
                      {t('fineTuning.deploy')}
                    </Link>
                    {/* Un entraînement terminé ne disait rien de la QUALITÉ obtenue. Quand une
                        évaluation a été enchaînée, c'est ici qu'on va la lire. */}
                    {activeJob.evaluationId && (
                      <Link
                        to={`/comparison?eval=${encodeURIComponent(activeJob.evaluationId)}`}
                        state={{ origin: { path: `/fine-tuning?job=${encodeURIComponent(activeJob.jobId)}`, label: t('nav.fineTuning'), state: location.state } }}
                        className="flex items-center gap-1 text-[10px] font-label uppercase tracking-widest
                                   text-secondary hover:underline"
                      >
                        <span aria-hidden="true" className="material-symbols-outlined text-[14px]">grade</span>
                        {t('fineTuning.evaluationLaunched')}
                      </Link>
                    )}
                  </div>
                )}
              </div>

              {/* Right: Loss curve + telemetry */}
              <div className="lg:col-span-3 flex flex-col gap-4">

                {/* Loss chart */}
                {(lossHistory.length > 0 || activeJob.status === 'TRAINING') && (
                  <div className="bg-surface-container-lowest border border-outline-variant/10">
                    <div className="px-4 py-2.5 border-b border-outline-variant/10 flex justify-between items-center">
                      <span className="font-label text-[10px] uppercase tracking-widest text-on-surface-variant font-bold">{t('fineTuning.trainingLoss')}</span>
                      <span className="text-[10px] text-outline">{t('fineTuning.points', { count: lossHistory.length })}</span>
                    </div>
                    <div className="h-32">
                      <LossChart data={lossHistory} totalEpochs={activeJob.totalEpochs} />
                    </div>
                  </div>
                )}

              {/* Telemetry stream */}
              <div className="h-48 bg-surface-container-lowest font-mono text-[11px] flex flex-col">
                <div className="px-4 py-2.5 bg-surface-container-lowest/80 backdrop-blur-sm border-b border-outline-variant/10 flex justify-between items-center shrink-0">
                  <span className="uppercase tracking-widest text-on-surface-variant font-bold text-[10px]">{t('fineTuning.telemetry')}</span>
                  <div className="flex items-center gap-3">
                    {/* État de la connexion SSE (live / reconnexion / coupée) */}
                    <span
                      className={`flex items-center gap-1 text-[10px] uppercase tracking-widest font-bold ${
                        sseStatus === 'open' ? 'text-primary'
                          : sseStatus === 'connecting' ? 'text-secondary'
                          : 'text-error'
                      }`}
                      title={t('fineTuning.telemetryState', { state: sseStatus })}
                    >
                      <span className={`w-1.5 h-1.5 rounded-full ${
                        sseStatus === 'open' ? 'bg-primary animate-pulse'
                          : sseStatus === 'connecting' ? 'bg-secondary animate-pulse'
                          : 'bg-error'
                      }`} aria-hidden="true" />
                      {sseStatus === 'open' ? t('fineTuning.live') : sseStatus === 'connecting' ? t('fineTuning.connecting') : t('fineTuning.disconnected')}
                    </span>
                    <button
                      type="button"
                      onClick={copyLogs}
                      disabled={logs.length === 0}
                      title={t('fineTuning.copyLogs')}
                      aria-label={t('fineTuning.copyLogs')}
                      className="p-0.5 text-outline hover:text-primary transition-colors disabled:opacity-40"
                    >
                      <span aria-hidden="true" className="material-symbols-outlined text-[14px]">content_copy</span>
                    </button>
                    <span className="text-[10px] text-outline">
                      {t('fineTuning.events', { count: logs.length })}
                      {/* La trace relue n'est qu'une queue : le dire plutôt que de laisser croire
                          que le run a commencé là. */}
                      {telemetryTruncated && ` · ${t('fineTuning.telemetryTruncated')}`}
                    </span>
                  </div>
                </div>
                {logs.length === 0 ? (
                  <div className="flex-1 flex items-center justify-center">
                    <p className="text-outline italic text-[11px] px-4 text-center">
                      {/* Un job terminé dont la trace a été purgée (ou antérieur à sa mise en
                          place) n'a rien à montrer : le dire vaut mieux que « en attente
                          d'évènements… », qui laisse croire que quelque chose va arriver. */}
                      {loadingTelemetry
                        ? t('fineTuning.telemetryLoading')
                        : activeJob && isTerminal(activeJob.status)
                        ? t('fineTuning.streamNotRetained')
                        : sseStatus === 'closed'
                          ? t('fineTuning.streamInterrupted')
                          : sseStatus === 'connecting'
                            ? t('fineTuning.streamConnecting')
                            : t('fineTuning.streamWaiting')}
                    </p>
                  </div>
                ) : (
                  <div
                    ref={listRef}
                    role="log"
                    aria-live="polite"
                    aria-label={t('fineTuning.telemetry')}
                    className="custom-scrollbar py-2 overflow-y-auto flex-1"
                  >
                    {logs.map((log, index) => (
                      <div key={index} className="flex gap-4 group px-4 py-0.5 border-l border-transparent hover:border-primary/30 transition-colors leading-6">
                        <span className="text-on-surface-variant opacity-50 min-w-[80px] shrink-0">{log.timestamp}</span>
                        <span className={`font-bold min-w-[50px] shrink-0 ${
                          log.level === 'ERROR' ? 'text-error'
                            : log.level === 'WARN' ? 'text-secondary'
                            : 'text-primary'
                        }`}>[{log.level}]</span>
                        {/* Plus de `truncate` : une trace d'exception était coupée à droite, sans
                            repli ni info-bulle — le diagnostic exigeait de quitter l'application. */}
                        <span className="text-on-surface group-hover:text-primary transition-colors whitespace-pre-wrap break-words">
                          {log.message}
                        </span>
                      </div>
                    ))}
                  </div>
                )}
              </div>
              </div>{/* end flex-col right column */}
            </div>
          </div>
        )}
      </section>

      {/* ── Training History ── */}
      <section className="space-y-6">
        <div className="flex items-center justify-between">
          <h3 className="font-headline text-xl font-bold tracking-tight uppercase">{t('fineTuning.history')}</h3>
          <button
            onClick={loadJobs}
            className="text-[11px] font-label uppercase tracking-widest text-on-surface-variant hover:text-on-surface transition-colors flex items-center gap-1"
          >
            <span className="material-symbols-outlined text-sm">refresh</span>{t('fineTuning.refresh')}
          </button>
        </div>

        <ListTools resultCount={visibleJobs.length} search={historySearch} onSearch={setHistorySearch} status={historyStatus} onStatus={setHistoryStatus} statuses={['PENDING', 'RUNNING', 'EXPORTING_DATASET', 'TRAINING', 'IMPORTING_MODEL', 'COMPLETED', 'FAILED', 'CANCELLED']} phaseLabels={Object.fromEntries(['EXPORTING_DATASET', 'TRAINING', 'IMPORTING_MODEL'].map(phase => [phase, t(`fineTuning.steps.${phase}`)]))} sort={historySort} onSort={setHistorySort} onReset={() => { setHistorySearch(''); setHistoryStatus('all'); setHistorySort('recent'); }} />
        <ListFeedback loading={jobsLoading} error={jobsError} retry={() => { void loadJobs(); }} empty={!visibleJobs.length} action={<Button variant="outline" onClick={() => { setHistorySearch(''); setHistoryStatus('all'); setShowForm(true); }}>{t('workList.configure')}</Button>}>
          {!!visibleJobs.length && <WorkList viewKey="training" filters={JSON.stringify([historySearch, historyStatus, historySort])} label={t('fineTuning.history')}>{visibleJobs.map(job => <WorkListRow key={job.jobId} selected={activeJob?.jobId === job.jobId}
            identity={<><button className="font-medium text-left hover:text-primary" onClick={() => openJob(job)}>{job.modelName}</button><p className="text-xs font-mono break-all text-on-surface-variant">{job.jobId}</p></>}
            status={<><StatusBadge status={job.status} />{!isTerminal(job.status) && job.status !== 'PENDING' && <p className="text-xs">{t(`fineTuning.steps.${job.status}`, { defaultValue: job.status })}</p>}</>}
            context={<div className="text-xs space-y-1"><p>{job.baseModel} · {t('fineTuning.pairsCount', { count: job.datasetSize })} · {job.parameters?.epochs ?? '—'} {t('fineTuning.colEpochs')}</p><p>{t('fineTuning.colLoss')}: {job.loss != null ? job.loss.toFixed(4) : '—'} · {t('fineTuning.colDuration')}: {jobDurationMs(job, now) != null ? formatEta(jobDurationMs(job, now)!) : '—'}</p>{job.error && <p className="text-error break-all">{job.error}</p>}</div>}
            updated={<time dateTime={job.completedAt ?? job.createdAt}>{new Date(job.completedAt ?? job.createdAt).toLocaleString(i18n.language)}</time>}
            actions={<div className="flex flex-wrap gap-2"><Button size="sm" variant="outline" onClick={() => openJob(job)}>{t(!isTerminal(job.status) ? 'workList.follow' : job.status === 'COMPLETED' ? 'workList.result' : job.status === 'FAILED' ? 'workList.inspect' : 'workList.open')}</Button>{(job.status === 'FAILED' || job.status === 'CANCELLED') && <Button size="sm" variant="ghost" onClick={() => prepareRestart(job)}>{t('workList.restart')}</Button>}</div>}
          />)}</WorkList>}
        </ListFeedback>
      </section>

      {/* ── Model Lineage (versioned GGUF artifacts) ── */}
      {lineage.length > 0 && (
        <section className="bg-surface-container p-6 border border-outline-variant/20 space-y-4">
          <h3 className="font-headline text-lg font-bold tracking-tight uppercase">{t('fineTuning.lineageTitle')}</h3>
          <div className="divide-y divide-outline-variant/20">
            {lineage.map(entry => (
              <div key={entry.id} className="py-3 flex flex-wrap items-center justify-between gap-3 text-xs">
                <div className="space-y-0.5 min-w-0">
                  <div className="flex items-center gap-2 flex-wrap">
                    <span className="font-headline font-bold text-sm">{entry.modelName}</span>
                    <span className="px-1.5 py-0.5 bg-primary/10 border border-primary/30 font-mono text-[10px] font-bold text-primary">
                      v{entry.version}
                    </span>
                    {entry.quantization && (
                      <span className="px-1.5 py-0.5 bg-surface-container-lowest border border-outline-variant/30 font-mono text-[10px]">
                        {entry.quantization}
                      </span>
                    )}
                  </div>
                  <p className="text-[11px] text-on-surface-variant">
                    {entry.baseModel ?? '—'} · {t('fineTuning.lineageCorpusDocs', { count: entry.corpusDocumentCount })} · {t('fineTuning.pairsCount', { count: entry.datasetSize })}
                    {entry.ggufSizeBytes != null && ` · ${(entry.ggufSizeBytes / (1024 * 1024 * 1024)).toFixed(2)} GB`}
                  </p>
                </div>
                <div className="flex items-center gap-3 shrink-0">
                  <span className="font-mono text-[11px] text-on-surface-variant">
                    {entry.evaluationScore != null
                      ? t('fineTuning.lineageEvalScore', { score: entry.evaluationScore.toFixed(2) })
                      : t('fineTuning.lineageNoEval')}
                  </span>
                  <time className="text-[11px] text-on-surface-variant" dateTime={entry.createdAt}>
                    {new Date(entry.createdAt).toLocaleString(i18n.language)}
                  </time>
                </div>
              </div>
            ))}
          </div>
        </section>
      )}

      {/* Confirmation : un entraînement interrompu est perdu (aucune reprise d'adaptateur). */}
      <ConfirmDialog
        open={confirmingCancel}
        busy={cancelling}
        title={t('fineTuning.cancelJobTitle')}
        message={t('fineTuning.cancelJobMessage', { name: activeJob?.modelName ?? '' })}
        confirmLabel={t('fineTuning.cancelJobConfirm')}
        onCancel={() => setConfirmingCancel(false)}
        onConfirm={cancelActiveJob}
      />
    </div>
  );
};

export default FineTuning;

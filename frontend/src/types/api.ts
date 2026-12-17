export interface ServiceStatus {
  name: string;
  url: string;
  available: boolean;
  version: string | null;
}

export interface ArchivedDuplicate {
  fileName: string;
  sha256: string;
}

export interface IngestionTask {
  taskId: string;
  status: 'PENDING' | 'PROCESSING' | 'COMPLETED' | 'FAILED';
  chunksCreated: number;
  /** Total de chunks découvert au fil du chunking (0 = encore inconnu). */
  chunksExpected: number;
  error?: string;
  /** Échecs par fichier ("nom: cause") — une tâche COMPLETED peut être un succès partiel. */
  fileErrors?: string[];
  /** L1-5 — fichiers déjà présents (actifs) ignorés lors de l'import. */
  skippedAlreadyPresent?: string[];
  /** L1-5 — fichiers déjà présents mais ARCHIVED, réactivables sans réingestion. */
  skippedArchived?: ArchivedDuplicate[];
}

export interface DatasetStats {
  totalPairs: number;
  chunksInStore: number;
  byCategory: Record<string, number>;
  /** R8 — répartition des paires par catégorie du document source ; révèle un thème
   *  sur- ou sous-représenté dans le corpus d'entraînement. */
  byDocumentCategory?: Record<string, number>;
  avgConfidence: number;
}

export type DocumentLifecycle = 'INGESTED' | 'QUALIFIED' | 'TRAINED' | 'ARCHIVED';
export type ApprovalStatus = 'DRAFT' | 'APPROVED';

export interface RankingSignals {
  currentVersion: boolean | null;
  effectiveDate: string | null;
  approvalStatus: ApprovalStatus | null;
}

export interface IngestedFile {
  sha256: string;
  fileName: string;
  format: string;
  ingestedAt: string;
  chunksCreated: number;
  lifecycle: DocumentLifecycle;
  version: number;
  tags: string[];
  qualityScore: number | null;
  collectionName: string | null;
  /** Date du dernier passage en ARCHIVED (base de la purge de rétention). */
  archivedAt?: string | null;
  /** R8 — catégories attribuées par le classifieur, triées par confiance décroissante. */
  categories?: string[];
  /** Confiance par catégorie ({@code {"procedures": 0.87}}). */
  categoryScores?: Record<string, number>;
  /** Résumé d'une phrase produit par le classifieur. */
  classificationSummary?: string | null;
  /** Modèle ayant produit la classification. */
  classifierModel?: string | null;
  /** Classement : version en vigueur (null = non renseigné). */
  currentVersion?: boolean | null;
  /** Origine du signal de version : « manual » ou « cleaning:<scan>:<famille> ». */
  versionFamily?: string | null;
  /** Date d'effet (AAAA-MM-JJ) : base du bonus de fraîcheur. */
  effectiveDate?: string | null;
  approvalStatus?: ApprovalStatus | null;
  /** Date de la dernière classification ; absente tant que le document n'est pas classifié. */
  classifiedAt?: string | null;
}

/** Configuration du classifieur exposée par GET /api/ged/classification. */
export interface ClassificationConfig {
  enabled: boolean;
  autoClassify: boolean;
  openTaxonomy: boolean;
  taxonomy: string[];
  maxCategories: number;
  minConfidence: number;
  model: string;
}

/** Progression d'une classification par lot. */
export interface ClassificationTask {
  taskId: string;
  status: 'PENDING' | 'PROCESSING' | 'COMPLETED' | 'FAILED' | 'CANCELLED';
  processed: number;
  total: number;
  succeeded: number;
  failed: number;
  errors: string[];
  createdAt: string;
}

export interface AuditEntry {
  action: string;
  actor: string;
  timestamp: string;
  details: string;
}

export interface DeletionAuditEntry {
  id: number;
  sha256: string;
  fileName: string | null;
  actor: string;
  collection: string | null;
  timestamp: string;
  details: string;
}

export interface DeletionAuditPage {
  content: DeletionAuditEntry[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
}

export interface DocumentModelLink {
  model: string;
  type: 'TRAINED_ON' | 'EVALUATED_ON';
  linkedAt: string;
}

export interface IngestedFileSheet extends IngestedFile {
  modelLinks: DocumentModelLink[];
  auditTrail: AuditEntry[];
}

export interface FineTuningJob {
  jobId: string;
  modelName: string;
  baseModel: string;
  status: 'PENDING' | 'TRAINING' | 'COMPLETED' | 'FAILED';
  currentEpoch: number;
  totalEpochs: number;
  loss: number;
  accuracy: number;
  startTime: string;
}

export interface CitationProvenance {
  revision?: string | null;
  chunkIndex?: string | null;
  zipEntry?: string | null;
  section?: string | null;
  sourceUrl?: string | null;
  passage: string;
}

export interface QuerySource {
  text: string;
  sourceFile: string;
  distance: number;
  rerankScore: number | null;
  bm25Score: number | null;
  provenance?: CitationProvenance | null;
}

export interface TrainingLog {
  message: string;
  level: 'INFO' | 'WARN' | 'ERROR';
  timestamp: string;
  /**
   * Job dont provient la ligne. Le flux `/api/sse/training-logs` est unique et global : sans cet
   * identifiant, une page affichant un job donné montrait la sortie de n'importe quel autre.
   * `null` = message global, à afficher quel que soit le job consulté.
   */
  jobId?: string | null;
  /**
   * Valeurs de progression **données** par le trainer (cf. `scripts/spectra_events.py`), au lieu
   * d'être relues dans le message par expression régulière. Absent pour les lignes ordinaires,
   * et pour un trainer antérieur à ce format — le repli textuel reste alors en place.
   */
  progress?: {
    epoch: number;
    loss?: number | null;
    evalLoss?: number | null;
  } | null;
}

export interface EvaluationScore {
  question: string;
  referenceAnswer: string;
  modelAnswer: string;
  score: number;
  justification: string;
  category: string;
  /** R8 — catégorie du document dont la paire est issue (null si non classifié). */
  documentCategory?: string | null;
  source: string;
}

export interface EvaluationReport {
  evalId: string;
  status: 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED';
  modelName: string;
  jobId: string | null;
  testSetSize: number;
  processed: number;
  averageScore: number;
  scoresByCategory: Record<string, number>;
  /** R8 — score moyen par catégorie de document : le diagnostic thématique. Absent des
   *  rapports antérieurs à la classification. */
  scoresByDocumentCategory?: Record<string, number>;
  scores: EvaluationScore[];
  avgLatencyMs: number;
  avgTokensPerSec: number;
  error: string | null;
  startedAt: string;
  completedAt: string | null;
  judgeModel: string | null;
}

// ── Comparaison multi-modèles ────────────────────────────────────────────────

export interface ModelComparisonEntry {
  evalId: string;
  modelName: string;
  status: string;
  processed: number;
  averageScore: number;
  scoresByCategory: Record<string, number>;
  scoresByDocumentCategory?: Record<string, number>;
  completedAt: string | null;
  avgLatencyMs: number;
  avgTokensPerSec: number;
  stdDev: number;
  ci95: number;
  trainedOnDocs: number;
  evaluatedOnDocs: number;
  baseline: boolean;
  deltaVsBaseline: number;
  significantVsBaseline: boolean;
  deltaByCategory: Record<string, number>;
  /** R8 — écart par thème vs la baseline : dit si le ré-entraînement a progressé là où
   *  on l'attendait. */
  deltaByDocumentCategory?: Record<string, number>;
}

export interface ModelComparisonReport {
  baselineModel: string;
  categories: string[];
  /** R8 — union des catégories de documents rencontrées (vide sans classification). */
  documentCategories?: string[];
  models: ModelComparisonEntry[];
}

// ── Comparaison directe A/B (head-to-head) ───────────────────────────────────

export interface AbItem {
  question: string;
  reference: string;
  answerA: string;
  answerB: string;
  winner: 'A' | 'B' | 'TIE';
  justification: string | null;
  category: string;
  source: string;
}

export interface AbComparisonReport {
  abId: string;
  status: 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED';
  modelA: string;
  modelB: string;
  judgeModel: string;
  testSetSize: number;
  processed: number;
  aWins: number;
  bWins: number;
  ties: number;
  winRateA: number;
  winRateB: number;
  tieRate: number;
  items: AbItem[];
  error: string | null;
  startedAt: string;
  completedAt: string | null;
}

// ── Ablation / optimisation des réponses ──────────────────────────────────────

/** Surcharges tri-état des modules d'optimisation RAG (null = défaut de déploiement). */
export interface RagOverrides {
  adaptive?: boolean | null;
  conversational?: boolean | null;
  multiQuery?: boolean | null;
  hybrid?: boolean | null;
  rerank?: boolean | null;
  corrective?: boolean | null;
  compression?: boolean | null;
  selfRag?: boolean | null;
  /** Seuil du reranker ; absent = configuration de déploiement. */
  rerankMinScore?: number | null;
  /** Fenêtre d'expansion aux chunks voisins ; absente = configuration. */
  neighborWindow?: number | null;
  /** Déduplication : `none`, `jaccard` ou `mmr` ; absente = configuration. */
  dedupStrategy?: string | null;
}

export interface AblationArmConfig {
  label: string;
  model?: string | null;
  useRag?: boolean;
  overrides?: RagOverrides | null;
}

export interface AblationRequestBody {
  arms: AblationArmConfig[];
  maxContextChunks?: number;
  runs?: number;
}

export interface RetrievalMetrics {
  evaluatedQuestions: number;
  k: number;
  hitRate: number;
  mrr: number;
  recallAtK: number;
}

export interface AblationQualityReport {
  model: string;
  total: number;
  answerableCount: number;
  unanswerableCount: number;
  avgScore: number;
  hallucinationRate: number;
  refusalAccuracy: number;
  scoresByCategory: Record<string, number>;
  startedAt: string;
  completedAt: string;
}

export interface AblationArmReport {
  label: string;
  model: string;
  useRag: boolean;
  overrides: RagOverrides | null;
  quality: AblationQualityReport;
  retrieval: RetrievalMetrics;
  avgLatencyMs: number;
  p50LatencyMs: number;
  avgContextTokens: number | null;
  runs: number;
  stdDev: Record<string, number>;
  appliedCounts: Record<string, number>;
  /** Part moyenne des phrases citées étayées par leur passage (0–1) ; absente sans citation vérifiée. */
  faithfulness?: number | null;
  /** Réponses dont les citations ont été vérifiées. */
  verifiedAnswers?: number;
}

export interface AblationReport {
  arms: AblationArmReport[];
  benchmarkSize: number;
  startedAt: string;
  completedAt: string;
  /** Libellé du bras qui maximise l'objectif ; absent si aucun bras n'utilise le RAG. */
  recommendedArm?: string | null;
  /** Formule de l'objectif, pour que le choix soit lisible. */
  objective?: string | null;
}

/** Corps de `POST /ablation/calibrate` : une liste vide laisse le réglage à sa configuration. */
export interface CalibrationRequestBody {
  rerankMinScores?: number[];
  neighborWindows?: number[];
  dedupStrategies?: string[];
  maxContextChunks?: number;
  runs?: number;
}

/** Entrée d'un benchmark relu (`answerable: false` = question hors corpus). */
export interface BenchmarkEntry {
  question: string;
  reference: string | null;
  category: string;
  answerable: boolean;
  expectedSources: string[];
}

/** Benchmark en vigueur : d'où il vient et ce qu'il contient. */
export interface BenchmarkInfo {
  /** `BUNDLED` = benchmark embarqué, étranger à votre corpus. */
  source: 'CONFIGURED' | 'CURATED' | 'BUNDLED';
  path: string | null;
  total: number;
  answerable: number;
  unanswerable: number;
  /** Questions avec réponse qui annotent `expectedSources` (nécessaire aux métriques de retrieval). */
  withExpectedSources: number;
}

/** Brouillon de benchmark tiré du corpus, en tâche de fond. */
export interface BenchmarkDraftJob {
  jobId: string;
  status: 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED';
  total: number;
  processed: number;
  scannedChunks: number;
  file: string | null;
  items: Array<{
    question: string;
    reference: string;
    category: string;
    answerable: boolean;
    expectedSources: string[];
    draft: boolean;
  }>;
  error: string | null;
  createdAt: string;
  completedAt: string | null;
}

/** Job d'ablation asynchrone (progression réelle + rapport persisté côté serveur). */
export interface AblationJobDto {
  jobId: string;
  status: 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED';
  label: string;
  totalUnits: number;
  processedUnits: number;
  currentStep: string | null;
  report: AblationReport | null;
  error: string | null;
  createdAt: string;
  completedAt: string | null;
}

export type CommentType = 'HUMAN' | 'AI_GENERATED';
export type CommentRating = 'NONE' | 'APPROVED' | 'REJECTED';

export interface ArticleComment {
  id: number;
  sha256: string;
  content: string;
  author: string;
  type: CommentType;
  rating: CommentRating;
  focus: string;
  createdAt: string;
  updatedAt: string;
}

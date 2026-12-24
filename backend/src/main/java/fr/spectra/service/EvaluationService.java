package fr.spectra.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import fr.spectra.util.LlmJson;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import fr.spectra.dto.AbComparisonReport;
import fr.spectra.dto.AbComparisonReport.AbItem;
import fr.spectra.dto.EvaluationReport;
import fr.spectra.dto.EvaluationRequest;
import fr.spectra.dto.EvaluationScore;
import fr.spectra.dto.ModelComparisonReport;
import fr.spectra.dto.ModelComparisonReport.ModelComparisonEntry;
import fr.spectra.model.TrainingPair;
import fr.spectra.persistence.DocumentModelLinkEntity;
import fr.spectra.persistence.DocumentModelLinkRepository;
import fr.spectra.service.dataset.DatasetGeneratorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * Évaluation automatique LLM-as-a-judge.
 *
 * <p>Algorithme :
 * <ol>
 *   <li>Échantillonne 5 % du dataset (min 5, max 50 paires) comme jeu de test.</li>
 *   <li>Pour chaque paire, interroge le modèle actif et compare à la réponse de référence.</li>
 *   <li>Le même LLM sert de juge : il note la réponse de 1 à 10.</li>
 *   <li>Les scores sont agrégés par catégorie (qa, summary, classification, negative).</li>
 * </ol>
 */
@Service
public class EvaluationService {

    private static final Logger log = LoggerFactory.getLogger(EvaluationService.class);
    private static final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private static final String AB_JUDGE_SYSTEM_PROMPT = """
            Tu es un évaluateur expert. On te donne une question, une réponse de référence,
            puis deux réponses candidates (Réponse 1 et Réponse 2). Détermine laquelle est
            la meilleure par rapport à la référence (exactitude, complétude, clarté).
            Ne te laisse pas influencer par l'ordre ni la longueur des réponses.

            Réponds UNIQUEMENT avec ce JSON (rien d'autre) :
            {"winner": <1 si Réponse 1, 2 si Réponse 2, 0 si égalité>, "justification": "<une phrase courte en français>"}
            """;

    private final DatasetGeneratorService datasetGenerator;
    private final LlmChatClient chatClient;
    private final LlmJudge judge;
    private final ModelSwitchCoordinator modelSwitch;
    private final DocumentModelLinkRepository linkRepository;
    private final Path workDir;
    /** Nombre maximal de rapports COMPLETED conservés (les plus anciens sont évincés). */
    private final int maxCompletedReports;
    /** Modèle-juge neutre (vide = le modèle évalué se juge lui-même, comportement par défaut). */
    private final String judgeModel;
    private final Map<String, EvaluationReport> reports = new ConcurrentHashMap<>();
    private final Map<String, AbComparisonReport> abReports = new ConcurrentHashMap<>();
    private final Set<String> cancelledEvals = ConcurrentHashMap.newKeySet();
    /** Sérialise les écritures des fichiers JSON de rapports (sinon écritures concurrentes = fichier corrompu). */
    private final Object persistLock = new Object();
    private Path reportsFile;
    private ModelLineageService modelLineageService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setModelLineageService(ModelLineageService modelLineageService) {
        this.modelLineageService = modelLineageService;
    }
    private Path abReportsFile;

    /**
     * Persistance THROTTLÉE : chaque paire jugée publiait un instantané qui réécrivait
     * l'intégralité des rapports (pretty-printed, scores inclus) sur disque — un coût I/O
     * quadratique au fil des évaluations. On marque désormais l'état « sale » et on écrit
     * au plus toutes les {@link #PERSIST_INTERVAL_MS} ms (+ flush planifié et à l'arrêt).
     * La fenêtre de perte de 5 s est couverte par la réconciliation au démarrage, qui marque
     * FAILED tout rapport resté non-terminal.
     */
    private static final long PERSIST_INTERVAL_MS = 5_000;
    private final java.util.concurrent.atomic.AtomicBoolean reportsDirty =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean abReportsDirty =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile long lastReportsWrite;
    private volatile long lastAbReportsWrite;

    @Autowired @Lazy
    private EvaluationService self;

    public EvaluationService(DatasetGeneratorService datasetGenerator,
                              LlmChatClient chatClient,
                              LlmJudge judge,
                              ModelSwitchCoordinator modelSwitch,
                              DocumentModelLinkRepository linkRepository,
                              @Value("${spectra.fine-tuning.work-dir:./data/fine-tuning}") String workDir,
                              @Value("${spectra.evaluation.max-completed-reports:200}") int maxCompletedReports,
                              @Value("${spectra.evaluation.judge-model:}") String judgeModel) {
        this.datasetGenerator = datasetGenerator;
        this.chatClient = chatClient;
        this.judge = judge;
        this.modelSwitch = modelSwitch;
        this.linkRepository = linkRepository;
        this.workDir = Path.of(workDir);
        this.maxCompletedReports = maxCompletedReports > 0 ? maxCompletedReports : 200;
        this.judgeModel = judgeModel != null ? judgeModel.trim() : "";
    }

    @PostConstruct
    void init() {
        reportsFile = workDir.resolve("evaluations.json");
        if (Files.exists(reportsFile)) {
            try {
                var type = mapper.getTypeFactory()
                        .constructMapType(Map.class, String.class, EvaluationReport.class);
                Map<String, EvaluationReport> loaded = mapper.readValue(reportsFile.toFile(), type);
                reports.putAll(loaded);
                log.info("Évaluations restaurées: {} rapports", loaded.size());
            } catch (Exception e) {
                log.warn("Impossible de charger les évaluations persistées: {}", e.getMessage());
            }
        }

        abReportsFile = workDir.resolve("ab-comparisons.json");
        if (Files.exists(abReportsFile)) {
            try {
                var type = mapper.getTypeFactory()
                        .constructMapType(Map.class, String.class, AbComparisonReport.class);
                Map<String, AbComparisonReport> loaded = mapper.readValue(abReportsFile.toFile(), type);
                abReports.putAll(loaded);
                log.info("Comparaisons A/B restaurées: {} rapports", loaded.size());
            } catch (Exception e) {
                log.warn("Impossible de charger les comparaisons A/B persistées: {}", e.getMessage());
            }
        }

        reconcileInterruptedReports();
    }

    /**
     * Tout rapport restauré dans un état non-terminal est orphelin : son thread d'évaluation
     * a disparu avec l'ancienne JVM. On le marque FAILED pour que l'UI ne le suive pas
     * indéfiniment (même politique que FineTuningService.reconcileInterruptedJobs).
     */
    private void reconcileInterruptedReports() {
        boolean changed = false;
        for (Map.Entry<String, EvaluationReport> e : reports.entrySet()) {
            EvaluationReport r = e.getValue();
            if (!TERMINAL_STATUSES.contains(r.status())) {
                e.setValue(new EvaluationReport(
                        r.evalId(), "FAILED", r.modelName(), r.jobId(),
                        r.testSetSize(), r.processed(), r.averageScore(),
                        r.scoresByCategory(), r.scoresByDocumentCategory(), r.scores(),
                        r.avgLatencyMs(), r.avgTokensPerSec(),
                        "Interrompu par un redémarrage du serveur", r.startedAt(), Instant.now(), r.judgeModel()));
                changed = true;
            }
        }
        boolean abChanged = false;
        for (Map.Entry<String, AbComparisonReport> e : abReports.entrySet()) {
            AbComparisonReport r = e.getValue();
            if (!TERMINAL_STATUSES.contains(r.status())) {
                e.setValue(withStatus(r, "FAILED", "Interrompu par un redémarrage du serveur"));
                abChanged = true;
            }
        }
        if (changed) {
            log.warn("Évaluations non terminées marquées FAILED après redémarrage");
            reportsDirty.set(true);
            flushReports();
        }
        if (abChanged) {
            log.warn("Comparaisons A/B non terminées marquées FAILED après redémarrage");
            abReportsDirty.set(true);
            flushAbReports();
        }
    }

    private void persistReports() {
        reportsDirty.set(true);
        if (System.currentTimeMillis() - lastReportsWrite >= PERSIST_INTERVAL_MS) {
            flushReports();
        }
    }

    private void persistAbReports() {
        abReportsDirty.set(true);
        if (System.currentTimeMillis() - lastAbReportsWrite >= PERSIST_INTERVAL_MS) {
            flushAbReports();
        }
    }

    /** Écrit les rapports d'évaluation sur disque s'ils ont changé depuis la dernière écriture. */
    private void flushReports() {
        if (reportsFile == null || !reportsDirty.compareAndSet(true, false)) return;
        synchronized (persistLock) {
            try {
                Files.createDirectories(workDir);
                writeJsonAtomically(reportsFile, reports);
                lastReportsWrite = System.currentTimeMillis();
            } catch (Exception e) {
                reportsDirty.set(true); // retentera au prochain flush planifié
                log.warn("Échec persistance évaluations: {}", e.getMessage());
            }
        }
    }

    /** Écrit les comparaisons A/B sur disque si elles ont changé depuis la dernière écriture. */
    private void flushAbReports() {
        if (abReportsFile == null || !abReportsDirty.compareAndSet(true, false)) return;
        synchronized (persistLock) {
            try {
                Files.createDirectories(workDir);
                writeJsonAtomically(abReportsFile, abReports);
                lastAbReportsWrite = System.currentTimeMillis();
            } catch (Exception e) {
                abReportsDirty.set(true);
                log.warn("Échec persistance comparaisons A/B: {}", e.getMessage());
            }
        }
    }

    /** Flush périodique des états marqués sales (borne la fenêtre de perte à ~5 s). */
    @Scheduled(fixedDelay = 5_000)
    public void flushPendingReports() {
        flushReports();
        flushAbReports();
    }

    @jakarta.annotation.PreDestroy
    void flushOnShutdown() {
        flushReports();
        flushAbReports();
    }

    /** Écrit le JSON dans un fichier temporaire puis le renomme, pour ne jamais laisser un fichier tronqué. */
    private void writeJsonAtomically(Path target, Object value) throws Exception {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), value);
        try {
            Files.move(tmp, target,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public String submit(EvaluationRequest request) {
        // A linked evaluation must never fall back to the mutable training corpus.
        if (request.jobId() != null && !request.jobId().isBlank()) loadHeldOutPairs(request.jobId());
        else log.warn("Évaluation manuelle sur le corpus courant : score diagnostique, sans garantie de généralisation.");
        String evalId = UUID.randomUUID().toString();
        String modelName = (request.modelName() != null && !request.modelName().isBlank())
                ? request.modelName()
                : chatClient.getActiveModel();
        reports.put(evalId, EvaluationReport.pending(evalId, modelName, request.jobId(), resolveJudge(modelName)));
        persistReports();
        (self != null ? self : this).runAsync(evalId, request, modelName);
        return evalId;
    }

    /** Modèle qui jugera un modèle donné : juge neutre si configuré et distinct, sinon auto-jugement. */
    private String resolveJudge(String evaluatedModel) {
        return (!judgeModel.isEmpty() && !judgeModel.equals(evaluatedModel)) ? judgeModel : evaluatedModel;
    }

    /**
     * Lance l'évaluation d'une liste de modèles sur un <strong>même jeu de test</strong>,
     * de façon séquentielle, pour permettre une comparaison équitable de leurs gains.
     *
     * <p>Chaque modèle est chargé tour à tour (bascule du modèle actif <b>avec attente que
     * le serveur le serve réellement</b>, cf. {@link ModelSwitchCoordinator}), évalué, puis
     * le modèle initialement actif est restauré à la fin.
     *
     * @param modelNames modèles à évaluer (les doublons sont ignorés, l'ordre est conservé)
     * @param testSetSize taille du jeu de test commun (défaut : 5 % du dataset)
     * @return identifiants des évaluations créées, dans l'ordre des modèles
     * @throws IllegalArgumentException si {@code modelNames} est vide
     */
    public List<String> submitBatch(List<String> modelNames, Integer testSetSize) {
        if (modelNames == null || modelNames.isEmpty()) {
            throw new IllegalArgumentException("Au moins un modèle est requis pour une évaluation par lot.");
        }
        LinkedHashMap<String, String> evalIdByModel = new LinkedHashMap<>();
        List<String> evalIds = new ArrayList<>();
        for (String model : new LinkedHashSet<>(modelNames)) {
            if (model == null || model.isBlank()) continue;
            String evalId = UUID.randomUUID().toString();
            reports.put(evalId, EvaluationReport.pending(evalId, model, null, resolveJudge(model)));
            evalIds.add(evalId);
            evalIdByModel.put(evalId, model);
        }
        if (evalIds.isEmpty()) {
            throw new IllegalArgumentException("Aucun nom de modèle valide fourni.");
        }
        persistReports();
        (self != null ? self : this).runBatchAsync(evalIdByModel, testSetSize);
        return evalIds;
    }

    public EvaluationReport getReport(String evalId) {
        return reports.get(evalId);
    }

    public List<EvaluationReport> getAllReports() {
        return new ArrayList<>(reports.values());
    }

    /**
     * Compare plusieurs rapports d'évaluation pour mesurer les gains et différences
     * de performance entre modèles personnalisés.
     *
     * <p>Calcule, pour chaque modèle, le delta de score (global et par catégorie) par
     * rapport à un modèle de référence, et y rattache le nombre de documents qui ont
     * nourri le modèle (liens GED {@code TRAINED_ON} / {@code EVALUATED_ON}).
     *
     * @param evalIds    identifiants des évaluations à comparer (≥ 1)
     * @param baselineId évaluation de référence pour les deltas ; si absente de la
     *                   sélection, le modèle ayant le meilleur score global est retenu
     * @return rapport de comparaison, entrées triées par score global décroissant
     * @throws IllegalArgumentException si {@code evalIds} est vide
     * @throws NoSuchElementException   si un identifiant est inconnu
     */
    public ModelComparisonReport compareReports(List<String> evalIds, String baselineId) {
        if (evalIds == null || evalIds.isEmpty()) {
            throw new IllegalArgumentException("Au moins un evalId est requis pour comparer.");
        }

        List<EvaluationReport> selected = new ArrayList<>();
        for (String id : evalIds) {
            EvaluationReport report = reports.get(id);
            if (report == null) {
                throw new NoSuchElementException("Évaluation inconnue : " + id);
            }
            selected.add(report);
        }

        EvaluationReport baseline = selected.stream()
                .filter(r -> r.evalId().equals(baselineId))
                .findFirst()
                .orElseGet(() -> selected.stream()
                        .max(Comparator.comparingDouble(EvaluationReport::averageScore))
                        .orElse(selected.get(0)));

        // Union ordonnée des catégories rencontrées (préserve l'ordre d'apparition).
        Set<String> categories = new LinkedHashSet<>();
        selected.forEach(r -> categories.addAll(r.scoresByCategory().keySet()));
        Set<String> documentCategories = new LinkedHashSet<>();
        selected.forEach(r -> documentCategories.addAll(r.scoresByDocumentCategory().keySet()));

        ScoreStats baselineStats = computeStats(baseline);

        List<ModelComparisonEntry> entries = new ArrayList<>();
        for (EvaluationReport report : selected) {
            Map<String, Double> deltaByCategory =
                    deltas(categories, report.scoresByCategory(), baseline.scoresByCategory());
            Map<String, Double> deltaByDocumentCategory = deltas(documentCategories,
                    report.scoresByDocumentCategory(), baseline.scoresByDocumentCategory());

            ScoreStats stats = computeStats(report);
            boolean isBaseline = report.evalId().equals(baseline.evalId());
            double delta = report.averageScore() - baseline.averageScore();
            entries.add(new ModelComparisonEntry(
                    report.evalId(),
                    report.modelName(),
                    report.status(),
                    report.processed(),
                    round(report.averageScore()),
                    report.scoresByCategory(),
                    report.scoresByDocumentCategory(),
                    report.completedAt(),
                    round(report.avgLatencyMs()),
                    round(report.avgTokensPerSec()),
                    round(stats.stdDev()),
                    round(1.96 * stats.sem()),
                    countLinks(report.modelName(), DocumentModelLinkEntity.LinkType.TRAINED_ON),
                    countLinks(report.modelName(), DocumentModelLinkEntity.LinkType.EVALUATED_ON),
                    isBaseline,
                    round(delta),
                    isSignificant(delta, stats, baselineStats, isBaseline),
                    deltaByCategory,
                    deltaByDocumentCategory
            ));
        }

        entries.sort(Comparator.comparingDouble(ModelComparisonEntry::averageScore).reversed());
        return new ModelComparisonReport(baseline.modelName(), new ArrayList<>(categories),
                new ArrayList<>(documentCategories), entries);
    }

    /**
     * Écarts de score par clé vs la baseline, restreints aux clés que <b>les deux</b> rapports
     * possèdent : comparer un thème présent d'un seul côté produirait un faux gain (ou une
     * fausse régression) qui n'est qu'une différence de jeu de test.
     */
    private Map<String, Double> deltas(Set<String> keys,
                                       Map<String, Double> mine, Map<String, Double> baseline) {
        Map<String, Double> out = new LinkedHashMap<>();
        for (String key : keys) {
            Double a = mine.get(key);
            Double b = baseline.get(key);
            if (a != null && b != null) {
                out.put(key, round(a - b));
            }
        }
        return out;
    }

    /** Statistiques de dispersion des scores par paire d'un rapport. */
    private record ScoreStats(double mean, double stdDev, double sem, int n) {}

    private ScoreStats computeStats(EvaluationReport report) {
        List<EvaluationScore> s = report.scores();
        int n = s != null ? s.size() : 0;
        if (n == 0) {
            return new ScoreStats(report.averageScore(), 0.0, 0.0, 0);
        }
        double mean = s.stream().mapToDouble(EvaluationScore::score).average().orElse(report.averageScore());
        if (n < 2) {
            return new ScoreStats(mean, 0.0, 0.0, n);
        }
        double variance = s.stream()
                .mapToDouble(x -> { double d = x.score() - mean; return d * d; })
                .sum() / (n - 1);
        double stdDev = Math.sqrt(variance);
        return new ScoreStats(mean, stdDev, stdDev / Math.sqrt(n), n);
    }

    /**
     * Significativité approximative (≈ 95 %) de l'écart vs la baseline : test non
     * apparié à deux échantillons, |Δ| &gt; 1,96 × √(SEM² + SEM_baseline²).
     * Requiert au moins 2 paires notées de chaque côté.
     */
    private boolean isSignificant(double delta, ScoreStats stats, ScoreStats baselineStats, boolean isBaseline) {
        if (isBaseline || stats.n() < 2 || baselineStats.n() < 2) {
            return false;
        }
        double combinedSem = Math.sqrt(stats.sem() * stats.sem() + baselineStats.sem() * baselineStats.sem());
        // Variance nulle des deux côtés : tout écart non nul est certain (pas de chevauchement).
        if (combinedSem == 0.0) {
            return Math.abs(delta) > 1e-9;
        }
        return Math.abs(delta) > 1.96 * combinedSem;
    }

    /** Compte les documents liés à un modèle pour un type de lien GED donné. */
    private long countLinks(String modelName, DocumentModelLinkEntity.LinkType type) {
        if (linkRepository == null || modelName == null) {
            return 0L;
        }
        return linkRepository.findByModelName(modelName).stream()
                .filter(link -> link.getLinkType() == type)
                .count();
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    // ── Comparaison directe A/B (head-to-head) ───────────────────────────────────

    public AbComparisonReport getAbReport(String abId) {
        return abReports.get(abId);
    }

    public List<AbComparisonReport> getAllAbReports() {
        return new ArrayList<>(abReports.values());
    }

    /**
     * Lance une comparaison directe A/B entre deux modèles sur un même jeu de test.
     * Le juge utilisé est le modèle-juge neutre s'il est configuré, sinon {@code modelA}.
     *
     * @throws IllegalArgumentException si un modèle manque ou si les deux sont identiques
     */
    public String submitAb(String modelA, String modelB, Integer testSetSize) {
        if (modelA == null || modelA.isBlank() || modelB == null || modelB.isBlank()) {
            throw new IllegalArgumentException("modelA et modelB sont requis.");
        }
        if (modelA.equals(modelB)) {
            throw new IllegalArgumentException("modelA et modelB doivent être différents.");
        }
        String judge = !judgeModel.isEmpty() ? judgeModel : modelA;
        String abId = UUID.randomUUID().toString();
        abReports.put(abId, AbComparisonReport.pending(abId, modelA, modelB, judge));
        persistAbReports();
        (self != null ? self : this).runAbAsync(abId, testSetSize);
        return abId;
    }

    public boolean cancelAb(String abId) {
        AbComparisonReport report = abReports.get(abId);
        if (report == null) return false;
        if ("COMPLETED".equals(report.status()) || "FAILED".equals(report.status())
                || "CANCELLED".equals(report.status())) return false;
        cancelledEvals.add(abId);
        updateAb(abId, r -> withStatus(r, "CANCELLED", "Annulé par l'utilisateur"));
        persistAbReports();
        return true;
    }

    @Async
    protected void runAbAsync(String abId, Integer testSetSize) {
        try (var ignored = fr.spectra.util.TaskMdc.bind("evaluation-ab", abId)) {
            runAbComparison(abId, testSetSize);
        } catch (Exception e) {
            log.error("Comparaison A/B {} échouée: {}", abId, e.getMessage(), e);
            updateAb(abId, r -> withStatus(r, "FAILED", e.getMessage()));
        }
    }

    private void runAbComparison(String abId, Integer testSetSize) {
        AbComparisonReport report = abReports.get(abId);
        if (report == null) return;
        String modelA = report.modelA();
        String modelB = report.modelB();
        String judge = report.judgeModel();

        List<TrainingPair> testPairs = sampleTestSet(testSetSize);
        if (testPairs.isEmpty()) {
            updateAb(abId, r -> withStatus(r, "FAILED",
                    "Dataset vide — générez d'abord des paires via POST /api/dataset/generate."));
            return;
        }

        updateAb(abId, r -> new AbComparisonReport(
                r.abId(), "RUNNING", r.modelA(), r.modelB(), r.judgeModel(),
                testPairs.size(), 0, 0, 0, 0, 0.0, 0.0, 0.0,
                List.of(), null, r.startedAt(), null));

        // Verrou GLOBAL de bascule (partagé avec QualityBenchmarkService et RagAblationService).
        modelSwitch.lock();
        try {
        String original = chatClient.getActiveModel();
        try {
            // Phase A — réponses du modèle A.
            if (!activateAbModel(abId, modelA, chatClient.getActiveModel())) return;
            String[] answersA = generateAllAnswers(abId, testPairs);
            if (answersA == null) return; // annulée

            // Phase B — réponses du modèle B.
            if (!activateAbModel(abId, modelB, chatClient.getActiveModel())) return;
            String[] answersB = generateAllAnswers(abId, testPairs);
            if (answersB == null) return;

            // Phase juge — comparaison directe (ordre tiré au hasard par paire).
            if (!activateAbModel(abId, judge, chatClient.getActiveModel())) return;
            Random orderRng = new Random(42);
            List<AbItem> items = new ArrayList<>();
            int aWins = 0, bWins = 0, ties = 0;
            for (int i = 0; i < testPairs.size(); i++) {
                if (cancelledEvals.contains(abId)) {
                    log.info("Comparaison A/B {} annulée à l'itération {}", abId, i);
                    return;
                }
                String qa = answersA[i];
                String qb = answersB[i];
                if (qa == null || qb == null) continue;

                String[] qr = extractQuestionReference(testPairs.get(i));
                if (qr == null) continue;

                boolean aFirst = orderRng.nextBoolean();
                String winner = judgeAb(qr[0], qr[1], aFirst ? qa : qb, aFirst ? qb : qa, aFirst);
                if (winner == null) continue;

                switch (winner) {
                    case "A" -> aWins++;
                    case "B" -> bWins++;
                    default  -> ties++;
                }
                items.add(new AbItem(qr[0], qr[1], qa, qb, winner, null,
                        testPairs.get(i).metadata().category(), testPairs.get(i).metadata().source()));

                int processed = aWins + bWins + ties;
                int fa = aWins, fb = bWins, ft = ties;
                List<AbItem> snapshot = List.copyOf(items);
                updateAb(abId, r -> new AbComparisonReport(
                        r.abId(), "RUNNING", r.modelA(), r.modelB(), r.judgeModel(),
                        r.testSetSize(), processed, fa, fb, ft,
                        rate(fa, processed), rate(fb, processed), rate(ft, processed),
                        snapshot, null, r.startedAt(), null));
            }

            int processed = aWins + bWins + ties;
            int fa = aWins, fb = bWins, ft = ties;
            List<AbItem> finalItems = List.copyOf(items);
            log.info("Comparaison A/B {} terminée — {} vs {} : {}-{}-{} (A-B-égalités) sur {} paires",
                    abId, modelA, modelB, fa, fb, ft, processed);
            updateAb(abId, r -> new AbComparisonReport(
                    r.abId(), "COMPLETED", r.modelA(), r.modelB(), r.judgeModel(),
                    r.testSetSize(), processed, fa, fb, ft,
                    rate(fa, processed), rate(fb, processed), rate(ft, processed),
                    finalItems, null, r.startedAt(), Instant.now()));
        } finally {
            restoreModel(original);
        }
        } finally {
            modelSwitch.unlock();
        }
    }

    /**
     * Active un modèle pour la comparaison A/B — bascule <b>et</b> attente que le serveur le
     * serve réellement (cf. {@link ModelSwitchCoordinator#activate}) ; FAILED en cas d'échec.
     */
    private boolean activateAbModel(String abId, String modelName, String current) {
        if (modelName == null || modelName.equals(current)) return true;
        try {
            modelSwitch.activate(modelName);
            return true;
        } catch (Exception e) {
            log.warn("Comparaison A/B {} : impossible d'activer '{}' : {}", abId, modelName, e.getMessage());
            updateAb(abId, r -> withStatus(r, "FAILED",
                    "Impossible de charger le modèle '" + modelName + "' : " + e.getMessage()));
            return false;
        }
    }

    /** Génère les réponses du modèle actif pour toutes les paires (null si annulée). */
    private String[] generateAllAnswers(String abId, List<TrainingPair> testPairs) {
        String[] answers = new String[testPairs.size()];
        for (int i = 0; i < testPairs.size(); i++) {
            if (cancelledEvals.contains(abId)) {
                log.info("Comparaison A/B {} annulée (génération) à l'itération {}", abId, i);
                return null;
            }
            Generated g = generateAnswer(testPairs.get(i));
            answers[i] = g != null ? g.modelAnswer() : null;
        }
        return answers;
    }

    /**
     * Demande au juge laquelle de deux réponses est la meilleure.
     * @param first  réponse présentée en premier (Réponse 1)
     * @param second réponse présentée en second (Réponse 2)
     * @param aFirst vrai si A est présenté en premier (pour re-mapper le verdict)
     * @return "A", "B", "TIE", ou {@code null} si le juge est illisible
     */
    private String judgeAb(String question, String reference, String first, String second, boolean aFirst) {
        try {
            String prompt = "Question : " + question
                    + "\n\nRéponse de référence : " + reference
                    + "\n\nRéponse 1 : " + first
                    + "\n\nRéponse 2 : " + second;
            String response;
            try {
                response = chatClient.decideJson(AB_JUDGE_SYSTEM_PROMPT, prompt);
            } catch (Exception e) {
                log.warn("Échec appel juge A/B: {}", e.getMessage());
                return null;
            }
            String json = LlmJson.extract(response);
            if (json == null) return null;
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = mapper.readValue(json, Map.class);
            Object w = parsed.get("winner");
            int winner = w instanceof Number n ? n.intValue() : 0;
            if (winner == 1) return aFirst ? "A" : "B";
            if (winner == 2) return aFirst ? "B" : "A";
            return "TIE";
        } catch (Exception e) {
            log.warn("Erreur inattendue jugement A/B: {}", e.getMessage());
            return null;
        }
    }

    private String[] extractQuestionReference(TrainingPair pair) {
        String question = extractRole(pair, "user");
        String reference = extractRole(pair, "assistant");
        if (question == null || reference == null) return null;
        return new String[]{question, reference};
    }

    private static double rate(int count, int total) {
        return total <= 0 ? 0.0 : round((double) count / total);
    }

    private AbComparisonReport withStatus(AbComparisonReport r, String status, String error) {
        return new AbComparisonReport(
                r.abId(), status, r.modelA(), r.modelB(), r.judgeModel(),
                r.testSetSize(), r.processed(), r.aWins(), r.bWins(), r.ties(),
                r.winRateA(), r.winRateB(), r.tieRate(), r.items(), error,
                r.startedAt(), Instant.now());
    }

    /** Statuts terminaux : un rapport dans l'un de ces états ne doit plus jamais être réécrit. */
    private static final Set<String> TERMINAL_STATUSES = Set.of("COMPLETED", "FAILED", "CANCELLED");

    private void updateAb(String abId, UnaryOperator<AbComparisonReport> updater) {
        // Ne pas ressusciter un rapport terminal : un instantané RUNNING publié par le thread
        // d'évaluation juste après un cancelAb() écrasait le statut CANCELLED — le rapport
        // restait alors « RUNNING » pour toujours (le thread sort de la boucle sans le reposer).
        abReports.computeIfPresent(abId, (k, v) ->
                TERMINAL_STATUSES.contains(v.status()) ? v : updater.apply(v));
        persistAbReports();
    }

    public boolean cancelEvaluation(String evalId) {
        EvaluationReport report = reports.get(evalId);
        if (report == null) return false;
        if ("COMPLETED".equals(report.status()) || "FAILED".equals(report.status())
                || "CANCELLED".equals(report.status())) return false;
        cancelledEvals.add(evalId);
        updateReport(evalId, r -> new EvaluationReport(
                r.evalId(), "CANCELLED", r.modelName(), r.jobId(),
                r.testSetSize(), r.processed(), r.averageScore(),
                r.scoresByCategory(), r.scoresByDocumentCategory(), r.scores(),
                r.avgLatencyMs(), r.avgTokensPerSec(),
                "Annulé par l'utilisateur", r.startedAt(), Instant.now(), r.judgeModel()
        ));
        persistReports();
        return true;
    }

    @Scheduled(fixedDelay = 3_600_000)
    public void cleanupOldReports() {
        Instant cutoff = Instant.now().minusSeconds(3600);
        // Les rapports COMPLETED sont conservés (nécessaires aux comparaisons) ; on ne
        // purge que les échecs/annulations anciens, puis on borne le nombre de COMPLETED.
        boolean removed = reports.entrySet().removeIf(e -> {
            EvaluationReport r = e.getValue();
            return ("FAILED".equals(r.status()) || "CANCELLED".equals(r.status()))
                    && r.completedAt() != null && r.completedAt().isBefore(cutoff);
        });
        removed |= evictExcessCompleted();
        if (removed) persistReports();

        // Même politique de rétention pour les comparaisons A/B.
        boolean abRemoved = abReports.entrySet().removeIf(e -> {
            AbComparisonReport r = e.getValue();
            return ("FAILED".equals(r.status()) || "CANCELLED".equals(r.status()))
                    && r.completedAt() != null && r.completedAt().isBefore(cutoff);
        });
        abRemoved |= evictExcessCompletedAb();
        if (abRemoved) persistAbReports();

        cancelledEvals.removeIf(id -> !reports.containsKey(id) && !abReports.containsKey(id));
    }

    /**
     * Évince les rapports COMPLETED les plus anciens au-delà de {@link #maxCompletedReports}.
     * @return vrai si au moins un rapport a été supprimé
     */
    private boolean evictExcessCompleted() {
        List<EvaluationReport> completed = reports.values().stream()
                .filter(r -> "COMPLETED".equals(r.status()))
                .sorted(Comparator.comparing(r -> r.completedAt() != null ? r.completedAt() : Instant.EPOCH))
                .toList();
        int excess = completed.size() - maxCompletedReports;
        if (excess <= 0) return false;
        for (int i = 0; i < excess; i++) {
            reports.remove(completed.get(i).evalId());
        }
        return true;
    }

    private boolean evictExcessCompletedAb() {
        List<AbComparisonReport> completed = abReports.values().stream()
                .filter(r -> "COMPLETED".equals(r.status()))
                .sorted(Comparator.comparing(r -> r.completedAt() != null ? r.completedAt() : Instant.EPOCH))
                .toList();
        int excess = completed.size() - maxCompletedReports;
        if (excess <= 0) return false;
        for (int i = 0; i < excess; i++) {
            abReports.remove(completed.get(i).abId());
        }
        return true;
    }

    @Async
    protected void runAsync(String evalId, EvaluationRequest request, String modelName) {
        try (var ignored = fr.spectra.util.TaskMdc.bind("evaluation", evalId)) {
            runEvaluation(evalId, request);
        } catch (Exception e) {
            log.error("Évaluation {} échouée: {}", evalId, e.getMessage(), e);
            failReport(evalId, e.getMessage());
        }
    }

    @Async
    protected void runBatchAsync(LinkedHashMap<String, String> evalIdByModel, Integer testSetSize) {
        List<TrainingPair> testPairs = sampleTestSet(testSetSize);
        if (testPairs.isEmpty()) {
            evalIdByModel.keySet().forEach(id -> failReport(id,
                    "Dataset vide — générez d'abord des paires via POST /api/dataset/generate."));
            return;
        }

        log.info("Évaluation par lot : {} modèles sur {} paires de test partagées",
                evalIdByModel.size(), testPairs.size());
        // Verrou GLOBAL de bascule (partagé avec QualityBenchmarkService et RagAblationService).
        modelSwitch.lock();
        try {
            String original = chatClient.getActiveModel();
            try {
                for (Map.Entry<String, String> entry : evalIdByModel.entrySet()) {
                    String evalId = entry.getKey();
                    String model = entry.getValue();
                    if (cancelledEvals.contains(evalId)) {
                        continue;
                    }
                    if (!activateTargetModel(evalId, model, chatClient.getActiveModel())) {
                        continue;
                    }
                    try {
                        runEvaluationOnPairs(evalId, testPairs);
                    } catch (Exception e) {
                        log.error("Évaluation batch {} échouée: {}", evalId, e.getMessage(), e);
                        failReport(evalId, e.getMessage());
                    }
                }
            } finally {
                restoreModel(original);
            }
        } finally {
            modelSwitch.unlock();
        }
    }

    private void runEvaluation(String evalId, EvaluationRequest request) {
        List<TrainingPair> testPairs = request.jobId() != null && !request.jobId().isBlank()
                ? samplePairs(loadHeldOutPairs(request.jobId()), request.testSetSize())
                : sampleTestSet(request.testSetSize());
        if (testPairs.isEmpty()) {
            failReport(evalId, "Dataset vide — générez d'abord des paires via POST /api/dataset/generate.");
            return;
        }

        String modelName = reportModelName(evalId);
        // Verrou GLOBAL de bascule (partagé avec QualityBenchmarkService et RagAblationService).
        modelSwitch.lock();
        try {
            String original = chatClient.getActiveModel();
            if (!activateTargetModel(evalId, modelName, original)) {
                return;
            }
            try {
                runEvaluationOnPairs(evalId, testPairs);
            } finally {
                restoreModel(original);
            }
        } finally {
            modelSwitch.unlock();
        }
    }

    /**
     * Échantillonne un jeu de test reproductible (seed fixe) sur le dataset courant.
     * @return liste indépendante (réutilisable), vide si le dataset est vide
     */
    private List<TrainingPair> sampleTestSet(Integer requestedSize) {
        return samplePairs(datasetGenerator.getAllPairs(), requestedSize);
    }

    List<TrainingPair> loadHeldOutPairs(String jobId) {
        if (!jobId.matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException("Invalid job identifier");
        Path file = workDir.resolve(jobId).resolve("evaluation.jsonl");
        try (var lines = Files.lines(file)) {
            List<TrainingPair> pairs = new ArrayList<>();
            for (String line : lines.toList()) pairs.add(mapper.readValue(line, TrainingPair.class));
            if (pairs.isEmpty()) throw new IllegalArgumentException("Jeu de test réservé vide pour " + jobId);
            return List.copyOf(pairs);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("Jeu de test réservé indisponible pour " + jobId
                    + " ; relancez un entraînement avec autoEvaluate.", e);
        }
    }

    private List<TrainingPair> samplePairs(List<TrainingPair> allPairs, Integer requestedSize) {
        if (allPairs.isEmpty()) {
            return List.of();
        }
        int testSize = requestedSize != null
                ? Math.max(1, requestedSize)
                : Math.min(50, Math.max(5, allPairs.size() / 20));
        List<TrainingPair> shuffled = new ArrayList<>(allPairs);
        Collections.shuffle(shuffled, new Random(42));
        return new ArrayList<>(shuffled.subList(0, Math.min(testSize, shuffled.size())));
    }

    /** Exécute la boucle d'évaluation sur un jeu de test, avec le modèle actuellement actif. */
    private void runEvaluationOnPairs(String evalId, List<TrainingPair> testPairs) {
        log.info("Évaluation {}: {} paires de test", evalId, testPairs.size());

        updateReport(evalId, r -> new EvaluationReport(
                r.evalId(), "RUNNING", r.modelName(), r.jobId(),
                testPairs.size(), 0, 0.0, Map.of(), Map.of(), List.of(), 0.0, 0.0, null, r.startedAt(), null, r.judgeModel()
        ));

        String evaluatedModel = chatClient.getActiveModel();
        boolean useNeutralJudge = !judgeModel.isEmpty() && !judgeModel.equals(evaluatedModel);

        RunResult result = useNeutralJudge
                ? scoreWithNeutralJudge(evalId, testPairs, evaluatedModel)
                : scoreSelfJudge(evalId, testPairs);
        if (result == null) {
            return; // annulée ou échec — rapport déjà mis à jour
        }

        List<EvaluationScore> finalScores = List.copyOf(result.scores());
        double finalAvg = averageScore(finalScores);
        Map<String, Double> finalByCat = scoresByCategory(finalScores);
        Map<String, Double> finalByDocCat = scoresByDocumentCategory(finalScores);
        double latency = round(result.perf().avgLatencyMs());
        double tps = round(result.perf().avgTokensPerSec());
        log.info("Évaluation {} terminée — score {}/10, latence {} ms, ~{} tok/s ({} paires)",
                evalId, String.format("%.2f", finalAvg), String.format("%.0f", latency),
                String.format("%.1f", tps), finalScores.size());

        updateReport(evalId, r -> new EvaluationReport(
                r.evalId(), "COMPLETED", r.modelName(), r.jobId(),
                r.testSetSize(), finalScores.size(), finalAvg,
                finalByCat, finalByDocCat, finalScores, latency, tps, null, r.startedAt(), Instant.now(), r.judgeModel()
        ));
        if (modelLineageService != null) {
            EvaluationReport finished = reports.get(evalId);
            if (finished != null) {
                modelLineageService.attachEvaluationResult(
                        finished.jobId(), finished.modelName(), evalId, finalAvg, finalByCat);
            }
        }
    }

    /**
     * Notation où le modèle évalué se juge lui-même (comportement par défaut) :
     * génération + jugement avec le modèle actif, paire par paire.
     * @return scores + métriques de perf, ou {@code null} si l'évaluation a été annulée
     */
    private RunResult scoreSelfJudge(String evalId, List<TrainingPair> testPairs) {
        List<EvaluationScore> scores = new ArrayList<>();
        PerfAccumulator perf = new PerfAccumulator();
        for (int i = 0; i < testPairs.size(); i++) {
            if (cancelledEvals.contains(evalId)) {
                log.info("Évaluation {} annulée à l'itération {}", evalId, i);
                return null;
            }
            Generated generated = generateAnswer(testPairs.get(i));
            if (generated != null) {
                perf.add(generated.latencyMs(), generated.approxTokens(), generated.serverTps());
            }
            EvaluationScore score = generated != null ? judge(generated) : null;
            if (score != null) scores.add(score);
            publishRunning(evalId, i + 1, scores, perf);
        }
        return new RunResult(scores, perf);
    }

    /**
     * Notation par un modèle-juge neutre, en deux phases pour éviter de recharger le
     * serveur à chaque paire :
     * <ol>
     *   <li>génère toutes les réponses avec le modèle évalué (actif) ;</li>
     *   <li>bascule une seule fois vers le modèle-juge et note chaque réponse.</li>
     * </ol>
     * Les métriques de perf reflètent la phase de génération (modèle évalué).
     * @return scores + métriques de perf, ou {@code null} si annulée / échec d'activation du juge
     */
    private RunResult scoreWithNeutralJudge(String evalId, List<TrainingPair> testPairs,
                                            String evaluatedModel) {
        log.info("Évaluation {} : juge neutre '{}' (modèle évalué '{}')",
                evalId, judgeModel, evaluatedModel);

        // Phase 1 — génération des réponses avec le modèle évalué (mesure de perf).
        List<Generated> generated = new ArrayList<>();
        PerfAccumulator perf = new PerfAccumulator();
        for (int i = 0; i < testPairs.size(); i++) {
            if (cancelledEvals.contains(evalId)) {
                log.info("Évaluation {} annulée (génération) à l'itération {}", evalId, i);
                return null;
            }
            Generated g = generateAnswer(testPairs.get(i));
            if (g != null) {
                generated.add(g);
                perf.add(g.latencyMs(), g.approxTokens(), g.serverTps());
            }
        }

        // Phase 2 — bascule vers le juge neutre puis notation.
        if (!activateTargetModel(evalId, judgeModel, evaluatedModel)) {
            return null; // rapport déjà marqué FAILED
        }
        List<EvaluationScore> scores = new ArrayList<>();
        for (int i = 0; i < generated.size(); i++) {
            if (cancelledEvals.contains(evalId)) {
                log.info("Évaluation {} annulée (notation) à l'itération {}", evalId, i);
                return null;
            }
            EvaluationScore score = judge(generated.get(i));
            if (score != null) scores.add(score);
            publishRunning(evalId, i + 1, scores, perf);
        }
        // Le modèle évalué/initial est restauré par l'appelant (runEvaluation / runBatchAsync).
        return new RunResult(scores, perf);
    }

    /** Publie un instantané RUNNING (progression + moyenne courante + perf). */
    private void publishRunning(String evalId, int done, List<EvaluationScore> scores, PerfAccumulator perf) {
        List<EvaluationScore> snapshot = List.copyOf(scores);
        double avg = averageScore(snapshot);
        Map<String, Double> byCat = scoresByCategory(snapshot);
        Map<String, Double> byDocCat = scoresByDocumentCategory(snapshot);
        double latency = round(perf.avgLatencyMs());
        double tps = round(perf.avgTokensPerSec());
        updateReport(evalId, r -> new EvaluationReport(
                r.evalId(), "RUNNING", r.modelName(), r.jobId(),
                r.testSetSize(), done, avg, byCat, byDocCat, snapshot, latency, tps, null, r.startedAt(), null, r.judgeModel()
        ));
    }

    /** Résultat d'une passe d'évaluation : scores + métriques de performance. */
    private record RunResult(List<EvaluationScore> scores, PerfAccumulator perf) {}

    /** Accumulateur de latence/débit de génération. */
    private static final class PerfAccumulator {
        private long latencySumMs;
        private long tokenSum;
        private int count;
        // Débit serveur pondéré par tokens (quand llama.cpp le fournit) — plus précis
        // que tokens/temps-mur (qui inclut la latence réseau).
        private double serverTpsWeighted;
        private long serverTpsTokenBase;

        void add(long latencyMs, int tokens, double serverTps) {
            latencySumMs += Math.max(0, latencyMs);
            tokenSum += Math.max(0, tokens);
            count++;
            if (serverTps > 0 && tokens > 0) {
                serverTpsWeighted += serverTps * tokens;
                serverTpsTokenBase += tokens;
            }
        }

        double avgLatencyMs() {
            return count == 0 ? 0.0 : (double) latencySumMs / count;
        }

        double avgTokensPerSec() {
            // Priorité au débit mesuré par le serveur ; sinon repli sur tokens/temps-mur.
            if (serverTpsTokenBase > 0) {
                return serverTpsWeighted / serverTpsTokenBase;
            }
            return latencySumMs <= 0 ? 0.0 : tokenSum * 1000.0 / latencySumMs;
        }
    }

    /** Nom du modèle ciblé par un rapport (sinon modèle actif). */
    private String reportModelName(String evalId) {
        EvaluationReport r = reports.get(evalId);
        return r != null ? r.modelName() : chatClient.getActiveModel();
    }

    /**
     * Bascule le modèle servi vers {@code modelName} s'il diffère du modèle courant, et
     * attend que le serveur le serve réellement avant de mesurer (sans cette attente, en
     * mode conteneurs séparés, les premières réponses seraient produites par l'ancien
     * modèle encore chargé — cf. {@link ModelSwitchCoordinator#activate}).
     * @return vrai si le modèle est prêt à être évalué ; faux en cas d'échec (rapport marqué FAILED)
     */
    private boolean activateTargetModel(String evalId, String modelName, String current) {
        if (modelName == null || modelName.equals(current)) {
            return true;
        }
        try {
            modelSwitch.activate(modelName);
            return true;
        } catch (Exception e) {
            log.warn("Évaluation {} : impossible d'activer le modèle '{}' : {}", evalId, modelName, e.getMessage());
            failReport(evalId, "Impossible de charger le modèle '" + modelName + "' : " + e.getMessage());
            return false;
        }
    }

    /** Restaure le modèle initialement actif (best-effort). */
    private void restoreModel(String original) {
        modelSwitch.restore(original);
    }

    /** Marque un rapport comme FAILED avec un message d'erreur. */
    private void failReport(String evalId, String message) {
        updateReport(evalId, r -> new EvaluationReport(
                r.evalId(), "FAILED", r.modelName(), r.jobId(),
                r.testSetSize(), r.processed(), r.averageScore(),
                r.scoresByCategory(), r.scoresByDocumentCategory(), r.scores(),
                r.avgLatencyMs(), r.avgTokensPerSec(),
                message, r.startedAt(), Instant.now(), r.judgeModel()
        ));
    }

    /** Réponse générée par le modèle évalué pour une paire, avant notation (avec mesure de perf). */
    private record Generated(String question, String reference, String modelAnswer,
                             String category, String documentCategory, String source,
                             long latencyMs, int approxTokens, double serverTps) {}

    /** Interroge le modèle actif (évalué) pour produire une réponse à la question de la paire. */
    private Generated generateAnswer(TrainingPair pair) {
        try {
            String system    = extractRole(pair, "system");
            String question  = extractRole(pair, "user");
            String reference = extractRole(pair, "assistant");
            if (question == null || reference == null) return null;

            String sysPrompt = system != null ? system : fr.spectra.model.AssistantPersona.SYSTEM_PROMPT;

            LlmChatClient.ChatResult result;
            long startNanos = System.nanoTime();
            try {
                result = chatClient.chatWithStats(sysPrompt, question);
            } catch (Exception e) {
                log.warn("Échec appel modèle évalué: {}", e.getMessage());
                return null;
            }
            long latencyMs = (System.nanoTime() - startNanos) / 1_000_000;
            // Tokens réels si le serveur les fournit, sinon estimation (~ longueur/4).
            int tokens = result.completionTokens() > 0
                    ? result.completionTokens()
                    : estimateTokens(result.content());
            return new Generated(question, reference, result.content(),
                    pair.metadata().category(), pair.metadata().documentCategory(),
                    pair.metadata().source(),
                    latencyMs, tokens, result.tokensPerSecond());
        } catch (Exception e) {
            log.warn("Erreur inattendue génération réponse: {}", e.getMessage());
            return null;
        }
    }

    /** Estimation du nombre de tokens — voir {@link TokenEstimator} pour le taux retenu. */
    private static int estimateTokens(String text) {
        return TokenEstimator.estimateTokens(text);
    }

    /** Note une réponse générée via le modèle-juge actif (LLM-as-a-judge). */
    private EvaluationScore judge(Generated g) {
        // null = paire non notée, donc exclue du rapport. Même sémantique que le benchmark
        // qualité depuis l'unification : un jugement qui n'aboutit pas n'est pas une note.
        return judge.score(g.question(), g.reference(), g.modelAnswer())
                .map(v -> new EvaluationScore(
                        g.question(), g.reference(), g.modelAnswer(),
                        v.score(), v.justification(), g.category(), g.documentCategory(), g.source()))
                .orElse(null);
    }

    private String extractRole(TrainingPair pair, String role) {
        return pair.conversations().stream()
                .filter(m -> role.equals(m.role()))
                .map(TrainingPair.Message::content)
                .findFirst().orElse(null);
    }


    private double averageScore(List<EvaluationScore> scores) {
        return scores.isEmpty() ? 0.0
                : scores.stream().mapToDouble(EvaluationScore::score).average().orElse(0.0);
    }

    private Map<String, Double> scoresByCategory(List<EvaluationScore> scores) {
        return scores.stream().collect(Collectors.groupingBy(
                EvaluationScore::category,
                TreeMap::new,
                Collectors.averagingDouble(EvaluationScore::score)
        ));
    }

    /**
     * Score moyen par catégorie de document (R8).
     *
     * <p>Les paires sans catégorie documentaire sont <b>écartées</b> plutôt que regroupées
     * sous une clé « non classé » : cette ventilation sert à comparer des thèmes entre eux,
     * et un agrégat fourre-tout n'a pas de sens comme point de comparaison. Le résultat est
     * vide tant qu'aucune paire évaluée ne vient d'un document classifié.</p>
     */
    private Map<String, Double> scoresByDocumentCategory(List<EvaluationScore> scores) {
        return scores.stream()
                .filter(s -> s.documentCategory() != null && !s.documentCategory().isBlank())
                .collect(Collectors.groupingBy(
                        EvaluationScore::documentCategory,
                        TreeMap::new,
                        Collectors.averagingDouble(EvaluationScore::score)
                ));
    }

    private void updateReport(String evalId, UnaryOperator<EvaluationReport> updater) {
        // Même protection que updateAb : un publishRunning tardif ne doit pas écraser
        // le CANCELLED posé par cancelEvaluation (rapport sinon figé en RUNNING).
        reports.computeIfPresent(evalId, (k, v) ->
                TERMINAL_STATUSES.contains(v.status()) ? v : updater.apply(v));
        persistReports();
    }
}

package fr.spectra.service.dataset;

import com.fasterxml.jackson.databind.ObjectMapper;
import fr.spectra.util.TextSimilarity;
import fr.spectra.model.DpoPair;
import fr.spectra.model.TrainingPair;
import fr.spectra.service.LlmChatClient;
import fr.spectra.persistence.DpoTaskEntity;
import fr.spectra.persistence.DpoTaskRepository;
import fr.spectra.persistence.PersistentTaskMap;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * Génère des paires DPO (chosen / rejected) à partir du dataset SFT existant.
 *
 * <p>Pour chaque paire SFT filtrée, le LLM est invité à produire une réponse
 * plausible mais factuellement incorrecte. Ces triplets (prompt, chosen, rejected)
 * sont ensuite utilisés par {@code trl.DPOTrainer} pour apprendre à rejeter les
 * erreurs courantes du domaine.
 *
 * <p>Format de sortie JSONL : {@code {"prompt":"...","chosen":"...","rejected":"...","category":"...","source":"..."}}
 */
@Service
public class DpoGenerationService {

    private static final Logger log = LoggerFactory.getLogger(DpoGenerationService.class);
    private static final ObjectMapper mapper = new ObjectMapper();

    /** Seuil de similarité Jaccard au-dessus duquel une paire DPO est rejetée comme trop similaire. */
    private static final double SIMILARITY_THRESHOLD = 0.85;

    private static final String REJECTION_SYSTEM_PROMPT = """
            Tu génères des réponses incorrectes pour l'entraînement DPO (Direct Preference Optimization).
            Pour la question fournie, produis une réponse qui :
            - Semble bien rédigée et professionnelle en apparence
            - Contient une erreur factuelle subtile, une confusion de détails ou une hallucination plausible
            - A une longueur et un style similaires à ce que serait une réponse correcte
            Ne fournis que la réponse erronée, sans préambule ni explication.
            """;

    private final DatasetGeneratorService sftService;
    private final LlmChatClient chatClient;
    private final Path pairsFile;
    /**
     * Paires DPO issues des préférences A/B du Playground (choix humain entre deux réponses à
     * la même question). Fichier SÉPARÉ de {@code dpo_pairs.jsonl} : la génération DPO tronque
     * et réécrit ce dernier — mélanger les deux perdrait les préférences à chaque génération.
     */
    private final Path preferencePairsFile;
    private final List<DpoPair> preferencePairs = new CopyOnWriteArrayList<>();

    private final List<DpoPair> dpoPairs = new CopyOnWriteArrayList<>();
    /**
     * Tâches DPO. Écriture-traversante : toute mutation est répercutée dans {@code dpo_tasks}
     * (cf. {@link fr.spectra.persistence.PersistentTaskMap}). C'était la dernière famille de
     * tâches asynchrones dont l'état disparaissait à chaque redémarrage — les cinq autres
     * survivaient. Voir archives/docs/process/audit-simplification.fr.md (S1).
     */
    private final PersistentTaskMap<DpoTask> tasks;
    private final DpoTaskRepository taskRepository;
    /** Empêche deux générations DPO concurrentes de tronquer/écraser dpo_pairs.jsonl et la liste partagée. */
    private final java.util.concurrent.atomic.AtomicBoolean generationRunning =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    @Autowired @Lazy
    private DpoGenerationService self;

    public DpoGenerationService(DatasetGeneratorService sftService,
                                LlmChatClient chatClient,
                                DpoTaskRepository taskRepository,
                                @Value("${spectra.dataset.dir:./data/dataset}") String datasetDir) {
        this.sftService = sftService;
        this.chatClient = chatClient;
        this.taskRepository = taskRepository;
        this.tasks = new PersistentTaskMap<>(
                t -> taskRepository.save(DpoTaskEntity.fromDto(t)),
                taskRepository::deleteById,
                DpoTask::taskId,
                "DPO");
        this.pairsFile = Path.of(datasetDir).resolve("dpo_pairs.jsonl");
        this.preferencePairsFile = Path.of(datasetDir).resolve("dpo_preference_pairs.jsonl");
    }

    @PostConstruct
    private void loadPersistedPairs() {
        loadInto(pairsFile, dpoPairs, "dpo_pairs.jsonl");
        loadInto(preferencePairsFile, preferencePairs, "dpo_preference_pairs.jsonl");
        reconcileInterruptedTasks();
    }

    /**
     * Recharge les tâches depuis la base et solde en FAILED celles restées en vol.
     *
     * <p>Miroir de {@code IngestionService.reconcileInterruptedTasks()} : une tâche PENDING ou
     * PROCESSING retrouvée en base est orpheline, son exécution vivait dans la JVM précédente.
     */
    void reconcileInterruptedTasks() {
        try {
            Map<String, DpoTask> restored = new java.util.HashMap<>();
            int interrupted = 0;
            for (DpoTaskEntity e : taskRepository.findAll()) {
                DpoTask t = e.toDto();
                if ("PENDING".equals(t.status()) || "PROCESSING".equals(t.status())) {
                    t = t.failed("Interrompu par un redémarrage du serveur");
                    taskRepository.save(DpoTaskEntity.fromDto(t));
                    interrupted++;
                }
                restored.put(t.taskId(), t);
            }
            tasks.rehydrate(restored);
            if (interrupted > 0) {
                log.warn("{} tâche(s) DPO marquée(s) FAILED : interrompue(s) par un redémarrage",
                        interrupted);
            }
        } catch (Exception e) {
            log.warn("Rechargement de l'historique DPO impossible : {}", e.getMessage());
        }
    }

    private void loadInto(Path file, List<DpoPair> target, String label) {
        if (!Files.exists(file)) return;
        try (var lines = Files.lines(file)) {
            lines.forEach(line -> {
                try { target.add(mapper.readValue(line, DpoPair.class)); }
                catch (Exception ignored) {}
            });
            log.info("Paires DPO restaurées ({}): {}", label, target.size());
        } catch (Exception e) {
            log.warn("Impossible de charger {}: {}", label, e.getMessage());
        }
    }

    /**
     * Enregistre une préférence A/B du Playground comme paire DPO (choix humain entre la
     * réponse de référence et la variante). Ajout thread-safe (append + liste concurrente),
     * indépendant de la génération DPO qui n'écrit que {@code dpo_pairs.jsonl}.
     *
     * <p>Idempotent : une paire déjà enregistrée (même prompt, même chosen, même rejected) est
     * ignorée. Sans cela, un appelant répétitif — le ré-entraînement automatique déclenché tous
     * les N commentaires approuvés, qui repart de l'ensemble des commentaires — réenregistrerait
     * les mêmes paires à chaque cycle et les surpondérerait dans le dataset.</p>
     *
     * @return la paire créée, ou {@code null} si l'entrée est invalide (champ vide,
     *         chosen = rejected) ou déjà enregistrée
     */
    public synchronized DpoPair addPreferencePair(String prompt, String chosen, String rejected, String source) {
        if (prompt == null || chosen == null || rejected == null) return null;
        String p = prompt.trim(), c = chosen.trim(), r = rejected.trim();
        if (p.isEmpty() || c.isEmpty() || r.isEmpty() || c.equals(r)) return null;

        boolean duplicate = preferencePairs.stream().anyMatch(
                e -> p.equals(e.prompt()) && c.equals(e.chosen()) && r.equals(e.rejected()));
        if (duplicate) return null;

        DpoPair pair = new DpoPair(p, c, r, "playground-ab", source != null ? source : "playground-ab");
        try {
            Files.createDirectories(preferencePairsFile.getParent());
            Files.writeString(preferencePairsFile, mapper.writeValueAsString(pair) + "\n",
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            preferencePairs.add(pair);
            log.info("Préférence A/B enregistrée en paire DPO (source={}), total préférences: {}",
                    pair.source(), preferencePairs.size());
            return pair;
        } catch (Exception e) {
            log.warn("Échec d'enregistrement d'une préférence A/B DPO: {}", e.getMessage());
            return null;
        }
    }

    /** Paires DPO issues des préférences A/B (lecture seule). */
    public List<DpoPair> getPreferencePairs() {
        return List.copyOf(preferencePairs);
    }

    public String submit(int maxPairs) {
        if (!generationRunning.compareAndSet(false, true)) {
            return null; // une génération DPO est déjà en cours → l'appelant renvoie 409
        }
        String taskId = UUID.randomUUID().toString();
        tasks.put(taskId, new DpoTask(taskId, "PENDING", 0, 0, null, Instant.now(), null));
        (self != null ? self : this).runAsync(taskId, maxPairs);
        return taskId;
    }

    /** Toutes les paires DPO : générées + issues des préférences A/B du Playground. */
    public List<DpoPair> getAllPairs() {
        List<DpoPair> all = new ArrayList<>(dpoPairs.size() + preferencePairs.size());
        all.addAll(dpoPairs);
        all.addAll(preferencePairs);
        return List.copyOf(all);
    }

    /**
     * Exporte les paires DPO au format JSONL {@code {prompt, chosen, rejected, ...}} et
     * renvoie le chemin du fichier. C'est le format attendu par {@code trl.DPOTrainer} —
     * à ne pas confondre avec l'export SFT au format {@code conversations}.
     */
    public Path exportJsonl() throws java.io.IOException {
        Files.createDirectories(pairsFile.getParent());
        Path file = pairsFile.getParent().resolve("dpo_export_" + System.currentTimeMillis() + ".jsonl");
        List<DpoPair> all = getAllPairs();
        try (BufferedWriter writer = Files.newBufferedWriter(file)) {
            for (DpoPair pair : all) {
                writer.write(mapper.writeValueAsString(pair));
                writer.newLine();
            }
        }
        log.info("Paires DPO exportées: {} ({} générées + {} préférences A/B) → {}",
                all.size(), dpoPairs.size(), preferencePairs.size(), file);
        return file;
    }

    public DpoTask getTask(String taskId) {
        return tasks.get(taskId);
    }

    /**
     * Annulation coopérative d'une génération DPO : le statut passe immédiatement à
     * CANCELLED, la boucle s'arrête à la prochaine paire (les paires déjà générées
     * sont conservées). Même convention que {@code DatasetGeneratorService.cancelTask}.
     *
     * @return {@code false} si la tâche est inconnue ou déjà terminale
     */
    public boolean cancelTask(String taskId) {
        DpoTask task = tasks.get(taskId);
        if (task == null || "COMPLETED".equals(task.status())
                || "FAILED".equals(task.status()) || "CANCELLED".equals(task.status())) {
            return false;
        }
        tasks.put(taskId, new DpoTask(taskId, "CANCELLED", task.processed(), task.total(),
                "Annulé par l'utilisateur", task.startedAt(), Instant.now()));
        return true;
    }

    public List<DpoTask> getAllTasks() {
        return new ArrayList<>(tasks.values());
    }

    @Async
    protected void runAsync(String taskId, int maxPairs) {
        try (var ignored = fr.spectra.util.TaskMdc.bind("dpo", taskId)) {
            generate(taskId, maxPairs);
        } catch (Exception e) {
            log.error("Génération DPO {} échouée: {}", taskId, e.getMessage(), e);
            tasks.computeIfPresent(taskId, (k, t) -> t.failed(e.getMessage()));
        } finally {
            generationRunning.set(false);
        }
    }

    private void generate(String taskId, int maxPairs) throws Exception {
        List<TrainingPair> sftPairs = sftService.getAllPairs().stream()
                .filter(p -> !"negative".equals(p.metadata().category()))
                .toList();

        if (sftPairs.isEmpty()) {
            tasks.computeIfPresent(taskId, (k, t) -> t.failed(
                    "Aucune paire SFT disponible — lancez d'abord POST /api/dataset/generate"));
            return;
        }

        int total = (maxPairs > 0) ? Math.min(maxPairs, sftPairs.size()) : sftPairs.size();
        tasks.computeIfPresent(taskId, (k, t) ->
                new DpoTask(taskId, "RUNNING", 0, total, null, t.startedAt(), null));
        log.info("Génération DPO {}: {} paires à traiter", taskId, total);

        List<DpoPair> localPairs = new ArrayList<>();
        Files.createDirectories(pairsFile.getParent());

        try (BufferedWriter writer = Files.newBufferedWriter(pairsFile,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {

            for (int i = 0; i < total; i++) {
                // Annulation coopérative : on s'arrête à la prochaine paire, les paires
                // déjà écrites dans dpo_pairs.jsonl sont conservées.
                DpoTask current = tasks.get(taskId);
                if (current != null && "CANCELLED".equals(current.status())) {
                    dpoPairs.clear();
                    dpoPairs.addAll(localPairs);
                    log.info("Génération DPO {} annulée après {} paires", taskId, localPairs.size());
                    return;
                }
                TrainingPair sft = sftPairs.get(i);
                DpoPair dpo = generateRejected(sft);
                if (dpo != null) {
                    localPairs.add(dpo);
                    writer.write(mapper.writeValueAsString(dpo));
                    writer.newLine();
                    writer.flush();
                }
                int done = i + 1;
                // Ne pas écraser un statut CANCELLED positionné pendant l'appel LLM.
                tasks.computeIfPresent(taskId, (k, t) -> "CANCELLED".equals(t.status()) ? t
                        : new DpoTask(taskId, "RUNNING", done, total, null, t.startedAt(), null));
            }
        }

        dpoPairs.clear();
        dpoPairs.addAll(localPairs);

        tasks.computeIfPresent(taskId, (k, t) -> "CANCELLED".equals(t.status()) ? t
                : new DpoTask(taskId, "COMPLETED", localPairs.size(), total, null, t.startedAt(), Instant.now()));
        log.info("Génération DPO {} terminée: {} paires", taskId, localPairs.size());
    }

    private DpoPair generateRejected(TrainingPair sft) {
        try {
            String user    = extractRole(sft, "user");
            String chosen  = extractRole(sft, "assistant");
            if (user == null || chosen == null) return null;

            // Prompt = la question SEULE. La persona (message système) est réintroduite au moment
            // de l'export, sous forme de message à part entière du format conversationnel TRL.
            // La concaténer ici produisait un prompt en texte brut, sans marqueur de rôle, que
            // TRL passe tel quel au modèle — une mise en forme absente du SFT comme du service.
            String prompt = user;

            String rejected = chatClient.chat(REJECTION_SYSTEM_PROMPT, "Question : " + user);
            if (rejected == null || rejected.isBlank()) return null;

            String rejectedTrimmed = rejected.trim();
            double similarity = TextSimilarity.jaccard(chosen, rejectedTrimmed);
            if (similarity > SIMILARITY_THRESHOLD) {
                log.warn("Paire DPO ignorée — chosen/rejected trop similaires (Jaccard={}) pour : {}",
                        String.format("%.2f", similarity), user.substring(0, Math.min(60, user.length())));
                return null;
            }

            return new DpoPair(prompt, chosen, rejectedTrimmed,
                    sft.metadata().category(), sft.metadata().source());
        } catch (Exception e) {
            log.warn("Échec génération rejet DPO: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Similarité de Jaccard sur ensembles de mots pour détecter les paires chosen/rejected trop proches.
     */

    private String extractRole(TrainingPair pair, String role) {
        return pair.conversations().stream()
                .filter(m -> role.equals(m.role()))
                .map(TrainingPair.Message::content)
                .findFirst().orElse(null);
    }

    // ── Task DTO ─────────────────────────────────────────────────────────────

    public record DpoTask(
            String taskId,
            String status,
            int processed,
            int total,
            String error,
            Instant startedAt,
            Instant completedAt
    ) {
        public DpoTask failed(String error) {
            return new DpoTask(taskId, "FAILED", processed, total, error, startedAt, Instant.now());
        }
    }
}

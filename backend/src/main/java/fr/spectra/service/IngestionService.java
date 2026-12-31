package fr.spectra.service;

import fr.spectra.config.SpectraProperties;
import fr.spectra.dto.IngestionTask;
import fr.spectra.model.ExtractedDocument;
import fr.spectra.model.TextChunk;
import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.persistence.IngestedFileRepository;
import fr.spectra.persistence.PersistentTaskMap;
import fr.spectra.persistence.StreamSourceEntity;
import fr.spectra.service.extraction.DocumentExtractorFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import org.springframework.scheduling.annotation.Scheduled;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Service d'ingestion — transforme un fichier brut en chunks vectorisés interrogeables.
 *
 * <p><b>Pourquoi cette étape ?</b> Un LLM ne « connaît » pas vos documents. Pour qu'il
 * puisse répondre à partir de leur contenu (RAG), il faut d'abord découper chaque document
 * en petits passages (chunks), calculer une représentation numérique (embedding) de chacun,
 * puis stocker ces vecteurs dans une base vectorielle. C'est exactement ce que fait ce service ;
 * la recherche au moment de la question est ensuite assurée par {@link RagService}.</p>
 *
 * <p><b>Pipeline d'ingestion (par fichier) :</b></p>
 * <ol>
 *   <li><b>Déduplication SHA-256</b> — on hashe le flux d'octets ; un fichier déjà ingéré
 *       est ignoré (sauf {@code force=true}). Évite de gonfler l'index avec des doublons.</li>
 *   <li><b>Extraction</b> — un {@link DocumentExtractorFactory extracteur} dédié au format
 *       (PDF, DOCX, HTML, XLSX, JSON, Avro…) produit du texte brut. Les archives ZIP sont
 *       parcourues récursivement (profondeur max {@value #MAX_ZIP_DEPTH}).</li>
 *   <li><b>Nettoyage</b> — {@link TextCleanerService} normalise le texte (espaces, césures,
 *       artefacts d'OCR…) pour améliorer la qualité des embeddings.</li>
 *   <li><b>Chunking</b> — {@link ChunkingService} découpe en passages avec chevauchement.</li>
 *   <li><b>Embedding</b> — {@link EmbeddingService} vectorise les chunks par lots
 *       ({@code embeddingBatchSize}) pour limiter les allers-retours réseau.</li>
 *   <li><b>Indexation</b> — les vecteurs partent dans {@link ChromaDbClient} (recherche
 *       sémantique) et le texte dans {@link FtsService} (recherche lexicale BM25), ce qui
 *       rend possible la recherche hybride.</li>
 *   <li><b>Traçabilité GED</b> — {@link GedService} enregistre le document dans la gestion
 *       documentaire (audit, qualification automatique au-delà d'un seuil de score).</li>
 * </ol>
 *
 * <p><b>Robustesse mémoire & sécurité :</b> les gros fichiers et les « ZIP bombs » (archives
 * minuscules qui se décompressent en téraoctets) sont bornés par {@code maxUncompressedBytes}
 * — auto-calculé à partir du heap JVM et de la concurrence d'ingestion — et par
 * {@value #MAX_ZIP_ENTRIES} entrées max par archive. L'ingestion lourde tourne de façon
 * asynchrone via {@link IngestionTaskExecutor}, avec suivi de progression, annulation
 * ({@code cancelledTaskIds}) et purge mémoire planifiée des tâches terminées.</p>
 */
@Service
public class IngestionService {

    private CollectionMaintenanceGuard maintenanceGuard;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCollectionMaintenanceGuard(CollectionMaintenanceGuard guard) {
        this.maintenanceGuard = guard;
    }

    private CollectionMaintenanceGuard.Lease admitCollection(String collection) {
        return maintenanceGuard != null ? maintenanceGuard.acquire(collection) : CollectionMaintenanceGuard.Lease.NONE;
    }


    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);
    private static final String DEFAULT_COLLECTION = "spectra_documents";
    private static final int MAX_ZIP_DEPTH = 3;
    /** Nombre maximal d'entrées traitées par archive (protection ZIP bomb). */
    private static final int MAX_ZIP_ENTRIES = 10_000;

    // Direct-pipeline deps (used by ingest() and ingestLocalFiles())
    private final DocumentExtractorFactory extractorFactory;
    private final TextCleanerService textCleaner;
    private final ChunkingService chunkingService;
    private final EmbeddingService embeddingService;
    private final ChromaDbClient chromaDbClient;
    private final FtsService ftsService;
    private final int embeddingBatchSize;
    private final EmbeddingInputGuard inputGuard;
    /** Taille décompressée maximale par fichier local (mémoire ; garde-fou avant délégation). */
    private final long maxUncompressedBytes;
    /**
     * Plafond de tâches d'ingestion actives (PENDING/PROCESSING) simultanées ; 0 = illimité.
     * Contre-pression au niveau soumission : le sémaphore borne le traitement <i>concurrent</i>,
     * mais rien ne bornait le nombre de tâches <i>en attente</i> — un flot de soumissions
     * empilait fichiers temporaires et entrées de registre (en mémoire, mono-instance) plus vite
     * que le sémaphore ne les draine. Au-delà du plafond, une nouvelle soumission est rejetée (429).
     */
    private final int maxActiveIngestions;

    // Async + dedup deps (used by submit())
    private final IngestionTaskExecutor executor;
    private final IngestedFileRepository repository;
    private final GedService gedService;
    private final String defaultCollection;
    private final double autoQualifyThreshold;

    // Streaming (Kafka) upsert deps
    private final fr.spectra.persistence.StreamSourceRepository streamSourceRepository;

    /**
     * R8 — classification automatique. Injecté par champ et optionnel : les tests unitaires
     * construisent {@code IngestionService} directement, et le classifieur dépend lui-même de
     * {@link GedService} — l'injecter par constructeur alourdirait la signature partagée par
     * une dizaine de tests pour une dépendance que l'ingestion n'exige pas.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private DocumentClassificationService classificationService;

    /**
     * Tâches d'ingestion. Écriture-traversante : toute mutation est répercutée dans
     * {@code ingestion_tasks} (cf. {@link PersistentTaskMap}). La table et son entité
     * existaient depuis longtemps sans que rien ne les alimente — une tâche interrompue par un
     * redémarrage disparaissait donc de l'historique, alors que les jobs de fine-tuning et
     * d'installation de modèle, eux, survivaient. Voir archives/docs/process/audit-simplification.fr.md (S1).
     */
    private final PersistentTaskMap<IngestionTask> tasks;
    private final fr.spectra.persistence.IngestionTaskRepository taskRepository;
    private final Set<String> cancelledTaskIds = ConcurrentHashMap.newKeySet();
    /**
     * Hachages en cours d'ingestion (hash → instant de réservation). Empêche deux uploads
     * simultanés du MÊME contenu d'indexer chacun ses chunks (doublons vectoriels) avant que
     * la ligne GED n'existe. La réservation se libère au succès ; une réservation périmée
     * (ingestion échouée/crashée) est automatiquement reprise après {@link #INFLIGHT_TTL}.
     */
    private final Map<String, Instant> inFlightHashes = new ConcurrentHashMap<>();
    private static final Duration INFLIGHT_TTL = Duration.ofMinutes(15);
    /** Âge au-delà duquel un temp d'ingestion est considéré orphelin (bien > durée d'ingestion). */
    private static final Duration ORPHAN_TEMP_TTL = Duration.ofHours(2);

    public IngestionService(DocumentExtractorFactory extractorFactory,
                            TextCleanerService textCleaner,
                            ChunkingService chunkingService,
                            EmbeddingService embeddingService,
                            ChromaDbClient chromaDbClient,
                            FtsService ftsService,
                            IngestionTaskExecutor executor,
                            IngestedFileRepository repository,
                            GedService gedService,
                            fr.spectra.persistence.StreamSourceRepository streamSourceRepository,
                            fr.spectra.persistence.IngestionTaskRepository taskRepository,
                            SpectraProperties properties,
                            @org.springframework.beans.factory.annotation.Value("${spectra.pipeline.max-uncompressed-mb:0}") int maxUncompressedMb,
                            @org.springframework.beans.factory.annotation.Value("${spectra.pipeline.concurrent-ingestions:4}") int concurrentIngestions,
                            @org.springframework.beans.factory.annotation.Value("${spectra.pipeline.max-active-ingestions:0}") int maxActiveIngestions) {
        // 0 → auto-calcul selon le heap et la concurrence (évite l'OOM).
        this.maxUncompressedBytes = IngestionLimits.resolveMaxUncompressedBytes(maxUncompressedMb, concurrentIngestions);
        this.maxActiveIngestions = maxActiveIngestions;
        this.extractorFactory = extractorFactory;
        this.textCleaner = textCleaner;
        this.chunkingService = chunkingService;
        this.embeddingService = embeddingService;
        this.chromaDbClient = chromaDbClient;
        this.ftsService = ftsService;
        this.executor = executor;
        this.repository = repository;
        this.gedService = gedService;
        this.streamSourceRepository = streamSourceRepository;
        this.tasks = new PersistentTaskMap<>(
                t -> taskRepository.save(fr.spectra.persistence.IngestionTaskEntity.fromDto(t)),
                taskRepository::deleteById,
                IngestionTask::taskId,
                "ingestion");
        this.taskRepository = taskRepository;
        this.embeddingBatchSize = properties.pipeline().embeddingBatchSize();
        this.inputGuard = new EmbeddingInputGuard(embeddingService,
                properties.rag() == null || properties.rag().contextualHeadersEnabled());
        this.defaultCollection = properties.chromadb() != null
                ? properties.chromadb().effectiveCollection()
                : DEFAULT_COLLECTION;
        this.autoQualifyThreshold = properties.ged() != null
                ? properties.ged().effectiveAutoQualifyThreshold()
                : 0.0;
    }

    /**
     * Lance une ingestion asynchrone avec déduplication SHA-256.
     * Les fichiers déjà ingérés sont ignorés sauf si {@code force=true}.
     */
    public String submit(List<MultipartFile> files, boolean force) {
        return submit(files, force, null);
    }

    /**
     * Comme {@link #submit(List, boolean)}, mais vers une collection ChromaDB nommée au lieu de la
     * collection par défaut. {@code collection} vide ou {@code null} retombe sur {@link #defaultCollection}.
     *
     * <p>Sert à aligner l'ingestion sur la collection effectivement interrogée par un client (p. ex.
     * Argos Explorer, qui lit et écrit via une seule variable {@code claude.collection}) : sans cela
     * un document ingéré ici atterrit dans la collection par défaut des fichiers tandis que le
     * retrieval vise la collection de streaming, et la boucle ne se referme jamais.
     */
    public String submit(List<MultipartFile> files, boolean force, String collection) {
        String targetCollection = resolveCollection(collection);
        // Contre-pression : refuse une nouvelle soumission si trop de tâches sont déjà actives,
        // AVANT de copier quoi que ce soit sur le disque temporaire. Évite qu'un client sature
        // la mémoire/le disque de l'instance unique en empilant des centaines de tâches.
        if (maxActiveIngestions > 0 && activeIngestionCount() >= maxActiveIngestions) {
            executor.recordSubmissionRejected();
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Trop d'ingestions actives (" + maxActiveIngestions + " max) — réessayez "
                    + "une fois les tâches en cours terminées.");
        }
        String taskId = UUID.randomUUID().toString();
        List<String> allFileNames = files.stream().map(MultipartFile::getOriginalFilename).toList();

        List<String> toProcessNames = new ArrayList<>();
        List<Path> tempFiles = new ArrayList<>();
        Map<Path, String> tempFileToHash = new LinkedHashMap<>();

        Path tempDir;
        try {
            tempDir = Files.createTempDirectory("spectra-ingest-");
        } catch (Exception e) {
            log.error("Impossible de créer le répertoire temp: {}", e.getMessage());
            tasks.put(taskId, IngestionTask.pending(taskId, allFileNames).failed(e.getMessage()));
            return taskId;
        }

        // Record all items to check in bulk
        List<Path> allTempFiles = new ArrayList<>();
        List<String> allHashes = new ArrayList<>();
        List<String> allFileNamesOrdered = new ArrayList<>();
        // Échecs de préparation (copie/hash) : reportés dans la tâche au lieu d'être
        // silencieusement écartés (la tâche finissait COMPLETED sans trace).
        List<String> prepErrors = new ArrayList<>();

        for (MultipartFile file : files) {
            String fileName = file.getOriginalFilename();
            Path tempFile = tempDir.resolve(UUID.randomUUID() + "_" + (fileName != null ? fileName : "unknown"));
            try {
                String hash = copyAndHash(file.getInputStream(), tempFile);

                allTempFiles.add(tempFile);
                allHashes.add(hash);
                allFileNamesOrdered.add(fileName);
            } catch (Exception e) {
                log.warn("Erreur préparation fichier {}: {}", fileName, e.getMessage());
                prepErrors.add((fileName != null ? fileName : "?") + ": " + e.getMessage());
                try { Files.deleteIfExists(tempFile); } catch (Exception ignored) {}
            }
        }

        // Bulk check for existing files — distinguish active vs ARCHIVED (L1-5)
        Set<String> existingActiveHashes = new java.util.HashSet<>();
        Map<String, IngestedFileEntity> existingArchivedByHash = new java.util.HashMap<>();
        if (!force && !allHashes.isEmpty()) {
            repository.findAllById(allHashes).forEach(entity -> {
                if (entity.isDeletionPending()) {
                    existingActiveHashes.add(entity.getSha256());
                } else if (entity.isIngestionComplete()) {
                    if (entity.getLifecycle() == IngestedFileEntity.Lifecycle.ARCHIVED) {
                        existingArchivedByHash.put(entity.getSha256(), entity);
                    } else {
                        existingActiveHashes.add(entity.getSha256());
                    }
                }
            });
        }

        // Réservations propres à la tâche, y compris force=true : deux remplacements
        // simultanés ne doivent pas indexer en parallèle la même identité.
        Set<String> claimedHashes = ConcurrentHashMap.newKeySet();
        List<String> skippedAlreadyPresent = new ArrayList<>();
        List<IngestionTask.ArchivedDuplicate> skippedArchived = new ArrayList<>();

        for (int i = 0; i < allTempFiles.size(); i++) {
            Path tempFile = allTempFiles.get(i);
            String hash = allHashes.get(i);
            String fileName = allFileNamesOrdered.get(i);

            // Ignorer si déjà en base OU si une ingestion concurrente du même contenu est en
            // cours (réservation in-flight) — évite la double indexation des mêmes chunks.
            if (!force && existingArchivedByHash.containsKey(hash)) {
                log.info("Fichier ignoré (déjà présent mais archivé, sha256={}): {}", hash, fileName);
                skippedArchived.add(new IngestionTask.ArchivedDuplicate(fileName != null ? fileName : hash, hash));
                try { Files.deleteIfExists(tempFile); } catch (Exception ignored) {}
                continue;
            }
            if (!force && existingActiveHashes.contains(hash)) {
                log.info("Fichier ignoré (déjà ingéré, sha256={}): {}", hash, fileName);
                skippedAlreadyPresent.add(fileName != null ? fileName : hash);
                try { Files.deleteIfExists(tempFile); } catch (Exception ignored) {}
                continue;
            }
            if (!tryClaimHash(hash)) {
                log.info("Fichier ignoré (ingestion concurrente en cours, sha256={}): {}", hash, fileName);
                skippedAlreadyPresent.add(fileName != null ? fileName : hash);
                try { Files.deleteIfExists(tempFile); } catch (Exception ignored) {}
                continue;
            }
            claimedHashes.add(hash);

            tempFiles.add(tempFile);
            tempFileToHash.put(tempFile, hash);
            toProcessNames.add(fileName);
        }

        if (tempFiles.isEmpty()) {
            IngestionTask task = IngestionTask.pending(taskId, allFileNames)
                    .withFileErrors(prepErrors)
                    .withSkipped(skippedAlreadyPresent, skippedArchived);
            if (!prepErrors.isEmpty() && allTempFiles.isEmpty()) {
                // Aucun fichier n'a même pu être préparé : c'est un échec, pas un succès à 0 chunk.
                log.warn("Aucun fichier n'a pu être préparé — tâche {} en échec", taskId);
                tasks.put(taskId, task.failed("Aucun fichier n'a pu être préparé : "
                        + String.join(" ; ", prepErrors)));
            } else {
                log.info("Tous les fichiers déjà ingérés — tâche {} terminée immédiatement", taskId);
                tasks.put(taskId, task.completed(0));
            }
            try { Files.delete(tempDir); } catch (Exception ignored) {}
            return taskId;
        }

        tasks.put(taskId, IngestionTask.pending(taskId, allFileNames)
                .withFileErrors(prepErrors)
                .withSkipped(skippedAlreadyPresent, skippedArchived));
        executor.execute(taskId, toProcessNames, tempFiles, tasks, targetCollection, tempFileToHash,
                new IngestionTaskExecutor.IngestionCallback() {
                    @Override
                    public void beforeIndex(String hash, String fileName) {
                        // Ré-ingestion d'un contenu déjà en GED (force=true) : purge de
                        // l'ancienne version AVANT la ré-indexation — sinon chaque force
                        // dupliquait les chunks dans ChromaDB et BM25.
                        purgeForReingestion(hash);
                    }

                    @Override
                    public void onIngested(String hash, String fileName, int chunks) {
                        onIngested(hash, fileName, chunks, true);
                    }

                    @Override
                    public GedService.DocumentLock lockDocument(String hash) {
                        return gedService.lockDocument(hash);
                    }

                    @Override
                    public void onIngested(String hash, String fileName, int chunks, boolean complete) {
                        recordIngestion(hash, fileName, chunks, targetCollection, complete);
                        inFlightHashes.remove(hash); // libère la réservation : la dédup DB prend le relais
                        claimedHashes.remove(hash);
                    }

                    @Override
                    public void heartbeat() {
                        // Rafraîchit les réservations de la tâche pendant le traitement : une
                        // ingestion plus longue que le TTL (gros ZIP, embedder lent) voyait sa
                        // réservation « périmée » reprise par un upload concurrent du même
                        // contenu → double indexation.
                        Instant now = Instant.now();
                        claimedHashes.forEach(h -> inFlightHashes.computeIfPresent(h, (k, v) -> now));
                    }

                    @Override
                    public void onFinished() {
                        // Libère les réservations restantes (fichiers en ÉCHEC) dès la fin de la
                        // tâche : sans cela, une nouvelle tentative d'ingestion du même contenu
                        // était rejetée jusqu'à l'expiration du TTL (15 min). Uniquement celles
                        // réservées par CETTE tâche.
                        claimedHashes.forEach(inFlightHashes::remove);
                    }
                }, tempDir);

        return taskId;
    }

    /**
     * Purge les index (ChromaDB + BM25) de la version précédente d'un document déjà présent
     * en GED, avant sa ré-indexation. Une erreur bloque le remplacement : pas de nouveaux
     * chunks tant que l'ancienne indexation n'est pas effectivement retirée.
     */
    private void purgeForReingestion(String hash) {
        IngestedFileEntity existing = repository.findById(hash).orElse(null);
        if (existing == null) {
            return; // première ingestion : rien à purger
        }
        if (existing.isDeletionPending()) throw new IllegalStateException("Document en attente de suppression");
        // Commit avant de retirer des chunks : une reprise interrompue reste relançable.
        existing.setIngestionComplete(false);
        repository.saveAndFlush(existing);
        gedService.purgeDocumentIndexes(existing);
    }

    /**
     * Réserve un hachage pour l'ingestion. Retourne {@code false} si une ingestion du même
     * contenu est déjà en cours (réservation récente). Une réservation périmée (au-delà de
     * {@link #INFLIGHT_TTL}) est reprise atomiquement — une ingestion échouée n'est jamais
     * bloquée indéfiniment.
     */
    private boolean tryClaimHash(String hash) {
        Instant now = Instant.now();
        Instant prev = inFlightHashes.putIfAbsent(hash, now);
        if (prev == null) return true;
        if (Duration.between(prev, now).compareTo(INFLIGHT_TTL) > 0) {
            return inFlightHashes.replace(hash, prev, now);
        }
        return false;
    }

    /** Collection cible explicite, ou la collection par défaut quand l'appelant n'en nomme aucune. */
    private String resolveCollection(String collection) {
        return (collection != null && !collection.isBlank()) ? collection.strip() : defaultCollection;
    }

    /** Compatibilité ascendante — soumet sans forcer la ré-ingestion. */
    public String submit(List<MultipartFile> files) {
        return submit(files, false);
    }

    /**
     * Au démarrage, recharge les tâches depuis la base et solde celles restées en vol.
     *
     * <p>Une tâche PENDING ou PROCESSING retrouvée en base est forcément orpheline : son
     * exécution vivait dans la JVM précédente. La laisser telle quelle afficherait une barre de
     * progression éternellement figée — le même fantôme que
     * {@code FineTuningService.reconcileInterruptedJobs()} élimine côté entraînement, dont ceci
     * est le miroir.
     *
     * <p>Les tâches terminales sont rechargées intactes : c'est tout l'intérêt de la
     * persistance, l'historique d'ingestion survit désormais au redémarrage.
     */
    @jakarta.annotation.PostConstruct
    void reconcileInterruptedTasks() {
        try {
            Map<String, IngestionTask> restored = new java.util.HashMap<>();
            int interrupted = 0;
            for (fr.spectra.persistence.IngestionTaskEntity e : taskRepository.findAll()) {
                IngestionTask t = e.toDto();
                if (t.status() == IngestionTask.Status.PENDING
                        || t.status() == IngestionTask.Status.PROCESSING) {
                    t = t.failed("Interrompu par un redémarrage du serveur");
                    taskRepository.save(fr.spectra.persistence.IngestionTaskEntity.fromDto(t));
                    interrupted++;
                }
                restored.put(t.taskId(), t);
            }
            tasks.rehydrate(restored);
            if (interrupted > 0) {
                log.warn("{} tâche(s) d'ingestion marquée(s) FAILED : interrompue(s) par un redémarrage",
                        interrupted);
            }
            log.info("{} tâche(s) d'ingestion rechargée(s) depuis la base", restored.size());
        } catch (Exception e) {
            // Un historique illisible ne doit pas empêcher l'API de démarrer : on repart d'une
            // map vide plutôt que de bloquer l'ingestion.
            log.warn("Rechargement de l'historique d'ingestion impossible : {}", e.getMessage());
        }
    }

    public IngestionTask getTask(String taskId) {
        return tasks.get(taskId);
    }

    /** Nombre de tâches actives (PENDING ou PROCESSING) — dénominateur de la contre-pression. */
    long activeIngestionCount() {
        return tasks.values().stream()
                .filter(t -> t.status() == IngestionTask.Status.PENDING
                        || t.status() == IngestionTask.Status.PROCESSING)
                .count();
    }

    public List<IngestionTask> getAllTasks() {
        // Tri déterministe (plus récent d'abord) : l'ordre d'itération de la ConcurrentHashMap
        // faisait « sauter » les tâches dans l'UI à chaque polling.
        return tasks.values().stream()
                .sorted(java.util.Comparator.comparing(IngestionTask::createdAt,
                        java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())))
                .toList();
    }

    /**
     * Annule une tâche en cours. La tâche en exécution sera interrompue au prochain
     * point de contrôle dans l'exécuteur.
     */
    public boolean cancelTask(String taskId) {
        // Mise à jour ATOMIQUE : l'ancien enchaînement get() puis put() pouvait écraser un
        // statut COMPLETED/FAILED posé entre-temps par l'exécuteur (course annulation/fin).
        cancelledTaskIds.add(taskId);
        final boolean[] cancelled = {false};
        tasks.computeIfPresent(taskId, (k, t) -> {
            if (t.status() == IngestionTask.Status.COMPLETED
                    || t.status() == IngestionTask.Status.FAILED
                    || t.status() == IngestionTask.Status.CANCELLED) {
                return t;
            }
            cancelled[0] = true;
            return t.cancelled();
        });
        if (!cancelled[0]) cancelledTaskIds.remove(taskId);
        return cancelled[0];
    }

    public boolean isCancelled(String taskId) {
        return cancelledTaskIds.contains(taskId);
    }

    /** Supprime les tâches terminées / annulées datant de plus d'une heure. */
    @Scheduled(fixedDelay = 3_600_000)
    public void cleanupOldTasks() {
        Instant cutoff = Instant.now().minusSeconds(3600);
        // remove() et NON entrySet().removeIf() : la vue renvoyée par le décorateur est non
        // modifiable, précisément pour qu'une purge ne puisse pas vider la map en laissant les
        // lignes en base. Chaque suppression passe donc par le miroir.
        tasks.values().stream()
                .filter(t -> (t.status() == IngestionTask.Status.COMPLETED
                        || t.status() == IngestionTask.Status.FAILED
                        || t.status() == IngestionTask.Status.CANCELLED)
                        && t.completedAt() != null && t.completedAt().isBefore(cutoff))
                .map(IngestionTask::taskId)
                .toList()
                .forEach(tasks::remove);
        cancelledTaskIds.removeIf(id -> !tasks.containsKey(id));
        // Purge les réservations in-flight périmées (ingestions échouées/crashées) pour borner la mémoire.
        Instant claimCutoff = Instant.now().minus(INFLIGHT_TTL);
        inFlightHashes.entrySet().removeIf(e -> e.getValue().isBefore(claimCutoff));
    }

    /**
     * Supprime les fichiers/répertoires temporaires d'ingestion orphelins. En fonctionnement
     * normal le {@code finally} de l'exécuteur les nettoie ; mais un arrêt brutal de la JVM
     * (kill, OOM) mid-ingestion peut laisser des {@code spectra-ingest-*}/{@code spectra-url-*}
     * dans le répertoire temp. On ne supprime que ceux plus vieux que {@link #ORPHAN_TEMP_TTL}
     * — bien au-delà de toute ingestion en cours — pour ne jamais toucher un travail actif.
     */
    @Scheduled(fixedDelay = 3_600_000)
    public void cleanupOrphanedTempFiles() {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        long cutoffMillis = System.currentTimeMillis() - ORPHAN_TEMP_TTL.toMillis();
        try (var entries = Files.list(tmp)) {
            entries.filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith("spectra-ingest-") || n.startsWith("spectra-url-");
                    })
                    .filter(p -> {
                        try { return Files.getLastModifiedTime(p).toMillis() < cutoffMillis; }
                        catch (Exception e) { return false; }
                    })
                    .forEach(this::deleteRecursively);
        } catch (Exception e) {
            log.debug("Balayage des fichiers temp orphelins impossible: {}", e.getMessage());
        }
    }

    private void deleteRecursively(Path p) {
        try {
            if (Files.isDirectory(p)) {
                try (var walk = Files.walk(p)) {
                    walk.sorted(java.util.Comparator.reverseOrder())
                            .forEach(x -> { try { Files.deleteIfExists(x); } catch (Exception ignored) {} });
                }
            } else {
                Files.deleteIfExists(p);
            }
            log.info("Temp d'ingestion orphelin supprimé (ingestion interrompue): {}", p.getFileName());
        } catch (Exception e) {
            log.debug("Suppression du temp orphelin {} impossible: {}", p, e.getMessage());
        }
    }

    public Page<IngestedFileEntity> getHistory(int page, int size, String q) {
        PageRequest pageable = PageRequest.of(page, Math.min(size, 200),
                Sort.by(Sort.Direction.DESC, "ingestedAt"));
        if (q != null && !q.isBlank()) {
            return repository.findByFileNameContainingIgnoreCase(q.trim(), pageable);
        }
        return repository.findAll(pageable);
    }

    public IngestionTask registerTask(String taskId, List<String> fileNames) {
        IngestionTask task = IngestionTask.pending(taskId, fileNames);
        tasks.put(taskId, task);
        return task;
    }

    public void updateTask(String taskId, IngestionTask task) {
        tasks.put(taskId, task);
    }

    /** Persiste un hash en base après ingestion réussie. */
    public void recordIngestion(String hash, String fileName, int chunks) {
        recordIngestion(hash, fileName, chunks, defaultCollection);
    }

    /** Persiste un hash en base après ingestion réussie (avec collection explicite). */
    public void recordIngestion(String hash, String fileName, int chunks, String collection) {
        recordIngestion(hash, fileName, chunks, collection, true);
    }

    public void recordIngestion(String hash, String fileName, int chunks, String collection, boolean complete) {
        if (hash == null) return;
        try {
            String format = fileName != null && fileName.contains(".")
                    ? fileName.substring(fileName.lastIndexOf('.') + 1).toUpperCase()
                    : "UNKNOWN";
            double qualityScore = GedService.computeQualityScore(chunks, format);

            boolean alreadyExists = repository.existsById(hash);
            if (alreadyExists) {
                IngestedFileEntity entity = repository.findById(hash).orElseThrow();
                if (entity.isDeletionPending()) throw new IllegalStateException("Document en attente de suppression");
                // R4 — re-ingestion : incrémenter la version
                entity = gedService.incrementVersion(hash, "system");
                entity.setChunksCreated(chunks);
                entity.setCollectionName(collection);
                entity.setQualityScore(qualityScore);
                entity.setIngestionComplete(complete);
                entity.setArchivedAt(null);
                repository.save(entity);
                // R8 — le contenu a changé : la classification précédente ne le décrit plus.
                if (complete) triggerAutoClassification(hash, true);
            } else {
                IngestedFileEntity entity = new IngestedFileEntity(
                        hash, fileName, format, Instant.now(), chunks, collection, qualityScore);
                entity.setIngestionComplete(complete);
                repository.save(entity);
                // R6 — audit initial
                gedService.audit(hash, fr.spectra.persistence.AuditLogEntity.Action.INGESTED,
                        "system",
                        java.util.Map.of("chunks", String.valueOf(chunks),
                                         "quality", String.format("%.2f", qualityScore),
                                         "collection", collection != null ? collection : ""));
                // Amélioration 4 — auto-qualification si score ≥ seuil configuré
                if (complete && autoQualifyThreshold > 0.0 && qualityScore >= autoQualifyThreshold) {
                    try {
                        gedService.transitionLifecycle(hash,
                                fr.spectra.persistence.IngestedFileEntity.Lifecycle.QUALIFIED, "auto-qualify");
                        log.info("Document {} auto-qualifié (score={}, seuil={})", hash, qualityScore, autoQualifyThreshold);
                    } catch (Exception e) {
                        log.warn("Auto-qualification échouée pour {} : {}", hash, e.getMessage());
                    }
                }
                // R8 — classification automatique si activée (asynchrone et best-effort).
                if (complete) triggerAutoClassification(hash, false);
            }
        } catch (Exception e) {
            log.warn("Erreur persistance ingestion {}: {}", hash, e.getMessage());
            throw new IllegalStateException("Persistance de l'ingestion échouée : " + hash, e);
        }
    }

    /**
     * Déclenche la classification automatique du document fraîchement indexé.
     *
     * <p>Best-effort par construction : le service est injecté en option (il est absent des
     * tests unitaires qui instancient {@code IngestionService} directement) et toute erreur
     * est absorbée — une ingestion réussie ne doit jamais être signalée en échec parce que
     * le LLM était indisponible au moment de l'étiquetage.</p>
     */
    private void triggerAutoClassification(String hash, boolean force) {
        if (classificationService == null) return;
        try {
            classificationService.triggerAutoClassification(hash, force);
        } catch (Exception e) {
            log.warn("Classification automatique non déclenchée pour {} : {}", hash, e.getMessage());
        }
    }

    /**
     * Ingère un seul fichier depuis un InputStream (utilisé par UrlIngestionService).
     * Stream via un fichier temporaire pour éviter de charger l'intégralité en mémoire.
     *
     * <p>Passe par le sémaphore de concurrence de l'exécuteur et par la réservation
     * in-flight : ce chemin contournait les deux, permettant à N requêtes URL simultanées
     * de saturer la mémoire et à deux soumissions concurrentes du même contenu de
     * double-indexer leurs chunks.</p>
     *
     * @param collectionName nom de la collection ChromaDB cible (résolue en interne) —
     *   également enregistré en GED, pour que la suppression synchronisée nettoie la
     *   bonne collection.
     */
    public int ingest(String fileName, InputStream inputStream, String collectionName) throws Exception {
        Path tempFile = Files.createTempFile("spectra-url-", null);
        try {
            String hash = copyAndHash(inputStream, tempFile);
            IngestionTaskExecutor.IngestOneResult r = ingestPrepared(fileName, tempFile, hash, collectionName);
            if (!r.complete()) throw new PartialIngestionException(r.error(), r.chunks());
            return r.chunks();
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    private IngestionTaskExecutor.IngestOneResult ingestPrepared(String fileName, Path path,
                                                                 String hash, String collection) throws Exception {
        try (var lease = admitCollection(collection)) {
            return ingestPreparedAdmitted(fileName, path, hash, collection);
        }
    }

    private IngestionTaskExecutor.IngestOneResult ingestPreparedAdmitted(String fileName, Path path,
                                                                 String hash, String collection) throws Exception {
        if (!tryClaimHash(hash)) return new IngestionTaskExecutor.IngestOneResult(0, null, 0, true);
        try (GedService.DocumentLock ignored = gedService.lockDocument(hash)) {
            IngestedFileEntity existing = repository.findById(hash).orElse(null);
            if (existing != null && (existing.isIngestionComplete() || existing.isDeletionPending())) {
                return new IngestionTaskExecutor.IngestOneResult(0, null, 0, true);
            }
            purgeForReingestion(hash);
            String collectionId = chromaDbClient.getOrCreateCollection(collection);
            IngestionTaskExecutor.IngestOneResult r = executor.ingestOneWithPermit(fileName, path,
                    collectionId, collection, i -> inFlightHashes.computeIfPresent(hash, (k, v) -> Instant.now()), hash);
            if (r.chunks() > 0 || !r.complete()) recordIngestion(hash, fileName, r.chunks(), collection, r.complete());
            return r;
        } finally {
            inFlightHashes.remove(hash);
        }
    }

    /**
     * Ingère une liste de fichiers locaux de façon synchrone (utilisé par BatchService).
     */
    public int ingestLocalFiles(List<Path> paths) {
        try {
            String collectionId = chromaDbClient.getOrCreateCollection(defaultCollection);
            int total = 0;
            for (Path path : paths) {
                try {
                    long fileSize = Files.size(path);
                    if (fileSize > maxUncompressedBytes) {
                        log.warn("Fichier ignoré (trop grand {}MB > {}MB): {}",
                                fileSize / (1024 * 1024), maxUncompressedBytes / (1024 * 1024), path);
                        continue;
                    }
                    // Hash en streaming (pas de chargement complet en mémoire).
                    String hash;
                    try (InputStream in = Files.newInputStream(path)) {
                        hash = sha256(in);
                    }
                    // Dédup : ne pas ré-indexer un document déjà ingéré (sinon chaque relance
                    // du batch duplique tous les chunks dans ChromaDB et BM25).
                    // Pipeline unique via l'exécuteur (gestion .zip + comptage partiel inclus),
                    // sous le sémaphore de concurrence comme les autres chemins.
                    IngestionTaskExecutor.IngestOneResult r = ingestPrepared(
                            path.getFileName().toString(), path, hash, defaultCollection);
                    if (!r.complete()) log.warn("Ingestion partielle de {} : {}", path, r.error());
                    total += r.chunks();
                } catch (Exception e) {
                    log.warn("Erreur ingestion fichier {}: {}", path, e.getMessage());
                }
            }
            return total;
        } catch (Exception e) {
            log.error("Erreur lors de l'ingestion locale: {}", e.getMessage(), e);
            return 0;
        }
    }

    // ── Ingestion streaming (Kafka) — upsert par identité métier ────────────────

    /** Résultat d'un {@link #upsertFromStream}. */
    public record UpsertResult(String sourceKey, Kind kind, int removedChunks, int indexedChunks) {
        public enum Kind { UPSERTED, UNCHANGED, DELETED }
        static UpsertResult upserted(String key, int removed, int indexed) { return new UpsertResult(key, Kind.UPSERTED, removed, indexed); }
        static UpsertResult unchanged(String key) { return new UpsertResult(key, Kind.UNCHANGED, 0, 0); }
        static UpsertResult deleted(String key, int removed) { return new UpsertResult(key, Kind.DELETED, removed, 0); }
    }

    /**
     * Upsert streaming : remplace (du point de vue métier) tous les chunks portant la clé
     * {@code sourceKey} par la version courante du contenu. Enrichit le RAG au fil de l'eau.
     *
     * <p>Contrairement à {@link #ingest}, ne fait <b>pas</b> de déduplication SHA-256 par contenu
     * (on veut remplacer, pas ignorer). Le flux est :</p>
     * <ol>
     *   <li><b>Tombstone</b> — un contenu vide (message Kafka {@code value=null}) supprime l'entrée.</li>
     *   <li><b>Idempotence</b> — si le hash du texte nettoyé est identique à la dernière version
     *       indexée, on ne fait rien (absorbe les rejeux at-least-once).</li>
     *   <li><b>Stage-publish-prune</b> — prépare les deux index sous une identité de version,
     *       publie le pointeur SQL après réussite, puis retire les versions obsolètes.
     *       Les recherches n'acceptent que la version publiée.</li>
     * </ol>
     *
     * @param sourceKey    identité métier stable (ex. {@code kafka://<topic>/<key>}) — sert de sourceFile
     * @param logicalName  nom logique portant l'extension de routage (ex. {@code <sourceKey>.json})
     * @param content      flux du payload brut du message
     * @param collectionName collection ChromaDB cible (dédiée au flux)
     * @param offsetRef    référence topic/partition/offset (diagnostic), peut être {@code null}
     */
    public UpsertResult upsertFromStream(String sourceKey, String logicalName, InputStream content,
                                         String collectionName, String offsetRef) throws Exception {
        return upsertFromStream(sourceKey, logicalName, content, collectionName, offsetRef, Map.of());
    }

    /**
     * Variante acceptant des métadonnées supplémentaires (temporelles, champs mappés…) fusionnées
     * dans chaque chunk — utile pour le filtrage/tri par récence au retrieval.
     */
    public synchronized UpsertResult upsertFromStream(String sourceKey, String logicalName, InputStream content,
                                         String collectionName, String offsetRef,
                                         Map<String, String> extraMetadata) throws Exception {
        try (var lease = admitCollection(collectionName)) {
            return upsertFromStreamAdmitted(sourceKey, logicalName, content, collectionName, offsetRef, extraMetadata);
        }
    }

    private UpsertResult upsertFromStreamAdmitted(String sourceKey, String logicalName, InputStream content,
                                         String collectionName, String offsetRef,
                                         Map<String, String> extraMetadata) throws Exception {
        String collectionId = chromaDbClient.getOrCreateCollection(collectionName);

        // Kafka tombstones bypass format-specific extractors (an empty JSON/XML is not a document).
        java.io.PushbackInputStream payload = new java.io.PushbackInputStream(content, 1);
        int first = payload.read();
        if (first < 0) {
            if (sourceKey.startsWith("source://")) throw new fr.spectra.service.extraction.ExtractionException(
                    "Empty source document; published version retained");
            return UpsertResult.deleted(sourceKey, purgeStreamSource(sourceKey, collectionName));
        }
        payload.unread(first);

        // 1. Extraction → nettoyage → chunking (sourceFile = clé métier stable)
        String contentType = extractorFactory.resolveContentType(logicalName);
        var extractor = extractorFactory.getExtractor(contentType);
        ExtractedDocument doc = extractor.extract(logicalName, payload);
        String cleanedText = textCleaner.clean(doc.text());

        // Fraîcheur temporelle : horodatage d'ingestion + métadonnées fournies (eventTime, champs mappés).
        Map<String, String> metadata = new java.util.HashMap<>(doc.metadata());
        metadata.put("ingestedAt", Instant.now().toString());
        if (extraMetadata != null) metadata.putAll(extraMetadata);
        List<TextChunk> chunks = inputGuard.fit(chunkingService.chunk(cleanedText, sourceKey, metadata),
                EmbeddingContract.orDefault(chromaDbClient.embeddingContract(collectionName)));

        // 2. Tombstone : plus de contenu → suppression pure
        if (chunks.isEmpty()) {
            if (sourceKey.startsWith("source://")) {
                throw new fr.spectra.service.extraction.ExtractionException(
                        "Source document produced no searchable content; published version retained");
            }
            StreamSourceEntity pending = streamSourceRepository.findById(sourceKey).orElse(null);
            if (pending != null) {
                pending.setContentHash(null); // durable deletion intent; retries remain necessary
                streamSourceRepository.saveAndFlush(pending);
            }
            int removed = purgeSource(collectionId, collectionName, sourceKey);
            streamSourceRepository.deleteById(sourceKey);
            log.info("Upsert streaming '{}' : tombstone → {} chunks supprimés", sourceKey, removed);
            return UpsertResult.deleted(sourceKey, removed);
        }

        // 3. Idempotence : contenu inchangé → no-op (rejeu)
        // Connector provenance participates in publication identity; Kafka replay semantics stay unchanged.
        String provenance = sourceKey.startsWith("source://") && extraMetadata != null
                ? new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(new java.util.TreeMap<>(extraMetadata)) : "";
        String contentHash = sha256(new java.io.ByteArrayInputStream((sourceKey + "\n" + collectionName + "\n" + cleanedText + provenance).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        StreamSourceEntity existing = streamSourceRepository.findById(sourceKey).orElse(null);
        if (existing != null && contentHash.equals(existing.getContentHash())) {
            log.debug("Upsert streaming '{}' : contenu inchangé, ignoré", sourceKey);
            cleanupObsoleteStreamVersions(collectionId, collectionName, sourceKey, contentHash);
            return UpsertResult.unchanged(sourceKey);
        }

        // Stage the complete new version before changing the durable publication pointer.
        List<TextChunk> versioned = chunks.stream().map(chunk -> {
            Map<String, String> meta = new java.util.HashMap<>(chunk.metadata());
            meta.put("sha256", contentHash);
            meta.put("streamVersion", contentHash);
            // Stable IDs make retries after an ambiguous response idempotent in Chroma.
            String id = java.util.UUID.nameUUIDFromBytes((contentHash + ":" + chunk.index())
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
            return new TextChunk(id, chunk.text(), chunk.index(), chunk.sourceFile(), meta);
        }).toList();
        embedAndIndex(collectionId, collectionName, versioned);
        recordUpsert(existing, sourceKey, collectionName, contentHash, chunks.size(), offsetRef);
        int removed = cleanupObsoleteStreamVersions(collectionId, collectionName, sourceKey, contentHash);
        log.info("Upsert streaming '{}' : {} chunks (−{} ancienne version)", sourceKey, chunks.size(), removed);
        return UpsertResult.upserted(sourceKey, removed, chunks.size());
    }

    /**
     * Purge complète d'une source du flux : retire ses chunks des deux index (ChromaDB + BM25)
     * et supprime son état de suivi. Utilisé par la politique de rétention du flux Kafka.
     *
     * @return nombre de chunks supprimés côté vecteur
     */
    public synchronized int purgeStreamSource(String sourceKey, String collectionName) {
        String collectionId = chromaDbClient.getOrCreateCollection(collectionName);
        StreamSourceEntity pending = streamSourceRepository.findById(sourceKey).orElse(null);
        if (pending != null) {
            pending.setContentHash(null);
            streamSourceRepository.saveAndFlush(pending);
        }
        int removed = purgeSource(collectionId, collectionName, sourceKey);
        streamSourceRepository.deleteById(sourceKey);
        return removed;
    }

    private int purgeSource(String collectionId, String collectionName, String sourceKey) {
        int removed = chromaDbClient.deleteBySource(collectionId, sourceKey);
        ftsService.removeBySource(sourceKey, collectionName);
        return removed;
    }

    private int cleanupObsoleteStreamVersions(String collectionId, String collectionName,
                                               String sourceKey, String retainedHash) {
        int removed = chromaDbClient.deleteObsoleteStreamVersions(collectionId, sourceKey, retainedHash);
        ftsService.pruneStreamVersions(sourceKey, collectionName, retainedHash);
        return removed;
    }

    /** Embed les chunks par lot et les indexe dans ChromaDB puis BM25. */
    private void embedAndIndex(String collectionId, String collectionName, List<TextChunk> chunks) {
        EmbeddingContract contract = EmbeddingContract.orDefault(chromaDbClient.embeddingContract(collectionName));
        for (int i = 0; i < chunks.size(); i += embeddingBatchSize) {
            int end = Math.min(i + embeddingBatchSize, chunks.size());
            List<TextChunk> batch = chunks.subList(i, end);
            List<List<Float>> batchEmbeddings = embeddingService.embedBatch(
                    inputGuard.documentTexts(batch, contract));
            chromaDbClient.addDocuments(collectionId, batch, batchEmbeddings);
        }
        ftsService.indexChunks(chunks, collectionName);
    }

    private void recordUpsert(StreamSourceEntity existing, String sourceKey, String collectionName,
                              String contentHash, int chunkCount, String offsetRef) {
        try {
            StreamSourceEntity entity = existing != null ? existing : new StreamSourceEntity(sourceKey, collectionName);
            entity.setCollection(collectionName);
            entity.setContentHash(contentHash);
            entity.setVersionedPublication(true);
            entity.setChunkCount(chunkCount);
            entity.setVersion(entity.getVersion() + 1);
            entity.setLastUpdatedAt(Instant.now());
            if (offsetRef != null) entity.setLastOffsetRef(offsetRef);
            streamSourceRepository.saveAndFlush(entity);
        } catch (Exception e) {
            throw new IllegalStateException("Publication de la version streaming échouée : " + sourceKey, e);
        }
    }

    // ── Pipeline direct ───────────────────────────────────────────────────────

    /**
     * Package-visible pour les tests — délègue à l'unique pipeline d'extraction/chunking/
     * indexation de {@link IngestionTaskExecutor}. La logique ZIP (walk récursif, bornes anti
     * ZIP-bomb, filtrage des entrées) n'est plus dupliquée ici : une seule implémentation évite
     * la dérive entre le chemin upload (asynchrone) et le chemin URL/batch.
     */
    int processZip(InputStream zipStream, String archiveName, String collectionId) throws Exception {
        return executor.ingestZip(zipStream, archiveName, collectionId, defaultCollection);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Copie un InputStream vers un fichier temp et retourne son SHA-256 hex.
     */
    private String copyAndHash(InputStream in, Path dest) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (DigestInputStream dis = new DigestInputStream(in, digest);
             OutputStream out = Files.newOutputStream(dest)) {
            dis.transferTo(out);
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }

    private String sha256(InputStream in) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (DigestInputStream dis = new DigestInputStream(in, digest)) {
            dis.transferTo(OutputStream.nullOutputStream());
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }
}

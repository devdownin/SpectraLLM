package fr.spectra.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import fr.spectra.dto.GedDocumentFilter;
import fr.spectra.persistence.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

/**
 * R1–R7 — Service GED central.
 * Gère le cycle de vie, les tags, les liens document↔modèle, l'audit trail,
 * l'archivage structuré et le score de qualité.
 */
@Service
public class GedService {

    private static final Logger log = LoggerFactory.getLogger(GedService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long TOP_TAGS_TTL_MS = 30_000;

    // Cache TTL des top-tags pour /api/ged/stats (évite de reparser tout le JSON à chaque appel).
    private volatile List<Map<String, Object>> cachedTopTags = List.of();
    private volatile long topTagsCachedAt = 0L;

    // Même cache pour la répartition par catégorie (R8).
    private volatile List<Map<String, Object>> cachedTopCategories = List.of();
    private volatile long topCategoriesCachedAt = 0L;

    private final IngestedFileRepository      fileRepo;
    private final DocumentModelLinkRepository linkRepo;
    private final AuditLogRepository          auditRepo;
    private final ChromaDbClient              chromaDbClient;
    private final FtsService                  ftsService;
    private final Path                        archiveRoot;
    private final boolean                     auditKeepFileName;
    // Verrous bornés : ingestion/remplacement/suppression d'une identité sont sérialisés.
    private final java.util.concurrent.locks.ReentrantLock[] documentLocks =
            java.util.stream.IntStream.range(0, 256)
                    .mapToObj(i -> new java.util.concurrent.locks.ReentrantLock())
                    .toArray(java.util.concurrent.locks.ReentrantLock[]::new);

    public interface DocumentLock extends AutoCloseable {
        @Override void close();
    }

    public DocumentLock lockDocument(String sha256) {
        var lock = documentLocks[Math.floorMod(sha256.hashCode(), documentLocks.length)];
        lock.lock();
        return lock::unlock;
    }

    // Auto-injection pour invoquer les méthodes @Transactional via le proxy Spring.
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private GedService self;

    public GedService(IngestedFileRepository fileRepo,
                      DocumentModelLinkRepository linkRepo,
                      AuditLogRepository auditRepo,
                      ChromaDbClient chromaDbClient,
                      FtsService ftsService,
                      String archiveDir) {
        this(fileRepo, linkRepo, auditRepo, chromaDbClient, ftsService, archiveDir, true);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GedService(IngestedFileRepository fileRepo,
                      DocumentModelLinkRepository linkRepo,
                      AuditLogRepository auditRepo,
                      ChromaDbClient chromaDbClient,
                      FtsService ftsService,
                      @Value("${spectra.ged.archive-dir:./data/archive}") String archiveDir,
                      @Value("${spectra.ged.audit-keep-file-name:true}") boolean auditKeepFileName) {
        this.fileRepo          = fileRepo;
        this.linkRepo          = linkRepo;
        this.auditRepo         = auditRepo;
        this.chromaDbClient    = chromaDbClient;
        this.ftsService        = ftsService;
        this.archiveRoot       = Path.of(archiveDir);
        this.auditKeepFileName = auditKeepFileName;
    }

    /** Bounded sample of stored text, never a reconstruction of the original file. */
    public record DocumentPreview(List<String> chunks, boolean truncated) {}

    public DocumentPreview preview(String sha256) {
        return preview(sha256, null);
    }

    public DocumentPreview preview(String sha256, java.util.Set<String> allowedCollections) {
        IngestedFileEntity doc = requireDoc(sha256);
        if (allowedCollections != null
                && (doc.getCollectionName() == null || !allowedCollections.contains(doc.getCollectionName()))) {
            throw new NoSuchElementException("Document introuvable : " + sha256);
        }
        if (doc.getCollectionName() == null || doc.getCollectionName().isBlank()) {
            return new DocumentPreview(List.of(), false);
        }
        String collectionId = chromaDbClient.resolveCollectionIdUnchecked(doc.getCollectionName());
        List<String> chunks = chromaDbClient.getDocumentTextsByMetadata(collectionId, "sha256", sha256, 13);
        boolean truncated = chunks.size() > 12 || chunks.stream().anyMatch(c -> c.length() > 2000);
        return new DocumentPreview(chunks.stream().limit(12)
                .map(c -> c.substring(0, Math.min(c.length(), 2000))).toList(), truncated);
    }

    // ── R2 — Cycle de vie ────────────────────────────────────────────────────

    private RagQueryCache ragQueryCache;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRagQueryCache(RagQueryCache ragQueryCache) {
        this.ragQueryCache = ragQueryCache;
    }

    @Transactional
    public IngestedFileEntity transitionLifecycle(String sha256,
                                                   IngestedFileEntity.Lifecycle target,
                                                   String actor) {
        IngestedFileEntity doc = requireDoc(sha256);
        IngestedFileEntity.Lifecycle previous = doc.getLifecycle();
        previous.validateTransition(target);   // machine à états
        doc.setLifecycle(target);
        // Trace la date d'archivage réelle : la purge de rétention s'appuie dessus (et non
        // plus sur ingestedAt, qui purgeait immédiatement un vieux document tout juste archivé).
        doc.setArchivedAt(target == IngestedFileEntity.Lifecycle.ARCHIVED ? Instant.now() : null);
        fileRepo.save(doc);

        audit(sha256, AuditLogEntity.Action.LIFECYCLE_CHANGED, actor,
              Map.of("from", previous.name(), "to", target.name()));

        if (target == IngestedFileEntity.Lifecycle.ARCHIVED) {
            writeManifest(doc); // R3
        }
        if (ragQueryCache != null) {
            ragQueryCache.invalidateCollection(doc.getCollectionName());
        }
        return doc;
    }

    // ── R3 — Archivage structuré avec manifest.json ──────────────────────────

    public void writeManifest(IngestedFileEntity doc) {
        Path dir = archiveRoot.resolve(doc.getSha256());
        try {
            Files.createDirectories(dir);
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("sha256", doc.getSha256());
            manifest.put("fileName", doc.getFileName());
            manifest.put("format", doc.getFormat());
            manifest.put("ingestedAt", doc.getIngestedAt().toString());
            manifest.put("lifecycle", doc.getLifecycle().name());
            manifest.put("version", doc.getVersion());
            manifest.put("tags", doc.getTags());
            manifest.put("categories", doc.getCategories());
            manifest.put("classificationSummary", doc.getClassificationSummary());
            manifest.put("classifierModel", doc.getClassifierModel());
            manifest.put("classifiedAt", doc.getClassifiedAt() != null ? doc.getClassifiedAt().toString() : null);
            manifest.put("qualityScore", doc.getQualityScore());
            manifest.put("collectionName", doc.getCollectionName());
            manifest.put("chunksCreated", doc.getChunksCreated());
            manifest.put("archivedAt", (doc.getArchivedAt() != null ? doc.getArchivedAt() : Instant.now()).toString());
            List<Map<String, String>> links = linkRepo.findByDocumentSha256(doc.getSha256())
                    .stream()
                    .map(l -> Map.of("model", l.getModelName(),
                                     "type", l.getLinkType().name(),
                                     "at", l.getLinkedAt().toString()))
                    .toList();
            manifest.put("modelLinks", links);

            MAPPER.writerWithDefaultPrettyPrinter()
                  .writeValue(dir.resolve("manifest.json").toFile(), manifest);
            log.info("Manifest GED écrit : {}", dir.resolve("manifest.json"));
        } catch (IOException e) {
            log.warn("Impossible d'écrire le manifest pour {} : {}", doc.getSha256(), e.getMessage());
        }
    }

    // ── R4 — Versioning ──────────────────────────────────────────────────────

    @Transactional
    public IngestedFileEntity incrementVersion(String sha256, String actor) {
        IngestedFileEntity doc = requireDoc(sha256);
        int newVersion = doc.getVersion() + 1;
        doc.setVersion(newVersion);
        doc.setLifecycle(IngestedFileEntity.Lifecycle.INGESTED);
        // Rafraîchit la date : la rétention (auto-archivage à N jours d'ingestedAt) archivait
        // dès la nuit suivante un document ancien tout juste ré-ingéré.
        doc.setIngestedAt(Instant.now());
        fileRepo.save(doc);
        audit(sha256, AuditLogEntity.Action.RE_INGESTED, actor,
              Map.of("newVersion", String.valueOf(newVersion)));
        // Un document ARCHIVED ré-ingéré redevient visible : même invalidation qu'un changement de cycle de vie.
        if (ragQueryCache != null) {
            ragQueryCache.invalidateCollection(doc.getCollectionName());
        }
        return doc;
    }

    // ── R5 — Tags thématiques ────────────────────────────────────────────────

    @Transactional
    public IngestedFileEntity addTags(String sha256, List<String> newTags, String actor) {
        IngestedFileEntity doc = requireDoc(sha256);
        // LinkedHashSet : dédoublonnage O(1) en préservant l'ordre (l'ancien contains() était O(n²)).
        Set<String> mergedSet = new LinkedHashSet<>(doc.getTags());
        newTags.stream()
               .map(String::trim)
               .filter(t -> !t.isBlank())
               .forEach(mergedSet::add);
        List<String> merged = new ArrayList<>(mergedSet);
        doc.setTags(merged);
        fileRepo.save(doc);
        audit(sha256, AuditLogEntity.Action.TAGGED, actor, Map.of("added", String.join(",", newTags)));
        return doc;
    }

    @Transactional
    public IngestedFileEntity removeTags(String sha256, List<String> removedTags, String actor) {
        IngestedFileEntity doc = requireDoc(sha256);
        List<String> updated = new ArrayList<>(doc.getTags());
        updated.removeAll(removedTags);
        doc.setTags(updated);
        fileRepo.save(doc);
        audit(sha256, AuditLogEntity.Action.UNTAGGED, actor,
              Map.of("removed", String.join(",", removedTags)));
        return doc;
    }

    // ── R8 — Classification automatique ──────────────────────────────────────

    /**
     * Persiste le verdict du classifieur sur un document.
     *
     * <p>Les catégories remplacent intégralement les précédentes (une reclassification est
     * un nouveau jugement, pas un cumul) mais ne touchent jamais aux {@code tags} saisis à
     * la main : les deux annotations coexistent et restent comparables.</p>
     *
     * @param categories  étiquettes retenues, triées par confiance décroissante
     * @param scoresJson  confiances sérialisées ({@code {"label":0.87}})
     * @param summary     résumé d'une phrase, nullable
     * @param model       modèle ayant produit le verdict
     */
    @Transactional
    public IngestedFileEntity applyClassification(String sha256, List<String> categories,
                                                   String scoresJson, String summary,
                                                   String model, String actor) {
        IngestedFileEntity doc = requireDoc(sha256);
        doc.setCategories(new ArrayList<>(categories));
        doc.setCategoryScores(scoresJson);
        doc.setClassificationSummary(summary);
        doc.setClassifierModel(model);
        doc.setClassifiedAt(Instant.now());
        fileRepo.save(doc);

        // Invalide le cache : les stats afficheraient sinon l'ancienne répartition
        // pendant tout un TTL après une classification par lot.
        topCategoriesCachedAt = 0L;
        if (ragQueryCache != null) {
            ragQueryCache.invalidateCollection(doc.getCollectionName());
        }

        audit(sha256, AuditLogEntity.Action.CLASSIFIED, actor,
              Map.of("categories", String.join(",", categories),
                     "model", model != null ? model : ""));
        return doc;
    }

    // ── R1 — Liens document ↔ modèle ─────────────────────────────────────────

    @Transactional
    public DocumentModelLinkEntity linkToModel(String sha256, String modelName,
                                               DocumentModelLinkEntity.LinkType linkType,
                                               String actor) {
        if (linkRepo.existsByDocumentSha256AndModelNameAndLinkType(sha256, modelName, linkType)) {
            return linkRepo.findByDocumentSha256(sha256).stream()
                    .filter(l -> l.getModelName().equals(modelName) && l.getLinkType() == linkType)
                    .findFirst().orElseThrow();
        }
        DocumentModelLinkEntity link =
                new DocumentModelLinkEntity(sha256, modelName, linkType, Instant.now());
        linkRepo.save(link);
        audit(sha256, AuditLogEntity.Action.LINKED_TO_MODEL, actor,
              Map.of("model", modelName, "type", linkType.name()));
        return link;
    }

    public List<DocumentModelLinkEntity> getLinksForDocument(String sha256) {
        return linkRepo.findByDocumentSha256(sha256);
    }

    public List<IngestedFileEntity> getDocumentsByModel(String modelName) {
        List<String> sha256s = linkRepo.findByModelName(modelName)
                .stream().map(DocumentModelLinkEntity::getDocumentSha256).distinct().toList();
        if (sha256s.isEmpty()) return List.of();
        return fileRepo.findAllById(sha256s);
    }

    // ── R6 — Audit trail ─────────────────────────────────────────────────────

    public record DeletionLogEntry(
            Long id,
            String sha256,
            String fileName,
            String actor,
            String collection,
            Instant timestamp,
            String details
    ) {}

    public List<AuditLogEntity> getAuditTrail(String sha256) {
        return auditRepo.findByDocumentSha256OrderByTimestampDesc(sha256);
    }

    /** Journal des suppressions (L1-3), paginé côté serveur du plus récent au plus ancien. */
    public Page<DeletionLogEntry> findDeletions(String q, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(100, size));
        PageRequest pageable = PageRequest.of(safePage, safeSize);
        Page<AuditLogEntity> rows;
        if (q != null && !q.isBlank()) {
            String escaped = q.trim().toLowerCase()
                    .replace("\\", "\\\\")
                    .replace("%", "\\%")
                    .replace("_", "\\_");
            rows = auditRepo.searchByAction(AuditLogEntity.Action.DELETED, "%" + escaped + "%", pageable);
        } else {
            rows = auditRepo.findByActionOrderByTimestampDescIdDesc(AuditLogEntity.Action.DELETED, pageable);
        }
        return rows.map(this::toDeletionLogEntry);
    }

    private DeletionLogEntry toDeletionLogEntry(AuditLogEntity entry) {
        String fileName = null;
        String collection = null;
        if (entry.getDetails() != null && !entry.getDetails().isBlank()) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> parsed = MAPPER.readValue(entry.getDetails(), Map.class);
                Object fn = parsed.get("fileName");
                if (fn instanceof String s && !s.isBlank()) fileName = s;
                Object col = parsed.get("collection");
                if (col instanceof String s && !s.isBlank()) collection = s;
            } catch (Exception ignored) {
                // Legacy/free-text details: leave fileName & collection null
            }
        }
        return new DeletionLogEntry(
                entry.getId(),
                entry.getDocumentSha256(),
                fileName,
                entry.getActor(),
                collection,
                entry.getTimestamp(),
                entry.getDetails() != null ? entry.getDetails() : "");
    }

    /** Enregistre une entrée d'audit (appelé en interne et par IngestionService). */
    public void audit(String sha256, AuditLogEntity.Action action,
                      String actor, Map<String, String> details) {
        String detailsJson = null;
        if (details != null && !details.isEmpty()) {
            try { detailsJson = MAPPER.writeValueAsString(details); }
            catch (Exception ignored) { detailsJson = details.toString(); }
        }
        auditRepo.save(new AuditLogEntity(sha256, action,
                actor != null ? actor : "system", Instant.now(), detailsJson));
    }

    // ── R7 — Score de qualité ─────────────────────────────────────────────────

    /**
     * Score de qualité 0.0–1.0.
     * Heuristique : chunks créés (poids 70 %), bonus format enrichi (jusqu'à 0.2),
     * bonus de présence (0.1). Le maximum atteignable est bien 1.0 (l'ancienne pondération
     * {@code formatBonus × 0.3} plafonnait le score réel à 0.86 : un seuil
     * d'auto-qualification ≥ 0.9 ne qualifiait jamais rien, silencieusement).
     *
     * @param chunksCreated nombre de chunks produits
     * @param format        extension du fichier (PDF, DOCX, etc.)
     */
    public static double computeQualityScore(int chunksCreated, String format) {
        if (chunksCreated <= 0) {
            return 0.0;
        }
        double chunkScore = Math.min(1.0, chunksCreated / 20.0); // 20 chunks = score max
        double formatBonus = switch (format != null ? format.toUpperCase() : "") {
            case "PDF"  -> 0.2;
            case "DOCX" -> 0.15;
            case "HTML" -> 0.1;
            case "JSON" -> 0.1;
            case "XML" -> 0.1;
            default     -> 0.0;
        };
        // Arrondi à 4 décimales : évite que les erreurs binaires (0.7+0.2+0.1 = 0.999…)
        // empêchent d'atteindre exactement le maximum ou un seuil configuré.
        double score = Math.min(1.0, chunkScore * 0.7 + formatBonus + 0.1);
        return Math.round(score * 10_000.0) / 10_000.0;
    }

    // ── Amélioration 2 — Filtrage combiné + pagination ───────────────────────

    public Page<IngestedFileEntity> findFiltered(GedDocumentFilter f) {
        Specification<IngestedFileEntity> spec = Specification.where((root, query, cb) -> cb.conjunction());

        if (f.lifecycle() != null) {
            spec = spec.and((root, q, cb) ->
                    cb.equal(root.get("lifecycle"), f.lifecycle()));
        }
        if (f.collection() != null && !f.collection().isBlank()) {
            spec = spec.and((root, q, cb) ->
                    cb.equal(root.get("collectionName"), f.collection()));
        }
        if (f.minQuality() != null) {
            spec = spec.and((root, q, cb) ->
                    cb.greaterThanOrEqualTo(root.get("qualityScore"), f.minQuality()));
        }
        if (f.from() != null) {
            spec = spec.and((root, q, cb) ->
                    cb.greaterThanOrEqualTo(root.get("ingestedAt"), f.from()));
        }
        if (f.to() != null) {
            spec = spec.and((root, q, cb) ->
                    cb.lessThanOrEqualTo(root.get("ingestedAt"), f.to()));
        }
        // Tag : recherche dans le JSON sérialisé (LIKE '%"tag"%'), jokers SQL échappés
        // (un tag contenant % ou _ filtrait trop large).
        if (f.tag() != null && !f.tag().isBlank()) {
            spec = spec.and((root, q, cb) ->
                    cb.like(root.get("tags"), jsonListPattern(f.tag()), '\\'));
        }
        // Catégorie (R8) : même stratégie que les tags sur la colonne categories —
        // c'est ce filtre qui permet de composer un corpus d'entraînement par thème.
        if (f.category() != null && !f.category().isBlank()) {
            spec = spec.and((root, q, cb) ->
                    cb.like(root.get("categories"), jsonListPattern(f.category()), '\\'));
        }
        // Tri « classifiés / non classifiés » : la file d'attente de la classification.
        if (f.classified() != null) {
            spec = spec.and((root, q, cb) -> f.classified()
                    ? cb.isNotNull(root.get("classifiedAt"))
                    : cb.isNull(root.get("classifiedAt")));
        }
        // Recherche par nom de fichier (insensible à la casse) — côté serveur pour couvrir
        // l'ensemble du corpus, pas seulement la page chargée par l'UI.
        if (f.q() != null && !f.q().isBlank()) {
            String like = "%" + f.q().toLowerCase().replace("%", "\\%").replace("_", "\\_") + "%";
            spec = spec.and((root, query, cb) ->
                    cb.like(cb.lower(root.get("fileName")), like, '\\'));
        }

        PageRequest page = PageRequest.of(f.page(), f.size(),
                Sort.by(Sort.Direction.DESC, "ingestedAt"));
        return fileRepo.findAll(spec, page);
    }

    // ── Amélioration 3 — Suppression synchronisée ChromaDB + GED ────────────

    /** Conserve un tombstone SQL jusqu'au nettoyage confirmé, puis retire la fiche GED. */
    public Map<String, Object> deleteDocument(String sha256, String actor) {
        try (DocumentLock ignored = lockDocument(sha256)) {
            // Le tombstone commit AVANT l'I/O : une panne ou un redémarrage reste relançable.
            IngestedFileEntity doc = (self != null ? self : this).requestDeletion(sha256, actor);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("sha256", sha256);
            result.put("fileName", doc.getFileName());
            result.put("actor", doc.getDeletionActor());
            result.put("chunksDeleted", 0);
            try {
                Path root = archiveRoot.toAbsolutePath().normalize();
                Path documentDir = root.resolve(doc.getSha256()).normalize();
                if (!documentDir.startsWith(root) || documentDir.equals(root)) {
                    throw new IllegalArgumentException("Identité documentaire invalide pour le répertoire d'archives");
                }
                result.put("chunksDeleted", purgeDocumentIndexes(doc));
                Files.deleteIfExists(documentDir.resolve("manifest.json"));
                (self != null ? self : this).deleteDocumentDb(sha256);
                result.put("deletionPending", false);
                result.put("status", "DELETED");
            } catch (Exception e) {
                log.warn("Suppression {} en attente, reprise planifiée : {}", sha256, e.getMessage());
                result.put("deletionPending", true);
                result.put("status", "DELETION_PENDING");
                result.put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            }
            return result;
        }
    }

    @Transactional
    public IngestedFileEntity requestDeletion(String sha256, String actor) {
        IngestedFileEntity doc = requireDoc(sha256);
        if (!doc.isDeletionPending()) {
            doc.setDeletionPending(true);
            doc.setDeletionActor(actor != null ? actor : "api");
            fileRepo.saveAndFlush(doc);
        }
        return doc;
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60_000, initialDelay = 10_000)
    public void retryPendingDeletions() {
        for (IngestedFileEntity doc : fileRepo.findByDeletionPendingTrue()) {
            try { deleteDocument(doc.getSha256(), doc.getDeletionActor()); }
            catch (Exception e) { log.warn("Reprise suppression {} échouée : {}", doc.getSha256(), e.getMessage()); }
        }
    }

    /** Nettoyage commun suppression/remplacement ; aucun repli aveugle sur le nom. */
    public int purgeDocumentIndexes(IngestedFileEntity doc) {
        String collection = doc.getCollectionName();
        if (collection == null || collection.isBlank()) {
            throw new IllegalStateException("Collection du document inconnue : nettoyage non confirmé");
        }
        String collectionId = chromaDbClient.getOrCreateCollection(collection);
        int removed = chromaDbClient.deleteByMetadata(collectionId, "sha256", doc.getSha256());
        ftsService.removeByDocument(doc.getSha256(), collection);
        if (doc.getFileName() != null) {
            List<String> legacyIds = chromaDbClient.getLegacyChunkIdsBySource(collectionId, doc.getFileName());
            boolean unambiguous = fileRepo.findByFileNameAndCollectionName(doc.getFileName(), collection)
                    .stream().noneMatch(other -> !other.getSha256().equals(doc.getSha256())
                            && !other.isDeletionPending());
            if (!legacyIds.isEmpty() && !unambiguous) {
                throw new IllegalStateException("Chunks historiques homonymes sans identité : nettoyage ambigu");
            }
            if (unambiguous) {
                chromaDbClient.deleteChunksByIds(collectionId, legacyIds);
                ftsService.removeLegacyBySource(doc.getFileName(), collection);
                removed += legacyIds.size();
            }
        }
        return removed;
    }

    /**
     * Suppression par nom de source ({@code sourceFile}) — chemin historique de
     * {@code DELETE /api/documents/&#123;sourceFile&#125;}. Ce chemin purgeait les index en laissant la
     * ligne GED : la dédup SHA-256 bloquait ensuite toute ré-ingestion d'un document devenu
     * invisible du RAG. Désormais : chaque document GED portant ce nom est supprimé
     * intégralement (DB + index) ; s'il n'existe pas en GED (chunks historiques, collection
     * secondaire), on retombe sur la purge d'index seule.
     */
    public Map<String, Object> deleteBySourceFile(String sourceFile, String collection, String actor) {
        List<IngestedFileEntity> docs = fileRepo.findByFileNameAndCollectionName(sourceFile, collection);
        int chunksDeleted = 0;
        int pending = 0;
        if (!docs.isEmpty()) {
            for (IngestedFileEntity doc : docs) {
                Map<String, Object> result = deleteDocument(doc.getSha256(), actor);
                chunksDeleted += (int) result.getOrDefault("chunksDeleted", 0);
                if (Boolean.TRUE.equals(result.get("deletionPending"))) pending++;
            }
        } else {
            String collectionId = chromaDbClient.getOrCreateCollection(collection);
            chunksDeleted = chromaDbClient.deleteBySource(collectionId, sourceFile);
            ftsService.removeBySource(sourceFile, collection);
        }
        return Map.of(
                "sourceFile", sourceFile,
                "collection", collection,
                "documentsDeleted", docs.size() - pending,
                "deletionPending", pending > 0,
                "documentsPending", pending,
                "chunksDeleted", chunksDeleted
        );
    }

    /** Métadonnées nécessaires au nettoyage externe après la suppression DB. */
    public record DeleteInfo(String collection, String fileName) {}

    /** Suppressions DB autoritatives dans une transaction dédiée (invoquée via {@link #self}). */
    @Transactional
    public DeleteInfo deleteDocumentDb(String sha256) {
        IngestedFileEntity doc = requireDoc(sha256);
        String collection = doc.getCollectionName();
        String fileName = doc.getFileName();
        String actor = doc.getDeletionActor() != null && !doc.getDeletionActor().isBlank()
                ? doc.getDeletionActor() : "api";
        // L'historique d'audit est conservé après suppression (P0-1) et purgé par
        // GedAuditRetentionService à l'échéance configurée (10 ans par défaut).
        linkRepo.deleteByDocumentSha256(sha256);
        fileRepo.delete(doc);
        Map<String, String> details = new LinkedHashMap<>();
        if (collection != null && !collection.isBlank()) {
            details.put("collection", collection);
        }
        if (auditKeepFileName && fileName != null && !fileName.isBlank()) {
            details.put("fileName", fileName);
        }
        audit(sha256, AuditLogEntity.Action.DELETED, actor, details);
        return new DeleteInfo(collection, fileName);
    }

    // ── Amélioration 5 — Statistiques GED ───────────────────────────────────

    public Map<String, Object> stats() {
        Map<String, Object> result = new LinkedHashMap<>();

        // Comptage par lifecycle
        Map<String, Long> byLifecycle = new LinkedHashMap<>();
        for (Object[] row : fileRepo.countByLifecycle()) {
            byLifecycle.put(row[0].toString(), (Long) row[1]);
        }
        long total = byLifecycle.values().stream().mapToLong(Long::longValue).sum();
        result.put("byLifecycle", byLifecycle);
        result.put("total", total);

        // Score qualité
        Double avg = fileRepo.avgQualityScore();
        result.put("avgQualityScore", avg != null ? Math.round(avg * 100.0) / 100.0 : null);

        // Distribution qualité — DB-level counts, pas de chargement en mémoire
        result.put("qualityDistribution", Map.of(
                "0.00-0.25", nullToZero(fileRepo.countQualityQ0()),
                "0.25-0.50", nullToZero(fileRepo.countQualityQ1()),
                "0.50-0.75", nullToZero(fileRepo.countQualityQ2()),
                "0.75-1.00", nullToZero(fileRepo.countQualityQ3())
        ));

        // Top 10 tags — reparse coûteux mis en cache avec un TTL court.
        result.put("topTags", topTags());

        // R8 — couverture et répartition de la classification automatique. C'est la lecture
        // utile pour composer un corpus d'entraînement : quelle proportion du fonds est
        // étiquetée, et quels thèmes y sont sur- ou sous-représentés.
        long classified = fileRepo.countClassified();
        Map<String, Object> classification = new LinkedHashMap<>();
        classification.put("classified", classified);
        classification.put("unclassified", Math.max(0, total - classified));
        classification.put("coverage", total > 0 ? Math.round((double) classified / total * 100.0) / 100.0 : 0.0);
        classification.put("topCategories", topCategories());
        result.put("classification", classification);

        // Total chunks
        Long totalChunks = fileRepo.sumChunks();
        result.put("totalChunks", totalChunks != null ? totalChunks : 0L);

        return result;
    }

    /**
     * Calcule le top 10 des tags (seule la colonne tags est chargée), mis en cache
     * {@value #TOP_TAGS_TTL_MS} ms pour éviter de reparser tout le JSON à chaque appel
     * de {@code /api/ged/stats}.
     */
    private List<Map<String, Object>> topTags() {
        long now = System.currentTimeMillis();
        if (now - topTagsCachedAt < TOP_TAGS_TTL_MS) return cachedTopTags;

        cachedTopTags = countJsonLists(fileRepo.findAllTagsJson(), "tag");
        topTagsCachedAt = now;
        return cachedTopTags;
    }

    /**
     * Top 10 des catégories attribuées par le classifieur (R8), mis en cache comme les tags.
     * Le cache est invalidé à chaque classification pour ne pas afficher une répartition
     * périmée juste après un traitement par lot.
     */
    private List<Map<String, Object>> topCategories() {
        long now = System.currentTimeMillis();
        if (now - topCategoriesCachedAt < TOP_TAGS_TTL_MS) return cachedTopCategories;

        cachedTopCategories = countJsonLists(fileRepo.findAllCategoriesJson(), "category");
        topCategoriesCachedAt = now;
        return cachedTopCategories;
    }

    /** Compte les occurrences de valeurs sur une colonne de listes JSON, top 10 décroissant. */
    private static List<Map<String, Object>> countJsonLists(List<String> jsonColumns, String key) {
        Map<String, Long> counts = new HashMap<>();
        jsonColumns.forEach(json -> {
            if (json != null && !json.isBlank()) {
                try {
                    @SuppressWarnings("unchecked")
                    List<String> values = MAPPER.readValue(json, List.class);
                    values.forEach(v -> counts.merge(v, 1L, Long::sum));
                } catch (Exception ignored) {}
            }
        });
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(10)
                .map(e -> Map.<String, Object>of(key, e.getKey(), "count", e.getValue()))
                .toList();
    }

    // ── Internal helpers ─────────────────────────────────────────────────────

    private static long nullToZero(Long v) { return v != null ? v : 0L; }

    /**
     * Motif {@code LIKE} ciblant une valeur exacte dans une liste JSON sérialisée
     * ({@code ["a","b"]}). Les jokers SQL sont échappés : sans cela une valeur contenant
     * {@code %} ou {@code _} filtrerait bien trop large.
     */
    private static String jsonListPattern(String value) {
        String escaped = value.replace("\"", "")
                .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return "%\"" + escaped + "\"%";
    }

    // ── Queries ──────────────────────────────────────────────────────────────

    public Optional<IngestedFileEntity> findById(String sha256) {
        return fileRepo.findById(sha256);
    }

    public List<IngestedFileEntity> findAll() {
        return fileRepo.findAllByOrderByIngestedAtDesc();
    }

    public List<IngestedFileEntity> findByLifecycle(IngestedFileEntity.Lifecycle lifecycle) {
        return fileRepo.findByLifecycleOrderByIngestedAtDesc(lifecycle);
    }

    // ── Internal ─────────────────────────────────────────────────────────────

    private IngestedFileEntity requireDoc(String sha256) {
        return fileRepo.findById(sha256)
                .orElseThrow(() -> new NoSuchElementException("Document introuvable : " + sha256));
    }
}


package fr.spectra.service;

import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.persistence.IngestedFileRepository;
import fr.spectra.persistence.StreamSourceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;

/**
 * SQL is the publication &amp; lifecycle pointer:
 * <ul>
 *   <li>Staged or obsolete Kafka / connector chunks ({@code kafka://}, {@code source://}) are never context.</li>
 *   <li>GED documents with lifecycle {@code ARCHIVED} are excluded from RAG, datasets and benchmark drafts (P0-2 / L1-4).</li>
 * </ul>
 */
@Service
public class StreamVersionVisibility {

    private static final Logger log = LoggerFactory.getLogger(StreamVersionVisibility.class);

    private final StreamSourceRepository repository;
    private final IngestedFileRepository ingestedFiles;
    private final AtomicLong legacyAmbiguousKeptCount = new AtomicLong();

    public StreamVersionVisibility(StreamSourceRepository repository) {
        this(repository, null);
    }

    @Autowired
    public StreamVersionVisibility(StreamSourceRepository repository,
                                   @Autowired(required = false) IngestedFileRepository ingestedFiles) {
        this.repository = repository;
        this.ingestedFiles = ingestedFiles;
    }

    /** Number of legacy chunks (without sha256) kept because homonymous GED entries had mixed lifecycles. */
    public long getLegacyAmbiguousKeptCount() {
        return legacyAmbiguousKeptCount.get();
    }

    public boolean accepts(String sha256, String sourceFile) {
        return snapshot().test(sha256, sourceFile);
    }

    public boolean accepts(String sha256, String sourceFile, String collectionName) {
        return snapshot(collectionName).test(sha256, sourceFile);
    }

    /** Freeze publication pointers and GED archived identities for one retrieval request. */
    public BiPredicate<String, String> snapshot() {
        return snapshot(null);
    }

    /**
     * Freeze publication pointers and GED archived identities for one retrieval request in a collection.
     * Executes a single lightweight SQL query for archived SHA-256s per snapshot (never 1 query per chunk).
     */
    public BiPredicate<String, String> snapshot(String collectionName) {
        Map<String, Optional<Publication>> publications = new HashMap<>();
        Set<String> archivedShas = loadArchivedShas(collectionName);
        Map<String, Boolean> legacySourceAllowed = new HashMap<>();

        return (sha256, sourceFile) -> {
            if (sourceFile != null && (sourceFile.startsWith("kafka://") || sourceFile.startsWith("source://"))) {
                Optional<Publication> pointer = publications.computeIfAbsent(sourceFile, key ->
                        repository.findById(key).map(source -> new Publication(
                                source.getContentHash(), source.isVersionedPublication())));
                return pointer.filter(publication -> publication.hash() != null)
                        .map(publication -> (sha256 == null && !publication.versioned())
                                || publication.hash().equals(sha256)).orElse(false);
            }
            if (ingestedFiles == null) {
                return true;
            }
            if (sha256 != null && !sha256.isBlank()) {
                return !archivedShas.contains(sha256);
            }
            // Legacy chunk without sha256: exclude only if ALL GED entries of the same name in the collection are ARCHIVED.
            if (sourceFile != null && !sourceFile.isBlank()) {
                return legacySourceAllowed.computeIfAbsent(sourceFile, name -> isLegacySourceVisible(name, collectionName));
            }
            return true;
        };
    }

    private Set<String> loadArchivedShas(String collectionName) {
        if (ingestedFiles == null) {
            return Set.of();
        }
        Set<String> shas = (collectionName != null && !collectionName.isBlank())
                ? ingestedFiles.findSha256ByLifecycleAndCollectionName(IngestedFileEntity.Lifecycle.ARCHIVED, collectionName)
                : ingestedFiles.findSha256ByLifecycle(IngestedFileEntity.Lifecycle.ARCHIVED);
        return shas != null ? shas : Set.of();
    }

    private boolean isLegacySourceVisible(String sourceFile, String collectionName) {
        List<IngestedFileEntity.Lifecycle> lifecycles = (collectionName != null && !collectionName.isBlank())
                ? ingestedFiles.findLifecyclesByFileNameAndCollectionName(sourceFile, collectionName)
                : ingestedFiles.findLifecyclesByFileName(sourceFile);
        if (lifecycles == null || lifecycles.isEmpty()) {
            return true;
        }
        boolean anyArchived = false;
        boolean anyActive = false;
        for (IngestedFileEntity.Lifecycle lc : lifecycles) {
            if (lc == IngestedFileEntity.Lifecycle.ARCHIVED) {
                anyArchived = true;
            } else {
                anyActive = true;
            }
        }
        if (anyArchived && !anyActive) {
            return false;
        }
        if (anyArchived && anyActive) {
            long count = legacyAmbiguousKeptCount.incrementAndGet();
            log.debug("Legacy chunk without sha256 kept due to mixed lifecycles (collection={}, count={})",
                    collectionName, count);
        }
        return true;
    }

    private record Publication(String hash, boolean versioned) {}
}

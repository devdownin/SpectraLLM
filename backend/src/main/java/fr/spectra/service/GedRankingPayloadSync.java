package fr.spectra.service;

import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.persistence.IngestedFileRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Aligne le payload Qdrant sur les signaux de classement de la GED, qui fait foi.
 *
 * <p>Au démarrage avec la formule activée : les signaux saisis avant l'activation, ou pendant une
 * indisponibilité de Qdrant, n'y figurent pas. Ensuite, seulement si une synchronisation a échoué.
 * Les documents de mêmes signaux sont écrits ensemble, donc en quelques appels.</p>
 */
@Service
public class GedRankingPayloadSync {

    private static final Logger log = LoggerFactory.getLogger(GedRankingPayloadSync.class);

    private record Target(String collection, QdrantStore.RankingSignals signals) {}

    private final IngestedFileRepository documents;
    private final ChromaDbClient vectorStore;
    private final AtomicLong changes = new AtomicLong();
    private volatile boolean pending;

    public GedRankingPayloadSync(IngestedFileRepository documents, ChromaDbClient vectorStore) {
        this.documents = documents;
        this.vectorStore = vectorStore;
    }

    void signalsChanged() {
        changes.incrementAndGet();
    }

    void requestResync() {
        pending = true;
    }

    boolean isPending() {
        return pending;
    }

    @EventListener(ApplicationReadyEvent.class)
    void onReady() {
        if (!vectorStore.qdrantFormulaRankingEnabled()) return;
        pending = true;
        CompletableFuture.runAsync(this::retryPending);
    }

    @Scheduled(initialDelay = 300_000, fixedDelay = 300_000)
    synchronized void retryPending() {
        // Formule désactivée : rien ne lit ces signaux, l'alignement se fera au démarrage qui l'activera.
        if (!pending || !vectorStore.qdrantFormulaRankingEnabled()) return;
        pending = false;
        try {
            resync();
        } catch (RuntimeException e) {
            pending = true;
            log.warn("Alignement des signaux GED dans Qdrant incomplet, nouvel essai dans 5 min : {}", e.getMessage());
        }
    }

    private void resync() {
        long before = changes.get();
        Map<Target, List<String>> groups = new LinkedHashMap<>();
        for (IngestedFileRepository.RankingRow row : documents.findRankingRows()) {
            IngestedFileEntity.ApprovalStatus approval = row.getApprovalStatus();
            var signals = QdrantStore.RankingSignals.of(row.getCurrentVersion(),
                    approval != null ? approval.name() : null, row.getEffectiveDate());
            groups.computeIfAbsent(new Target(row.getCollectionName(), signals), k -> new ArrayList<>())
                    .add(row.getSha256());
        }
        int aligned = 0;
        for (Map.Entry<Target, List<String>> group : groups.entrySet()) {
            try {
                vectorStore.syncRankingPayload(group.getKey().collection(), group.getValue(), group.getKey().signals());
                aligned += group.getValue().size();
            } catch (WebClientResponseException.NotFound e) {
                log.debug("Collection '{}' absente de Qdrant : rien à aligner", group.getKey().collection());
            }
        }
        // Une saisie pendant la passe a pu être recouverte par les valeurs lues au début : on recommence.
        if (changes.get() != before) pending = true;
        log.info("Signaux GED alignés dans Qdrant : {} document(s), {} groupe(s)", aligned, groups.size());
    }
}

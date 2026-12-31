package fr.spectra.sources;

import fr.spectra.service.IngestionService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ArgosFreshnessTest {

    @Test
    void aggregatesIndexedArgosDocumentsByComponentAndPicksLatestCommitSha() {
        SourceInstanceRepository sources = mock(SourceInstanceRepository.class);
        SourceDocumentRepository docs = mock(SourceDocumentRepository.class);
        SourceRunRepository runs = mock(SourceRunRepository.class);
        SourceIndexJobRepository jobs = mock(SourceIndexJobRepository.class);
        IngestionService ingestion = mock(IngestionService.class);
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);

        SourceSyncService service = new SourceSyncService(
                sources, docs, runs, jobs, ingestion, new SimpleMeterRegistry(), tx, List.of(), 1);
        SourceController controller = new SourceController(service);

        SourceInstance arch = new SourceInstance();
        arch.id = "src-arch";
        arch.collection = "argos_architecture";
        SourceInstance feedback = new SourceInstance();
        feedback.id = "src-feedback";
        feedback.collection = "argos_architecture";
        SourceInstance other = new SourceInstance();
        other.id = "src-other";
        other.collection = "other_collection";

        when(sources.findAllByOrderByNameAsc()).thenReturn(List.of(arch, feedback, other));

        Instant t1 = Instant.parse("2026-12-27T10:00:00Z");
        Instant t2 = Instant.parse("2026-12-27T12:00:00Z");
        Instant t3 = Instant.parse("2026-12-27T14:00:00Z");

        SourceDocument oldDat = doc("d1", "src-arch", "order-service", "DAT", "oldsha1", t1);
        SourceDocument newDex = doc("d2", "src-arch", "order-service", "DEX", "newsha2", t2);
        SourceDocument prImpact = doc("d3", "src-arch", "order-service", "PR_IMPACT", "newsha2", t2);
        SourceDocument postmortem = doc("d4", "src-feedback", "order-service", "POSTMORTEM", null, t3);
        SourceDocument unscopedRunbook = doc("d5", "src-feedback", null, "RUNBOOK", null, t3);

        when(docs.findBySourceIdInAndIndexedAtIsNotNull(List.of("src-arch", "src-feedback")))
                .thenReturn(List.of(oldDat, newDex, prImpact, postmortem, unscopedRunbook));

        List<SourceModels.ArgosComponentFreshness> freshness = controller.argosFreshness("argos_architecture");

        assertThat(freshness).hasSize(1);
        SourceModels.ArgosComponentFreshness order = freshness.getFirst();
        assertThat(order.componentId()).isEqualTo("order-service");
        assertThat(order.collection()).isEqualTo("argos_architecture");
        assertThat(order.latestCommitSha()).isEqualTo("newsha2");
        assertThat(order.docTypes()).containsExactly("DAT", "DEX", "POSTMORTEM", "PR_IMPACT");
        assertThat(order.documentCount()).isEqualTo(4);
        assertThat(order.latestIndexedAt()).isEqualTo(t3);

        assertThat(controller.argosFreshness("nonexistent")).isEmpty();
    }

    private static SourceDocument doc(String id, String sourceId, String componentId, String docType,
                                      String commitSha, Instant indexedAt) {
        SourceDocument d = new SourceDocument();
        d.id = id;
        d.sourceId = sourceId;
        d.argosComponentId = componentId;
        d.argosDocType = docType;
        d.argosCommitSha = commitSha;
        d.indexedAt = indexedAt;
        return d;
    }
}

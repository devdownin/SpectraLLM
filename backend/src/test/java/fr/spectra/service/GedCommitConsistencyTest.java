package fr.spectra.service;

import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.persistence.IngestedFileRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Effets de bord d'une transaction GED sur le cache RAG et sur Qdrant, avec une vraie base H2. */
@SpringBootTest
class GedCommitConsistencyTest {

    private static final String COLLECTION = "commit_docs";

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:ged_commit_test;DB_CLOSE_DELAY=-1");
        registry.add("spectra.startup.auto-install-models", () -> "false");
        registry.add("spectra.reranker.enabled", () -> "false");
        registry.add("spectra.ged.archive-dir", () -> tempDir.toString());
    }

    @MockitoBean private ChromaDbClient chroma;
    @Autowired private GedService ged;
    @Autowired private GedRankingService ranking;
    @Autowired private IngestedFileRepository documents;
    @Autowired private StreamVersionVisibility visibility;
    @Autowired private RagQueryCache cache;
    @Autowired private PlatformTransactionManager transactions;

    @BeforeEach
    void document() {
        documents.deleteAll();
        documents.save(new IngestedFileEntity("sha-1", "doc.pdf", "PDF", Instant.now(), 1, COLLECTION, null));
        ged.transitionLifecycle("sha-1", IngestedFileEntity.Lifecycle.QUALIFIED, "test");
    }

    @Test
    void queryRunningBeforeTheCommit_cannotKeepAnArchivedDocumentInCache() {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            ged.transitionLifecycle("sha-1", IngestedFileEntity.Lifecycle.ARCHIVED, "test");
            // Requête concurrente : autre connexion, elle voit encore le document non archivé.
            CompletableFuture.runAsync(() -> {
                assertThat(visibility.accepts("sha-1", "doc.pdf", COLLECTION)).isTrue();
                cache.putRetrieval(key(), "passage du document");
                assertThat(cache.getRetrieval(key(), String.class)).isPresent();
            }).join();
        });

        assertThat(visibility.accepts("sha-1", "doc.pdf", COLLECTION)).isFalse();
        assertThat(cache.getRetrieval(key(), String.class)).isEmpty();
    }

    @Test
    void rankingSignals_reachQdrantOnlyAfterTheCommit() {
        LocalDate date = LocalDate.of(2026, 5, 1);
        var update = new GedRankingService.RankingUpdate(true, date, IngestedFileEntity.ApprovalStatus.APPROVED);

        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            ranking.update("sha-1", update, "test");
            tx.setRollbackOnly();
        });
        verify(chroma, never()).syncRankingPayload(any(), any(), any(), any(), any());

        ranking.update("sha-1", update, "test");
        verify(chroma).syncRankingPayload(COLLECTION, "sha-1", true, "APPROVED", date);

        var row = documents.findRankingRows().getFirst();
        assertThat(row.getSha256()).isEqualTo("sha-1");
        assertThat(row.getCollectionName()).isEqualTo(COLLECTION);
        assertThat(row.getCurrentVersion()).isTrue();
        assertThat(row.getApprovalStatus()).isEqualTo(IngestedFileEntity.ApprovalStatus.APPROVED);
        assertThat(row.getEffectiveDate()).isEqualTo(date);
    }


    private RagQueryCache.RetrievalKey key() {
        return RagQueryCache.retrievalKey(COLLECTION, cache.currentGeneration(COLLECTION), "question", 5,
                true, false, 1f, null);
    }
}

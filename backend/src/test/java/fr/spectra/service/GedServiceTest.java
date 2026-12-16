package fr.spectra.service;

import fr.spectra.persistence.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Tests unitaires de GedService — cycle de vie, tags, liens modèle, audit trail,
 * score qualité, archivage manifest.
 * Tous les dépôts sont mockés sauf le répertoire d'archive (TempDir).
 */
class GedServiceTest {

    @TempDir
    Path tempArchive;

    private IngestedFileRepository    fileRepo;
    private DocumentModelLinkRepository linkRepo;
    private AuditLogRepository         auditRepo;
    private GedService                 ged;

    @BeforeEach
    void setUp() {
        fileRepo  = mock(IngestedFileRepository.class);
        linkRepo  = mock(DocumentModelLinkRepository.class);
        auditRepo = mock(AuditLogRepository.class);
        ged = new GedService(fileRepo, linkRepo, auditRepo,
                mock(ChromaDbClient.class), mock(FtsService.class),
                tempArchive.toString());
        // findAll stub par défaut (pour stats)
        when(fileRepo.findAllByOrderByIngestedAtDesc()).thenReturn(List.of());
        when(fileRepo.countByLifecycle()).thenReturn(List.of());
        when(fileRepo.avgQualityScore()).thenReturn(null);
        when(fileRepo.sumChunks()).thenReturn(null);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // R2 — Cycle de vie
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    void transitionLifecycle_changesLifecycleField() {
        IngestedFileEntity doc = entity("abc123");
        when(fileRepo.findById("abc123")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        IngestedFileEntity updated = ged.transitionLifecycle("abc123",
                IngestedFileEntity.Lifecycle.QUALIFIED, "user");

        assertThat(updated.getLifecycle()).isEqualTo(IngestedFileEntity.Lifecycle.QUALIFIED);
    }

    @Test
    void transitionLifecycle_toArchived_setsArchivedAt() {
        IngestedFileEntity doc = entity("arch-date");
        when(fileRepo.findById("arch-date")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ged.transitionLifecycle("arch-date", IngestedFileEntity.Lifecycle.ARCHIVED, "user");
        assertThat(doc.getArchivedAt()).isNotNull();

        // Le retour en INGESTED efface la date d'archivage (base de la purge de rétention).
        ged.transitionLifecycle("arch-date", IngestedFileEntity.Lifecycle.INGESTED, "user");
        assertThat(doc.getArchivedAt()).isNull();
    }

    @Test
    void transitionLifecycle_savesDocument() {
        IngestedFileEntity doc = entity("abc123");
        when(fileRepo.findById("abc123")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ged.transitionLifecycle("abc123", IngestedFileEntity.Lifecycle.QUALIFIED, "user");

        verify(fileRepo).save(doc);
    }

    @Test
    void transitionLifecycle_writesAuditEntry() {
        IngestedFileEntity doc = entity("abc123");
        when(fileRepo.findById("abc123")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ged.transitionLifecycle("abc123", IngestedFileEntity.Lifecycle.QUALIFIED, "system");

        verify(auditRepo).save(argThat(a -> a.getAction() == AuditLogEntity.Action.LIFECYCLE_CHANGED
                && "abc123".equals(a.getDocumentSha256())));
    }

    @Test
    void transitionLifecycle_toArchived_writesManifest() {
        IngestedFileEntity doc = entity("deadbeef");
        when(fileRepo.findById("deadbeef")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(linkRepo.findByDocumentSha256("deadbeef")).thenReturn(List.of());

        ged.transitionLifecycle("deadbeef", IngestedFileEntity.Lifecycle.ARCHIVED, "system");

        Path manifest = tempArchive.resolve("deadbeef").resolve("manifest.json");
        assertThat(manifest).exists();
    }

    @Test
    void transitionLifecycle_unknownSha256_throwsNoSuchElement() {
        when(fileRepo.findById("unknown")).thenReturn(Optional.empty());

        assertThatThrownBy(() ->
                ged.transitionLifecycle("unknown", IngestedFileEntity.Lifecycle.QUALIFIED, "u"))
                .isInstanceOf(NoSuchElementException.class);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // R3 — Manifest JSON
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    void writeManifest_createsManifestFile() {
        IngestedFileEntity doc = entity("cafe1234");
        when(linkRepo.findByDocumentSha256("cafe1234")).thenReturn(List.of());

        ged.writeManifest(doc);

        Path manifest = tempArchive.resolve("cafe1234").resolve("manifest.json");
        assertThat(manifest).exists();
        assertThat(manifest.toFile().length()).isGreaterThan(0L);
    }

    @Test
    void writeManifest_containsExpectedFields() throws Exception {
        IngestedFileEntity doc = entity("f00dba5e");
        doc.setTags(List.of("kafka", "xml"));
        when(linkRepo.findByDocumentSha256("f00dba5e")).thenReturn(List.of());

        ged.writeManifest(doc);

        String content = java.nio.file.Files.readString(
                tempArchive.resolve("f00dba5e").resolve("manifest.json"));
        assertThat(content).contains("\"sha256\"");
        assertThat(content).contains("\"fileName\"");
        assertThat(content).contains("\"lifecycle\"");
        assertThat(content).contains("\"kafka\"");
        assertThat(content).contains("\"xml\"");
    }

    // ─────────────────────────────────────────────────────────────────────────
    // R4 — Versioning
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    void incrementVersion_bumpsVersionAndResetsLifecycle() {
        IngestedFileEntity doc = entity("ver1");
        doc.setLifecycle(IngestedFileEntity.Lifecycle.TRAINED);
        when(fileRepo.findById("ver1")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        IngestedFileEntity updated = ged.incrementVersion("ver1", "system");

        assertThat(updated.getVersion()).isEqualTo(2);
        assertThat(updated.getLifecycle()).isEqualTo(IngestedFileEntity.Lifecycle.INGESTED);
    }

    @Test
    void incrementVersion_writesReIngestedAudit() {
        IngestedFileEntity doc = entity("ver2");
        when(fileRepo.findById("ver2")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ged.incrementVersion("ver2", "system");

        verify(auditRepo).save(argThat(a -> a.getAction() == AuditLogEntity.Action.RE_INGESTED));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // R5 — Tags
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    void addTags_mergesWithoutDuplicates() {
        IngestedFileEntity doc = entity("tag1");
        doc.setTags(new java.util.ArrayList<>(List.of("kafka")));
        when(fileRepo.findById("tag1")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        IngestedFileEntity updated = ged.addTags("tag1", List.of("kafka", "xml"), "user");

        assertThat(updated.getTags()).containsExactlyInAnyOrder("kafka", "xml");
    }

    @Test
    void addTags_trimsBlanks() {
        IngestedFileEntity doc = entity("tag2");
        when(fileRepo.findById("tag2")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        IngestedFileEntity updated = ged.addTags("tag2", List.of("  pdf  ", " json "), "user");

        assertThat(updated.getTags()).containsExactlyInAnyOrder("pdf", "json");
    }

    @Test
    void addTags_writesAuditEntry() {
        IngestedFileEntity doc = entity("tag3");
        when(fileRepo.findById("tag3")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ged.addTags("tag3", List.of("test"), "user");

        verify(auditRepo).save(argThat(a -> a.getAction() == AuditLogEntity.Action.TAGGED));
    }

    @Test
    void removeTags_removesOnlySpecifiedTags() {
        IngestedFileEntity doc = entity("tag4");
        doc.setTags(new java.util.ArrayList<>(List.of("kafka", "xml", "pdf")));
        when(fileRepo.findById("tag4")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        IngestedFileEntity updated = ged.removeTags("tag4", List.of("xml"), "user");

        assertThat(updated.getTags()).containsExactlyInAnyOrder("kafka", "pdf");
    }

    @Test
    void removeTags_writesUntaggedAudit() {
        IngestedFileEntity doc = entity("tag5");
        doc.setTags(new java.util.ArrayList<>(List.of("kafka")));
        when(fileRepo.findById("tag5")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ged.removeTags("tag5", List.of("kafka"), "user");

        verify(auditRepo).save(argThat(a -> a.getAction() == AuditLogEntity.Action.UNTAGGED));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // R1 — Liens document ↔ modèle
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    void linkToModel_createsNewLink() {
        when(linkRepo.existsByDocumentSha256AndModelNameAndLinkType(
                "sha1", "phi-mini", DocumentModelLinkEntity.LinkType.TRAINED_ON)).thenReturn(false);
        when(linkRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        DocumentModelLinkEntity link = ged.linkToModel(
                "sha1", "phi-mini", DocumentModelLinkEntity.LinkType.TRAINED_ON, "system");

        assertThat(link.getModelName()).isEqualTo("phi-mini");
        assertThat(link.getLinkType()).isEqualTo(DocumentModelLinkEntity.LinkType.TRAINED_ON);
        verify(linkRepo).save(any());
    }

    @Test
    void linkToModel_idempotent_doesNotCreateDuplicate() {
        DocumentModelLinkEntity existing = new DocumentModelLinkEntity(
                "sha1", "phi-mini", DocumentModelLinkEntity.LinkType.TRAINED_ON, Instant.now());
        when(linkRepo.existsByDocumentSha256AndModelNameAndLinkType(
                "sha1", "phi-mini", DocumentModelLinkEntity.LinkType.TRAINED_ON)).thenReturn(true);
        when(linkRepo.findByDocumentSha256("sha1")).thenReturn(List.of(existing));

        ged.linkToModel("sha1", "phi-mini", DocumentModelLinkEntity.LinkType.TRAINED_ON, "system");

        verify(linkRepo, never()).save(any());
    }

    @Test
    void linkToModel_writesAuditEntry() {
        when(linkRepo.existsByDocumentSha256AndModelNameAndLinkType(any(), any(), any()))
                .thenReturn(false);
        when(linkRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ged.linkToModel("sha1", "phi-mini", DocumentModelLinkEntity.LinkType.EVALUATED_ON, "system");

        verify(auditRepo).save(argThat(a -> a.getAction() == AuditLogEntity.Action.LINKED_TO_MODEL));
    }

    @Test
    void getDocumentsByModel_returnsOnlyMatchingDocs() {
        DocumentModelLinkEntity link = new DocumentModelLinkEntity(
                "sha-match", "phi-mini", DocumentModelLinkEntity.LinkType.TRAINED_ON, Instant.now());
        when(linkRepo.findByModelName("phi-mini")).thenReturn(List.of(link));
        when(fileRepo.findAllById(List.of("sha-match"))).thenReturn(List.of(entity("sha-match")));

        List<IngestedFileEntity> docs = ged.getDocumentsByModel("phi-mini");

        assertThat(docs).hasSize(1);
        assertThat(docs.get(0).getSha256()).isEqualTo("sha-match");
    }

    // ─────────────────────────────────────────────────────────────────────────
    // R6 — Audit trail
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    void audit_savesEntryWithCorrectFields() {
        ged.audit("sha1", AuditLogEntity.Action.INGESTED, "system",
                Map.of("chunks", "5", "quality", "0.75"));

        verify(auditRepo).save(argThat(a ->
                a.getDocumentSha256().equals("sha1") &&
                a.getAction() == AuditLogEntity.Action.INGESTED &&
                "system".equals(a.getActor()) &&
                a.getDetails() != null && a.getDetails().contains("chunks")));
    }

    @Test
    void audit_nullActor_defaultsToSystem() {
        ged.audit("sha1", AuditLogEntity.Action.TAGGED, null, null);

        verify(auditRepo).save(argThat(a -> "system".equals(a.getActor())));
    }

    @Test
    void getAuditTrail_delegatesToRepository() {
        AuditLogEntity entry = new AuditLogEntity(
                "sha1", AuditLogEntity.Action.INGESTED, "system", Instant.now(), null);
        when(auditRepo.findByDocumentSha256OrderByTimestampDesc("sha1"))
                .thenReturn(List.of(entry));

        List<AuditLogEntity> trail = ged.getAuditTrail("sha1");

        assertThat(trail).hasSize(1);
        assertThat(trail.get(0).getAction()).isEqualTo(AuditLogEntity.Action.INGESTED);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // R7 — Score de qualité
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    void computeQualityScore_zeroChunks_returnsZero() {
        assertThat(GedService.computeQualityScore(0, "TXT")).isEqualTo(0.0);
    }

    @Test
    void computeQualityScore_twentyChunks_nearMax() {
        double score = GedService.computeQualityScore(20, "TXT");
        assertThat(score).isGreaterThan(0.75);
    }

    @Test
    void computeQualityScore_pdfBonus_higherThanTxt() {
        double txt = GedService.computeQualityScore(10, "TXT");
        double pdf = GedService.computeQualityScore(10, "PDF");
        assertThat(pdf).isGreaterThan(txt);
    }

    @Test
    void computeQualityScore_docxBonus_higherThanTxt() {
        double txt  = GedService.computeQualityScore(10, "TXT");
        double docx = GedService.computeQualityScore(10, "DOCX");
        assertThat(docx).isGreaterThan(txt);
    }

    @Test
    void computeQualityScore_neverExceedsOne() {
        assertThat(GedService.computeQualityScore(9999, "PDF")).isLessThanOrEqualTo(1.0);
    }

    @Test
    void computeQualityScore_maxIsReachable() {
        // Régression : l'ancienne pondération plafonnait le score réel à 0.86 — un seuil
        // d'auto-qualification ≥ 0.9 ne qualifiait jamais rien, silencieusement.
        assertThat(GedService.computeQualityScore(20, "PDF")).isEqualTo(1.0);
    }

    @Test
    void computeQualityScore_zeroChunks_zeroEvenWithFormatBonus() {
        // Aucun chunk indexé = document inexploitable, quel que soit le format.
        assertThat(GedService.computeQualityScore(0, "PDF")).isEqualTo(0.0);
    }

    @Test
    void computeQualityScore_nullFormat_noException() {
        assertThat(GedService.computeQualityScore(5, null)).isGreaterThanOrEqualTo(0.0);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Queries
    // ─────────────────────────────────────────────────────────────────────────

    // ─────────────────────────────────────────────────────────────────────────
    // Amélioration 1 — Machine à états
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    void transitionLifecycle_forbiddenTransition_throwsIllegalState() {
        IngestedFileEntity doc = entity("fsm1");
        // INGESTED → TRAINED est interdit
        when(fileRepo.findById("fsm1")).thenReturn(Optional.of(doc));

        assertThatThrownBy(() ->
                ged.transitionLifecycle("fsm1", IngestedFileEntity.Lifecycle.TRAINED, "user"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Transition interdite");
    }

    @Test
    void transitionLifecycle_allowedChain_succeeds() {
        // INGESTED → QUALIFIED → TRAINED → ARCHIVED
        IngestedFileEntity doc = entity("fsm2");
        when(fileRepo.findById("fsm2")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(linkRepo.findByDocumentSha256(anyString())).thenReturn(List.of());

        ged.transitionLifecycle("fsm2", IngestedFileEntity.Lifecycle.QUALIFIED, "u");
        ged.transitionLifecycle("fsm2", IngestedFileEntity.Lifecycle.TRAINED, "u");
        ged.transitionLifecycle("fsm2", IngestedFileEntity.Lifecycle.ARCHIVED, "u");

        assertThat(doc.getLifecycle()).isEqualTo(IngestedFileEntity.Lifecycle.ARCHIVED);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Amélioration 3 — Suppression synchronisée
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    void deleteDocument_removesFromRepoAndReturnsResult() {
        IngestedFileEntity doc = entity("del1");
        doc.setCollectionName("spectra_documents");
        when(fileRepo.findById("del1")).thenReturn(Optional.of(doc));
        when(linkRepo.findByDocumentSha256("del1")).thenReturn(List.of());
        when(auditRepo.findByDocumentSha256OrderByTimestampDesc("del1")).thenReturn(List.of());

        Map<String, Object> result = ged.deleteDocument("del1", "api");

        verify(fileRepo).delete(doc);
        verify(auditRepo, never()).deleteByDocumentSha256(any());
        verify(auditRepo).save(argThat(a -> a.getAction() == AuditLogEntity.Action.DELETED
                && "del1".equals(a.getDocumentSha256())
                && "api".equals(a.getActor())
                && a.getDetails() != null
                && a.getDetails().contains("doc.pdf")
                && a.getDetails().contains("spectra_documents")));
        assertThat(result).containsKey("sha256");
        assertThat(result.get("sha256")).isEqualTo("del1");
    }

    @Test
    void deleteDocument_withAuditKeepFileNameDisabled_omitsFileNameInDeletedAudit() {
        GedService svc = new GedService(fileRepo, linkRepo, auditRepo,
                mock(ChromaDbClient.class), mock(FtsService.class),
                tempArchive.toString(), false);
        IngestedFileEntity doc = entity("del-no-name");
        doc.setCollectionName("spectra_documents");
        when(fileRepo.findById("del-no-name")).thenReturn(Optional.of(doc));

        svc.deleteDocument("del-no-name", "alice");

        verify(auditRepo, never()).deleteByDocumentSha256(any());
        verify(auditRepo).save(argThat(a -> a.getAction() == AuditLogEntity.Action.DELETED
                && "del-no-name".equals(a.getDocumentSha256())
                && "alice".equals(a.getActor())
                && a.getDetails() != null
                && a.getDetails().contains("spectra_documents")
                && !a.getDetails().contains("fileName")
                && !a.getDetails().contains("doc.pdf")));
    }

    @Test
    void deleteDocument_whenIndexPurgeFails_staysDeletionPendingWithoutWritingDeletedAudit() {
        ChromaDbClient chroma = mock(ChromaDbClient.class);
        when(chroma.getOrCreateCollection(any())).thenThrow(new RuntimeException("Chroma down"));
        GedService svc = new GedService(fileRepo, linkRepo, auditRepo,
                chroma, mock(FtsService.class), tempArchive.toString(), true);
        IngestedFileEntity doc = entity("del-pending");
        doc.setCollectionName("spectra_documents");
        when(fileRepo.findById("del-pending")).thenReturn(Optional.of(doc));

        Map<String, Object> result = svc.deleteDocument("del-pending", "bob");

        assertThat(result.get("deletionPending")).isEqualTo(true);
        verify(auditRepo, never()).save(argThat(a -> a.getAction() == AuditLogEntity.Action.DELETED));
    }

    @Test
    void findDeletions_parsesFileNameAndCollectionAndSupportsNullFileName() {
        var withName = new AuditLogEntity("sha-1", AuditLogEntity.Action.DELETED, "ui",
                Instant.parse("2026-12-16T10:00:00Z"),
                "{\"collection\":\"spectra_documents\",\"fileName\":\"rapport.pdf\"}");
        var withoutName = new AuditLogEntity("sha-2", AuditLogEntity.Action.DELETED, "api",
                Instant.parse("2026-12-15T10:00:00Z"),
                "{\"collection\":\"legal\"}");
        when(auditRepo.findByActionOrderByTimestampDescIdDesc(eq(AuditLogEntity.Action.DELETED), any()))
                .thenReturn(new PageImpl<>(List.of(withName, withoutName), PageRequest.of(0, 20), 2));

        var page = ged.findDeletions(null, 0, 20);

        assertThat(page.getContent()).hasSize(2);
        assertThat(page.getContent().get(0).fileName()).isEqualTo("rapport.pdf");
        assertThat(page.getContent().get(0).collection()).isEqualTo("spectra_documents");
        assertThat(page.getContent().get(1).fileName()).isNull();
        assertThat(page.getContent().get(1).collection()).isEqualTo("legal");
    }

    @Test
    void findDeletions_withQuery_escapesWildcardsAndSearchesRepo() {
        var match = new AuditLogEntity("sha-abc", AuditLogEntity.Action.DELETED, "ui",
                Instant.parse("2026-12-16T10:00:00Z"), "{\"fileName\":\"a_b%c.pdf\"}");
        when(auditRepo.searchByAction(eq(AuditLogEntity.Action.DELETED), eq("%a\\_b\\%c%"), any()))
                .thenReturn(new PageImpl<>(List.of(match), PageRequest.of(0, 20), 1));

        var page = ged.findDeletions("a_b%c", 0, 20);

        assertThat(page.getContent()).hasSize(1);
        assertThat(page.getContent().get(0).sha256()).isEqualTo("sha-abc");
    }

    @Test
    void deleteDocument_unknownDoc_throwsNoSuchElement() {
        when(fileRepo.findById("missing")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> ged.deleteDocument("missing", "api"))
                .isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void deleteDocument_purgesBySha256Identity_beforeSourceFileFallback() {
        // Deux documents homonymes ne doivent plus partager leur sort : la purge vise
        // d'abord la métadonnée sha256, et ne retombe sur sourceFile que si aucun chunk
        // ne porte l'identité (chunks historiques).
        ChromaDbClient chroma = mock(ChromaDbClient.class);
        when(chroma.getOrCreateCollection("spectra_documents")).thenReturn("col-id");
        when(chroma.deleteByMetadata("col-id", "sha256", "shaX")).thenReturn(4);
        GedService svc = new GedService(fileRepo, linkRepo, auditRepo,
                chroma, mock(FtsService.class), tempArchive.toString());

        IngestedFileEntity doc = entity("shaX");
        doc.setCollectionName("spectra_documents");
        when(fileRepo.findById("shaX")).thenReturn(Optional.of(doc));

        Map<String, Object> result = svc.deleteDocument("shaX", "api");

        assertThat(result.get("chunksDeleted")).isEqualTo(4);
        verify(chroma).deleteByMetadata("col-id", "sha256", "shaX");
        verify(chroma, never()).deleteBySource(any(), any());
    }

    @Test
    void deleteBySourceFile_documentInGed_deletesDbRowAndIndexes() {
        // Le chemin DELETE /api/documents/{sourceFile} supprimait les chunks en laissant la
        // ligne GED : la dédup SHA-256 bloquait ensuite toute ré-ingestion du document.
        ChromaDbClient chroma = mock(ChromaDbClient.class);
        when(chroma.getOrCreateCollection("spectra_documents")).thenReturn("col-id");
        GedService svc = new GedService(fileRepo, linkRepo, auditRepo,
                chroma, mock(FtsService.class), tempArchive.toString());

        IngestedFileEntity doc = entity("shaY");
        doc.setCollectionName("spectra_documents");
        when(fileRepo.findByFileNameAndCollectionName("doc.pdf", "spectra_documents")).thenReturn(List.of(doc));
        when(fileRepo.findById("shaY")).thenReturn(Optional.of(doc));

        Map<String, Object> result = svc.deleteBySourceFile("doc.pdf", "spectra_documents", "api");

        assertThat(result.get("documentsDeleted")).isEqualTo(1);
        verify(fileRepo).delete(doc); // la fiche GED part avec les chunks
    }

    @Test
    void deleteBySourceFile_unknownInGed_stillPurgesIndexes() {
        ChromaDbClient chroma = mock(ChromaDbClient.class);
        when(chroma.getOrCreateCollection("autre_collection")).thenReturn("col-2");
        when(chroma.deleteBySource("col-2", "orphelin.pdf")).thenReturn(7);
        FtsService fts = mock(FtsService.class);
        GedService svc = new GedService(fileRepo, linkRepo, auditRepo,
                chroma, fts, tempArchive.toString());

        when(fileRepo.findByFileNameAndCollectionName("orphelin.pdf", "autre_collection")).thenReturn(List.of());

        Map<String, Object> result = svc.deleteBySourceFile("orphelin.pdf", "autre_collection", "api");

        assertThat(result.get("documentsDeleted")).isEqualTo(0);
        assertThat(result.get("chunksDeleted")).isEqualTo(7);
        verify(fts).removeBySource("orphelin.pdf", "autre_collection");
        verify(fileRepo, never()).delete(any(IngestedFileEntity.class));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Amélioration 5 — Statistiques
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    void stats_returnsExpectedKeys() {
        when(fileRepo.countByLifecycle()).thenReturn(List.of(
                new Object[]{IngestedFileEntity.Lifecycle.INGESTED, 5L},
                new Object[]{IngestedFileEntity.Lifecycle.QUALIFIED, 2L}
        ));
        when(fileRepo.avgQualityScore()).thenReturn(0.72);
        when(fileRepo.sumChunks()).thenReturn(100L);
        when(fileRepo.findAllByOrderByIngestedAtDesc()).thenReturn(List.of(entity("s1")));

        Map<String, Object> stats = ged.stats();

        assertThat(stats).containsKeys("byLifecycle", "total", "avgQualityScore",
                "qualityDistribution", "topTags", "totalChunks");
    }

    @Test
    void stats_total_sumsAllLifecycles() {
        when(fileRepo.countByLifecycle()).thenReturn(List.of(
                new Object[]{IngestedFileEntity.Lifecycle.INGESTED, 3L},
                new Object[]{IngestedFileEntity.Lifecycle.TRAINED, 7L}
        ));
        when(fileRepo.findAllByOrderByIngestedAtDesc()).thenReturn(List.of());

        Map<String, Object> stats = ged.stats();

        assertThat((Long) stats.get("total")).isEqualTo(10L);
    }

    @Test
    void stats_topTags_countedCorrectly() {
        // stats() lit la colonne tags via findAllTagsJson() (JSON brut, anti-OOM)
        when(fileRepo.findAllTagsJson()).thenReturn(List.of("[\"kafka\",\"xml\"]", "[\"kafka\"]"));
        when(fileRepo.countByLifecycle()).thenReturn(List.of());

        Map<String, Object> stats = ged.stats();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> topTags = (List<Map<String, Object>>) stats.get("topTags");
        assertThat(topTags.get(0).get("tag")).isEqualTo("kafka");
        assertThat(topTags.get(0).get("count")).isEqualTo(2L);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // R8 — Classification automatique
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    void applyClassification_storesCategoriesScoresSummaryAndModel() {
        IngestedFileEntity doc = entity("abc");
        when(fileRepo.findById("abc")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        IngestedFileEntity updated = ged.applyClassification("abc",
                List.of("procedures", "securite"), "{\"procedures\":0.9}",
                "Une procédure.", "phi-4-mini", "user");

        assertThat(updated.getCategories()).containsExactly("procedures", "securite");
        assertThat(updated.getCategoryScores()).isEqualTo("{\"procedures\":0.9}");
        assertThat(updated.getClassificationSummary()).isEqualTo("Une procédure.");
        assertThat(updated.getClassifierModel()).isEqualTo("phi-4-mini");
        assertThat(updated.getClassifiedAt()).isNotNull();
        assertThat(updated.isClassified()).isTrue();
    }

    @Test
    void applyClassification_replacesPreviousCategoriesButLeavesManualTagsUntouched() {
        IngestedFileEntity doc = entity("abc");
        doc.setTags(List.of("relu-2024"));
        doc.setCategories(List.of("obsolete"));
        when(fileRepo.findById("abc")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        IngestedFileEntity updated = ged.applyClassification("abc",
                List.of("maintenance"), "{}", null, "phi-4-mini", "user");

        assertThat(updated.getCategories()).containsExactly("maintenance");
        assertThat(updated.getTags()).containsExactly("relu-2024");
    }

    @Test
    void applyClassification_writesAuditEntry() {
        IngestedFileEntity doc = entity("abc");
        when(fileRepo.findById("abc")).thenReturn(Optional.of(doc));
        when(fileRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ged.applyClassification("abc", List.of("procedures"), "{}", null, "phi-4-mini", "user");

        verify(auditRepo).save(argThat(a ->
                a.getAction() == AuditLogEntity.Action.CLASSIFIED
                && a.getDetails() != null && a.getDetails().contains("procedures")));
    }

    @Test
    void applyClassification_unknownDocument_throws() {
        when(fileRepo.findById("missing")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> ged.applyClassification("missing",
                List.of("procedures"), "{}", null, "m", "user"))
                .isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void stats_reportsClassificationCoverageAndTopCategories() {
        // Témoin de type explicite : avec un seul tableau, List.of le prendrait pour des varargs.
        when(fileRepo.countByLifecycle()).thenReturn(List.<Object[]>of(
                new Object[]{IngestedFileEntity.Lifecycle.INGESTED, 4L}));
        when(fileRepo.countClassified()).thenReturn(3L);
        when(fileRepo.findAllCategoriesJson()).thenReturn(List.of(
                "[\"procedures\",\"securite\"]", "[\"procedures\"]", "[\"procedures\"]"));

        @SuppressWarnings("unchecked")
        Map<String, Object> classification =
                (Map<String, Object>) ged.stats().get("classification");

        assertThat(classification).containsEntry("classified", 3L)
                                  .containsEntry("unclassified", 1L)
                                  .containsEntry("coverage", 0.75);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> top = (List<Map<String, Object>>) classification.get("topCategories");
        assertThat(top.get(0)).containsEntry("category", "procedures").containsEntry("count", 3L);
    }

    @Test
    void findFiltered_categoryFilter_matchesExactJsonListEntry() {
        when(fileRepo.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(PageRequest.class)))
                .thenReturn(new PageImpl<>(List.of(entity("a"))));

        ged.findFiltered(new fr.spectra.dto.GedDocumentFilter(
                null, null, null, null, null, null, null, "procedures", null, 0, 20));

        // Le filtre est bien poussé au dépôt (la traduction en SQL est couverte par l'IT JPA).
        verify(fileRepo).findAll(any(org.springframework.data.jpa.domain.Specification.class),
                any(PageRequest.class));
    }

    @Test
    void findAll_delegatesToRepository() {
        when(fileRepo.findAllByOrderByIngestedAtDesc()).thenReturn(List.of(entity("a"), entity("b")));
        assertThat(ged.findAll()).hasSize(2);
    }

    @Test
    void findByLifecycle_delegatesToRepository() {
        when(fileRepo.findByLifecycleOrderByIngestedAtDesc(IngestedFileEntity.Lifecycle.QUALIFIED))
                .thenReturn(List.of(entity("q1")));

        List<IngestedFileEntity> result = ged.findByLifecycle(IngestedFileEntity.Lifecycle.QUALIFIED);

        assertThat(result).hasSize(1);
    }

    @Test
    void findById_returnsEmpty_whenNotFound() {
        when(fileRepo.findById("missing")).thenReturn(Optional.empty());
        assertThat(ged.findById("missing")).isEmpty();
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Helpers
    // ─────────────────────────────────────────────────────────────────────────

    private static IngestedFileEntity entity(String sha256) {
        return new IngestedFileEntity(sha256, "doc.pdf", "PDF",
                Instant.now(), 5, "spectra_documents", 0.6);
    }
}


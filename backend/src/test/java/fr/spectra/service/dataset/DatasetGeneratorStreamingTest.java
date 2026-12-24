package fr.spectra.service.dataset;

import fr.spectra.model.TrainingPair;
import fr.spectra.persistence.GenerationTaskRepository;
import fr.spectra.persistence.IngestedFileRepository;
import fr.spectra.service.ChromaDbClient;
import fr.spectra.service.LlmChatClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Vérifie la génération de dataset bornée en mémoire (Vague 1 — EVOLUTIONS.md) :
 * - lecture paginée multi-pages via getVisibleDocumentMetadatasPaged + getVisibleDocumentsPaged
 * - aucun appel à getAllDocuments()
 * - gestion d'une page partiellement filtrée (rawCount == pageSize mais visible < pageSize)
 * - échantillonnage stratifié avec maxChunks > 0 et distracteurs bornés (F14)
 * - écriture atomique sft_pairs.jsonl sans résidu .tmp
 */
class DatasetGeneratorStreamingTest {

    @TempDir
    Path datasetDir;

    @Test
    void streamsMultiplePagesWithoutCallingGetAllDocumentsAndPersistsAtomically() throws Exception {
        int pageSize = DatasetGeneratorService.STREAM_PAGE_SIZE;
        ChromaDbClient chroma = mock(ChromaDbClient.class);
        when(chroma.getOrCreateCollection(anyString())).thenReturn("col-stream");

        // Page 0 (offset 0): rawCount == 500, mais seulement 2 visibles (498 archivés filtrés)
        Map<String, Object> metaPage0 = Map.of(
                "ids", List.of("id-0", "id-1"),
                "metadatas", List.of(
                        Map.of("sourceFile", "docA.pdf", "sha256", "sha-a"),
                        Map.of("sourceFile", "docB.pdf", "sha256", "sha-b")),
                "rawCount", pageSize);
        Map<String, Object> docPage0 = Map.of(
                "ids", List.of("id-0", "id-1"),
                "documents", List.of(
                        "Le péage de sortie applique le barème 2026 pour la classe 1.",
                        "La viabilité hivernale mobilise les saleuses dès 2 degrés."),
                "metadatas", metaPage0.get("metadatas"),
                "rawCount", pageSize);

        // Page 1 (offset 500): rawCount == 1 (< pageSize -> fin du corpus)
        Map<String, Object> metaPage1 = Map.of(
                "ids", List.of("id-2"),
                "metadatas", List.of(Map.of("sourceFile", "docC.pdf", "sha256", "sha-c")),
                "rawCount", 1);
        Map<String, Object> docPage1 = Map.of(
                "ids", List.of("id-2"),
                "documents", List.of("Le poste de commande central supervise les tunnels en continu."),
                "metadatas", metaPage1.get("metadatas"),
                "rawCount", 1);

        when(chroma.getVisibleDocumentMetadatasPaged("col-stream", pageSize, 0)).thenReturn(metaPage0);
        when(chroma.getVisibleDocumentMetadatasPaged("col-stream", pageSize, pageSize)).thenReturn(metaPage1);
        when(chroma.getVisibleDocumentsPaged("col-stream", pageSize, 0)).thenReturn(docPage0);
        when(chroma.getVisibleDocumentsPaged("col-stream", pageSize, pageSize)).thenReturn(docPage1);

        LlmChatClient llm = mock(LlmChatClient.class);
        when(llm.chatJson(anyString(), anyString())).thenAnswer(inv -> {
            String user = inv.getArgument(1, String.class);
            int hash = Math.abs(user.hashCode());
            return "{\"question\": \"Question " + hash + " ?\", \"answer\": \"Réponse " + hash + ".\","
                    + " \"instruction\": \"Résume " + hash + ".\", \"summary\": \"Résumé " + hash + ".\","
                    + " \"category\": \"technique\", \"reason\": \"domaine\"}";
        });

        DatasetGeneratorService service = new DatasetGeneratorService(
                llm, chroma, mock(IngestedFileRepository.class), mock(GenerationTaskRepository.class),
                null, datasetDir.toString(), 0, 1, 1, 100_000);

        int count = service.generate("task-stream-1", 0);

        assertThat(count).isGreaterThan(0);
        // Jamais d'appel monolithique getAllDocuments()
        verify(chroma, never()).getAllDocuments(anyString());
        // Les 2 pages ont bien été lues malgré visible(page0)=2 < pageSize grâce à rawCount=500
        verify(chroma).getVisibleDocumentMetadatasPaged("col-stream", pageSize, 0);
        verify(chroma).getVisibleDocumentMetadatasPaged("col-stream", pageSize, pageSize);
        verify(chroma).getVisibleDocumentsPaged("col-stream", pageSize, 0);
        verify(chroma).getVisibleDocumentsPaged("col-stream", pageSize, pageSize);

        // Les 3 sources (y compris docC en page 2) ont produit des paires nues ET ancrées
        List<TrainingPair> pairs = service.getAllPairs();
        assertThat(pairs).extracting(p -> p.metadata().source()).contains("docA.pdf", "docB.pdf", "docC.pdf");
        assertThat(pairs).anyMatch(p -> p.metadata().type().endsWith("_grounded"));

        // Persistance atomique JSONL sans laisser de fichier .tmp
        assertThat(Files.exists(datasetDir.resolve("sft_pairs.jsonl"))).isTrue();
        assertThat(Files.exists(datasetDir.resolve("sft_pairs.jsonl.tmp"))).isFalse();
        assertThat(Files.readAllLines(datasetDir.resolve("sft_pairs.jsonl"))).hasSize(pairs.size());
    }

    private static final String REPLY = "{\"question\": \"Question %1$d ?\", \"answer\": \"Réponse %1$d.\","
            + " \"instruction\": \"Résume %1$d.\", \"summary\": \"Résumé %1$d.\","
            + " \"category\": \"technique\", \"reason\": \"domaine\"}";

    /** Magasin sans pagination (pas de {@code rawCount}) : le corpus est lu d'un bloc. */
    private DatasetGeneratorService unpagedService() {
        ChromaDbClient chroma = mock(ChromaDbClient.class);
        when(chroma.getOrCreateCollection(anyString())).thenReturn("col");
        when(chroma.getAllDocuments("col")).thenReturn(Map.of(
                "ids", List.of("id-0", "id-1", "id-2"),
                "documents", List.of(
                        "Le péage de sortie applique le barème 2026 pour la classe 1.",
                        "La viabilité hivernale mobilise les saleuses dès 2 degrés.",
                        "Le poste de commande central supervise les tunnels en continu."),
                "metadatas", List.of(
                        Map.of("sourceFile", "docA.pdf", "sha256", "sha-a"),
                        Map.of("sourceFile", "docB.pdf", "sha256", "sha-b"),
                        Map.of("sourceFile", "docC.pdf", "sha256", "sha-c"))));
        LlmChatClient llm = mock(LlmChatClient.class);
        when(llm.chatJson(anyString(), anyString())).thenAnswer(inv ->
                REPLY.formatted(Math.abs(inv.getArgument(1, String.class).hashCode())));
        return new DatasetGeneratorService(
                llm, chroma, mock(IngestedFileRepository.class), mock(GenerationTaskRepository.class),
                null, datasetDir.toString(), 1, 1, 1, 100_000);
    }

    @Test
    void unpagedCorpusIsStreamedToTheSameFileWithoutDuplicates() throws Exception {
        DatasetGeneratorService service = unpagedService();

        int count = service.generate("task-unpaged", 0);

        List<TrainingPair> pairs = service.getAllPairs();
        assertThat(pairs).hasSize(count).doesNotHaveDuplicates();
        assertThat(pairs).extracting(p -> p.metadata().source()).contains("docA.pdf", "docB.pdf", "docC.pdf");
        assertThat(pairs).anyMatch(p -> p.metadata().type().endsWith("_grounded"));
        assertThat(Files.readAllLines(datasetDir.resolve("sft_pairs.jsonl"))).hasSize(count);
        assertThat(datasetDir.resolve("sft_pairs.jsonl.tmp")).doesNotExist();
    }

    @Test
    void unreadableLinesAreSkippedWhenReadingBackThePairs() throws Exception {
        DatasetGeneratorService service = unpagedService();
        int count = service.generate("task-before-restart", 0);
        Files.writeString(datasetDir.resolve("sft_pairs.jsonl"), "\nligne tronquée {\n",
                java.nio.file.StandardOpenOption.APPEND);

        assertThat(service.getAllPairs()).hasSize(count);
    }

    @Test
    void generationFailsWhenTheDatasetFileCannotBeReplaced() throws Exception {
        DatasetGeneratorService service = unpagedService();
        // Un répertoire non vide à la place du fichier : le remplacement est refusé, même pour root.
        Files.createDirectories(datasetDir.resolve("sft_pairs.jsonl").resolve("occupe"));

        service.generate("task-blocked", 0);

        DatasetGeneratorService.GenerationTask task = service.getTask("task-blocked");
        assertThat(task.status()).isEqualTo(DatasetGeneratorService.GenerationTask.Status.FAILED);
        assertThat(task.error()).contains("sft_pairs.jsonl", "le dataset précédent est conservé");
        assertThat(datasetDir.resolve("sft_pairs.jsonl.tmp")).doesNotExist();
    }
}

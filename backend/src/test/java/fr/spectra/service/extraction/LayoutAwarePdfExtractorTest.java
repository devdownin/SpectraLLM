package fr.spectra.service.extraction;

import fr.spectra.model.ExtractedDocument;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LayoutAwarePdfExtractorTest {

    @Test
    void propagatesOcrAppliedMetadataFromDocparser() throws Exception {
        LayoutParserClient client = mock(LayoutParserClient.class);
        when(client.parse(eq("scan.pdf"), any()))
                .thenReturn(Optional.of(new LayoutParserClient.ParseResult(
                        "# Rapport scanné\n\nContenu OCR.", 2, Map.of("title", "Rapport"), "pymupdf4llm+ocr", true)));

        LayoutAwarePdfExtractor extractor = new LayoutAwarePdfExtractor(client);
        ExtractedDocument doc = extractor.extract("scan.pdf", new ByteArrayInputStream(new byte[]{1, 2, 3}));

        assertThat(doc.text()).contains("Contenu OCR.");
        assertThat(doc.pageCount()).isEqualTo(2);
        assertThat(doc.metadata())
                .containsEntry("format", "PDF")
                .containsEntry("parser", "pymupdf4llm+ocr")
                .containsEntry("layoutAware", "true")
                .containsEntry("ocrApplied", "true");
    }

    @Test
    void omitsOcrAppliedMetadataForNativeTextPdf() throws Exception {
        LayoutParserClient client = mock(LayoutParserClient.class);
        when(client.parse(eq("native.pdf"), any()))
                .thenReturn(Optional.of(new LayoutParserClient.ParseResult(
                        "# Native\n\nText.", 1, Map.of(), "pymupdf4llm")));

        LayoutAwarePdfExtractor extractor = new LayoutAwarePdfExtractor(client);
        ExtractedDocument doc = extractor.extract("native.pdf", new ByteArrayInputStream(new byte[]{1, 2, 3}));

        assertThat(doc.metadata()).doesNotContainKey("ocrApplied");
    }
}

package fr.spectra.service.extraction;

import fr.spectra.config.SpectraProperties;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Lecture de la réponse de docparser, dont le drapeau OCR absent des versions antérieures. */
class LayoutParserClientTest {

    private MockWebServer server;
    private LayoutParserClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        client = new LayoutParserClient(WebClient.create(server.url("/").toString()), mock(SpectraProperties.class));
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    private void reply(String json) {
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody(json));
    }

    @Test
    void readsTheOcrFlagAndTreatsItsAbsenceAsFalse() {
        reply("{\"text\":\"scan\",\"page_count\":2,\"parser\":\"pymupdf4llm+ocr\",\"ocr_applied\":true}");
        assertThat(client.parse("scan.pdf", new byte[] {1})).hasValueSatisfying(r -> {
            assertThat(r.ocrApplied()).isTrue();
            assertThat(r.pageCount()).isEqualTo(2);
            assertThat(r.parser()).isEqualTo("pymupdf4llm+ocr");
        });

        reply("{\"text\":\"texte\",\"page_count\":1}");
        assertThat(client.parse("texte.pdf", new byte[] {1}))
                .hasValueSatisfying(r -> assertThat(r.ocrApplied()).isFalse());
    }

    @Test
    void aServiceErrorIsAnEmptyResult() {
        server.enqueue(new MockResponse().setResponseCode(500));
        assertThat(client.parse("scan.pdf", new byte[] {1})).isEmpty();
    }
}

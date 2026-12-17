package fr.spectra.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Recherche de sous-chaîne : {@code match.substring} dès Qdrant 1.20, {@code match.text} avant. */
class QdrantStoreSubstringMatchTest {

    private static final String EMPTY_SCROLL =
            "{\"status\":\"ok\",\"result\":{\"points\":[],\"next_page_offset\":null}}";

    private MockWebServer server;
    private QdrantStore store;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        String url = server.url("/").toString();
        store = new QdrantStore(WebClient.builder().baseUrl(url).build(), url, new ObjectMapper(),
                new SimpleMeterRegistry());
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    @ParameterizedTest
    @CsvSource({"1.20.3,substring", "1.21.0,substring", "1.19.2,text", "1.16.3,text", "inconnue,text"})
    void choisitLeFiltreSelonLaVersionEtNeLaDemandeQuUneFois(String version, String match) throws Exception {
        server.enqueue(json("{\"title\":\"qdrant\",\"version\":\"" + version + "\"}"));
        server.enqueue(json(EMPTY_SCROLL));
        server.enqueue(json(EMPTY_SCROLL));
        Map<String, Object> body = Map.of("where_document", Map.of("$contains", "PS-3"),
                "include", List.of("documents"), "limit", 2);

        store.get("demo", body);
        store.get("demo", body);

        assertThat(server.takeRequest(1, TimeUnit.SECONDS).getPath()).isEqualTo("/");
        for (int i = 0; i < 2; i++) {
            var scroll = server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(scroll.getPath()).endsWith("/points/scroll");
            assertThat(scroll.getBody().readUtf8()).contains("\"" + match + "\":\"PS-3\"");
        }
        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    private static MockResponse json(String body) {
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(body);
    }
}

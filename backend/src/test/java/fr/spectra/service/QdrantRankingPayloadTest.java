package fr.spectra.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Contenu des écritures envoyées à Qdrant ; leur effet réel est couvert par QdrantPilotIntegrationTest. */
class QdrantRankingPayloadTest {

    private record Call(String method, String path, JsonNode body) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private volatile boolean failing;
    private MockWebServer server;
    private QdrantStore store;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                try {
                    String body = request.getBody().readUtf8();
                    calls.add(new Call(request.getMethod(), request.getPath(), JSON.readTree(body.isEmpty() ? "{}" : body)));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                if (failing) return new MockResponse().setResponseCode(503);
                String path = request.getPath();
                String result = "GET".equals(request.getMethod()) && path.startsWith("/collections/")
                        ? "{\"config\":{\"params\":{\"vectors\":{\"size\":2}},\"metadata\":{}}}"
                        : path.endsWith("/points") && "POST".equals(request.getMethod())
                        ? "[{\"id\":1,\"payload\":{\"chunkId\":\"c1\",\"document\":\"t\",\"metadata\":{\"sha256\":\"a\"},"
                                + "\"ged_current_version\":true,\"ged_approval_status\":\"APPROVED\",\"ged_effective_epoch\":7}}]"
                        : "{}";
                return new MockResponse().setHeader("Content-Type", "application/json")
                        .setBody("{\"status\":\"ok\",\"result\":" + result + "}");
            }
        });
        server.start();
        String url = server.url("/").toString();
        store = new QdrantStore(WebClient.builder().baseUrl(url).build(), url, JSON, new SimpleMeterRegistry());
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    @Test
    void signalsAreWrittenInBatches_andFailuresReachTheCaller() {
        var signals = QdrantStore.RankingSignals.of(true, null, LocalDate.of(1970, 1, 2));
        store.setRankingPayload("demo", IntStream.range(0, 501).mapToObj(i -> "sha" + i).toList(), signals);

        assertThat(calls).hasSize(2);
        JsonNode first = calls.getFirst().body();
        assertThat(first.at("/filter/must/0/key").asText()).isEqualTo("metadata.sha256");
        assertThat(first.at("/filter/must/0/match/any")).hasSize(500);
        assertThat(first.at("/payload/ged_current_version").asBoolean()).isTrue();
        assertThat(first.at("/payload/ged_approval_status").asText()).isEqualTo("NONE");
        assertThat(first.at("/payload/ged_effective_epoch").asLong()).isEqualTo(86_400);

        failing = true;
        assertThatThrownBy(() -> store.setRankingPayload("demo", List.of("a"), signals))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void addedChunks_carryTheSignalsOfTheirDocument() {
        store.add("demo", List.of("c1", "c2"), List.of("t1", "t2"),
                List.of(Map.of("sha256", "a"), Map.of("sha256", "b")), List.of(List.of(1f, 0f), List.of(0f, 1f)),
                Map.of("a", QdrantStore.RankingSignals.of(true, "APPROVED", null)));

        JsonNode points = writtenPoints();
        assertThat(points.at("/0/payload/ged_current_version").asBoolean()).isTrue();
        assertThat(points.at("/0/payload/ged_approval_status").asText()).isEqualTo("APPROVED");
        assertThat(points.at("/1/payload").has("ged_current_version")).isFalse();
    }

    @Test
    void reindexingKeepsSignals_andUpdatesDuringItReachBothCollections() {
        store.beginRebuild("demo");
        store.update("demo", List.of("c1"), List.of(List.of(1f, 0f)));

        JsonNode payload = writtenPoints().at("/0/payload");
        assertThat(payload.at("/ged_current_version").asBoolean()).isTrue();
        assertThat(payload.at("/ged_approval_status").asText()).isEqualTo("APPROVED");
        assertThat(payload.at("/document").asText()).isEqualTo("t");

        calls.clear();
        store.setRankingPayload("demo", List.of("a"), QdrantStore.RankingSignals.of(false, null, null));
        assertThat(calls).extracting(Call::path).hasSize(2)
                .anyMatch(p -> p.startsWith("/collections/spectra_points_"))
                .anyMatch(p -> p.contains("demo/points/payload"));
    }

    private JsonNode writtenPoints() {
        return calls.stream().filter(c -> "PUT".equals(c.method()) && c.path().contains("/points"))
                .map(c -> c.body().get("points")).findFirst().orElseThrow();
    }
}

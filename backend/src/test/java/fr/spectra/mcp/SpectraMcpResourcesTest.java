package fr.spectra.mcp;

import fr.spectra.controller.StatusController;
import fr.spectra.service.ChromaDbClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SpectraMcpResourcesTest {

    private StatusController statusController;
    private ChromaDbClient chroma;
    private SpectraMcpTools tools;
    private SpectraMcpResources resources;

    @BeforeEach
    void setUp() {
        statusController = mock(StatusController.class);
        chroma = mock(ChromaDbClient.class);
        tools = mock(SpectraMcpTools.class);
        McpCallJournal journal = new McpCallJournal(new SimpleMeterRegistry(), new McpRateLimiter(0, 1));
        resources = new SpectraMcpResources(statusController, chroma, tools, journal);
    }

    @Test
    void collectionsResourceFiltersByScopedCallerCollections() {
        McpSyncServerExchange exchange = mock(McpSyncServerExchange.class);
        when(exchange.transportContext()).thenReturn(new McpCaller("alice", Set.of("argos_architecture")).context());
        when(chroma.listCollections()).thenReturn(List.of(
                Map.of("name", "argos_architecture"),
                Map.of("name", "private_bob")));

        String payload = resources.collections(exchange);

        assertThat(payload).contains("argos_architecture").doesNotContain("private_bob");
    }

    @Test
    void collectionDocumentsDelegatesToAuthorizedListDocumentsTool() {
        McpSyncServerExchange exchange = mock(McpSyncServerExchange.class);
        when(exchange.transportContext()).thenReturn(McpCaller.LEGACY.context());
        when(tools.listDocuments("docs", exchange)).thenReturn(
                new SpectraMcpTools.DocumentList("docs", true, Map.of("dex.md", 4), 1, 4));

        String payload = resources.collectionDocuments("docs", exchange);

        assertThat(payload).contains("\"collection\":\"docs\"", "\"dex.md\":4");
    }
}

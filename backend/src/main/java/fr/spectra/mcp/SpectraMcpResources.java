package fr.spectra.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import fr.spectra.controller.StatusController;
import fr.spectra.service.ChromaDbClient;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import org.springframework.ai.mcp.annotation.McpResource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Ressources MCP en lecture seule d'Argos RAG ({@code spectra://*}).
 *
 * <p>Chaque lecture passe par {@link McpCaller#from(McpSyncServerExchange)} et {@link McpCallJournal}
 * afin de conserver le même périmètre de collections et le même quota par appelant que les outils.</p>
 */
@Component
@ConditionalOnProperty(name = "spectra.mcp.enabled", havingValue = "true")
public class SpectraMcpResources {

    private final StatusController statusController;
    private final ChromaDbClient chromaDbClient;
    private final SpectraMcpTools tools;
    private final McpCallJournal journal;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    public SpectraMcpResources(StatusController statusController, ChromaDbClient chromaDbClient,
                               SpectraMcpTools tools, McpCallJournal journal) {
        this.statusController = statusController;
        this.chromaDbClient = chromaDbClient;
        this.tools = tools;
        this.journal = journal;
    }

    @McpResource(uri = "spectra://status", name = "Argos RAG service status",
            description = "Reachability snapshot of language model, embeddings, vector store and optional reranker/parser.",
            mimeType = "application/json")
    public String status(McpSyncServerExchange exchange) {
        McpCaller caller = McpCaller.from(exchange);
        return journal.record(caller.id(), "resource:spectra://status", Map.of(),
                () -> encode(statusController.getStatus()));
    }

    @McpResource(uri = "spectra://collections", name = "Argos RAG visible collections",
            description = "List of indexed vector collections accessible to this MCP caller.",
            mimeType = "application/json")
    public String collections(McpSyncServerExchange exchange) {
        McpCaller caller = McpCaller.from(exchange);
        return journal.record(caller.id(), "resource:spectra://collections", Map.of(),
                () -> McpToolFailure.guard("resource:spectra://collections", () -> {
                    List<String> names = chromaDbClient.listCollections().stream()
                            .map(entry -> entry.get("name"))
                            .filter(String.class::isInstance)
                            .map(String.class::cast)
                            .filter(name -> !caller.scoped() || caller.collections().contains(name))
                            .sorted()
                            .toList();
                    return encode(Map.of("collections", names, "count", names.size()));
                }));
    }

    @McpResource(uri = "spectra://collections/{collection}/documents", name = "Argos RAG collection documents",
            description = "Source files and chunk counts indexed in one authorized collection.",
            mimeType = "application/json")
    public String collectionDocuments(String collection, McpSyncServerExchange exchange) {
        return encode(tools.listDocuments(collection, exchange));
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize MCP resource payload", e);
        }
    }
}

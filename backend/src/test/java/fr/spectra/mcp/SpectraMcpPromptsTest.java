package fr.spectra.mcp;

import io.modelcontextprotocol.spec.McpSchema.GetPromptResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SpectraMcpPromptsTest {

    private final SpectraMcpPrompts prompts = new SpectraMcpPrompts();

    @Test
    void groundAnswerPromptInstructsReadOnlySearchFirst() {
        GetPromptResult result = prompts.groundAnswer("Quel est le SLA ?", "argos_architecture");

        assertThat(result.messages()).hasSize(1);
        String text = ((TextContent) result.messages().getFirst().content()).text();
        assertThat(text).contains("spectra_search", "spectra_read_document", "argos_architecture", "Quel est le SLA ?");
    }

    @Test
    void argosLookupPromptScopesComponentAndDocType() {
        GetPromptResult result = prompts.argosLookup("order-service", "dex");

        String text = ((TextContent) result.messages().getFirst().content()).text();
        assertThat(text).contains("order-service", "DEX", "spectra_search");
    }
}

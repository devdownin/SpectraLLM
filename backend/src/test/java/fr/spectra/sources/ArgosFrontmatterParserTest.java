package fr.spectra.sources;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class ArgosFrontmatterParserTest {

    @Test
    void parsesCanonicalArgosFrontmatterAndStripsHeaderFromBody() {
        String md = """
                ---
                argos_schema: "argos-rag-doc/v1"
                argos_component_id: "order-service"
                argos_system: "checkout"
                argos_owner: "team-orders"
                argos_doc_type: "dex"
                argos_commit_sha: "abc1234"
                argos_generated_at: "2026-12-27T12:00:00Z"
                argos_source_file: "dex/dex.md"
                ---

                # Dossier d'exploitation

                Procédure d'escalade sur lag Kafka.
                """;

        ArgosFrontmatterParser.Parsed parsed = ArgosFrontmatterParser.parse(md.getBytes(StandardCharsets.UTF_8));

        assertThat(parsed.argosDocument()).isTrue();
        assertThat(parsed.componentId()).isEqualTo("order-service");
        assertThat(parsed.docType()).isEqualTo("DEX");
        assertThat(parsed.commitSha()).isEqualTo("abc1234");
        assertThat(parsed.metadata())
                .containsEntry("argosComponentId", "order-service")
                .containsEntry("argosSystem", "checkout")
                .containsEntry("argosOwner", "team-orders")
                .containsEntry("argosDocType", "DEX")
                .containsEntry("argosCommitSha", "abc1234")
                .containsEntry("argosSourceFile", "dex/dex.md");
        String body = new String(parsed.cleanContent(), StandardCharsets.UTF_8);
        assertThat(body).startsWith("# Dossier d'exploitation");
        assertThat(body).doesNotContain("argos_component_id");
    }

    @Test
    void leavesNonArgosMarkdownWithHorizontalRulesUntouched() {
        String md = """
                ---
                title: "Guide interne"
                author: "Alice"
                ---

                # Guide interne
                """;
        byte[] raw = md.getBytes(StandardCharsets.UTF_8);

        ArgosFrontmatterParser.Parsed parsed = ArgosFrontmatterParser.parse(raw);

        assertThat(parsed.argosDocument()).isFalse();
        assertThat(parsed.componentId()).isNull();
        assertThat(parsed.metadata()).isEmpty();
        assertThat(parsed.cleanContent()).isEqualTo(raw);
    }

    @Test
    void handlesCrlfAndBoundsAndControlCharacters() {
        String md = "---\r\nargos_component_id: 'payments-api'\r\nargos_doc_type: dat\r\n---\r\n\r\n# DAT\r\n";

        ArgosFrontmatterParser.Parsed parsed = ArgosFrontmatterParser.parse(md.getBytes(StandardCharsets.UTF_8));

        assertThat(parsed.argosDocument()).isTrue();
        assertThat(parsed.componentId()).isEqualTo("payments-api");
        assertThat(parsed.docType()).isEqualTo("DAT");
        assertThat(new String(parsed.cleanContent(), StandardCharsets.UTF_8)).startsWith("# DAT");
    }
}

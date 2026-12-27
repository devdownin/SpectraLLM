package fr.spectra.controller;

import fr.spectra.config.ApiKeyFilter;
import fr.spectra.config.ApiRateLimitFilter;
import fr.spectra.config.ApiRateLimiter;
import fr.spectra.service.LlmChatClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OpenAiGatewayControllerTest {

    @Test
    void chatCompletionsRelaysPayloadAndRewritesDefaultModel() {
        AtomicReference<String> capturedUri = new AtomicReference<>();
        WebClient client = WebClient.builder()
                .exchangeFunction(req -> {
                    capturedUri.set(req.url().getPath());
                    return Mono.just(ClientResponse.create(HttpStatus.OK)
                            .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                            .body("{\"id\":\"chatcmpl-1\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}")
                            .build());
                })
                .build();
        LlmChatClient llm = mock(LlmChatClient.class);
        when(llm.getActiveModel()).thenReturn("qwen2.5-7b-instruct");
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        OpenAiGatewayController controller = new OpenAiGatewayController(client, llm, Duration.ofSeconds(10), registry);
        ResponseEntity<?> response = controller.chatCompletions(Map.of(
                "model", "default",
                "messages", List.of(Map.of("role", "user", "content", "bonjour"))));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(capturedUri.get()).isEqualTo("/v1/chat/completions");
        assertThat(response.getBody().toString()).contains("chatcmpl-1");
        assertThat(registry.get("spectra.openai.gateway.requests")
                .tag("operation", "chat").tag("outcome", "ok").counter().count()).isEqualTo(1.0);
    }

    @Test
    void chatCompletionsRejectsMissingMessages() {
        WebClient client = WebClient.builder().build();
        LlmChatClient llm = mock(LlmChatClient.class);
        OpenAiGatewayController controller = new OpenAiGatewayController(client, llm, Duration.ofSeconds(10), null);

        ResponseEntity<?> response = controller.chatCompletions(Map.of("model", "spectra"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void listModelsFallsBackToActiveModelWhenUpstreamUnavailable() {
        WebClient failing = WebClient.builder()
                .exchangeFunction(req -> Mono.error(new RuntimeException("connection refused")))
                .build();
        LlmChatClient llm = mock(LlmChatClient.class);
        when(llm.getActiveModel()).thenReturn("argos-ft-qwen");

        OpenAiGatewayController controller = new OpenAiGatewayController(failing, llm, Duration.ofSeconds(5), null);
        ResponseEntity<Map<String, Object>> response = controller.listModels();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("object", "list");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> data = (List<Map<String, Object>>) response.getBody().get("data");
        assertThat(data).hasSize(1);
        assertThat(data.get(0)).containsEntry("id", "argos-ft-qwen");
    }

    @Test
    void apiKeyFilterAcceptsBearerTokenForOpenAiGateway() throws Exception {
        ApiKeyFilter filter = new ApiKeyFilter("secret-key");
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        request.addHeader("Authorization", "Bearer secret-key");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void rateLimitFilterCoversOpenAiChatCompletions() throws Exception {
        ApiRateLimiter limiter = new ApiRateLimiter(true, 1, 1, 10, 3, 30, 10, 20, 5, 10, 5, new SimpleMeterRegistry());
        ApiRateLimitFilter filter = new ApiRateLimitFilter(limiter);
        FilterChain chain = mock(FilterChain.class);

        MockHttpServletRequest req1 = new MockHttpServletRequest("POST", "/v1/chat/completions");
        MockHttpServletResponse res1 = new MockHttpServletResponse();
        filter.doFilter(req1, res1, chain);
        assertThat(res1.getStatus()).isEqualTo(200);

        MockHttpServletRequest req2 = new MockHttpServletRequest("POST", "/v1/chat/completions");
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        filter.doFilter(req2, res2, chain);
        assertThat(res2.getStatus()).isEqualTo(429);
    }

    @Test
    void listModelsRelaysUpstreamWhenAvailable() {
        WebClient client = WebClient.builder()
                .exchangeFunction(req -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .body("{\"object\":\"list\",\"data\":[{\"id\":\"qwen-local\",\"object\":\"model\"}]}")
                        .build()))
                .build();
        LlmChatClient llm = mock(LlmChatClient.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        OpenAiGatewayController controller = new OpenAiGatewayController(client, llm, Duration.ofSeconds(5), registry);
        ResponseEntity<Map<String, Object>> response = controller.listModels();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("object", "list");
        assertThat(registry.get("spectra.openai.gateway.requests")
                .tag("operation", "models").tag("outcome", "ok").counter().count()).isEqualTo(1.0);
    }

    @Test
    void chatCompletionsStreamsSseAndHandlesUpstreamErrors() {
        WebClient streamClient = WebClient.builder()
                .exchangeFunction(req -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body("data: {\"choices\":[]}\n\n")
                        .build()))
                .build();
        LlmChatClient llm = mock(LlmChatClient.class);
        when(llm.getActiveModel()).thenReturn("qwen2.5-7b-instruct");
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        OpenAiGatewayController streamCtrl = new OpenAiGatewayController(streamClient, llm, Duration.ofSeconds(5), registry);
        ResponseEntity<?> streamed = streamCtrl.chatCompletions(Map.of(
                "stream", true,
                "messages", List.of(Map.of("role", "user", "content", "hi"))));
        assertThat(streamed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(streamed.getHeaders().getContentType()).isEqualTo(MediaType.TEXT_EVENT_STREAM);

        WebClient badGatewayClient = WebClient.builder()
                .exchangeFunction(req -> Mono.error(new RuntimeException("down")))
                .build();
        OpenAiGatewayController errCtrl = new OpenAiGatewayController(badGatewayClient, llm, Duration.ofSeconds(5), registry);
        ResponseEntity<?> errResp = errCtrl.chatCompletions(Map.of(
                "model", "spectra",
                "messages", List.of(Map.of("role", "user", "content", "hi"))));
        assertThat(errResp.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);

        WebClient http400Client = WebClient.builder()
                .exchangeFunction(req -> Mono.just(ClientResponse.create(HttpStatus.BAD_REQUEST)
                        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .body("{\"error\":\"bad\"}")
                        .build()))
                .build();
        OpenAiGatewayController badReqCtrl = new OpenAiGatewayController(http400Client, llm, Duration.ofSeconds(5), registry);
        ResponseEntity<?> badReqResp = badReqCtrl.chatCompletions(Map.of(
                "model", "custom-model",
                "messages", List.of(Map.of("role", "user", "content", "hi"))));
        assertThat(badReqResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void apiKeyFilterRejectsWrongBearerAndMcpRateLimiterIsolatesCallers() throws Exception {
        ApiKeyFilter filter = new ApiKeyFilter("secret-key");
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        request.addHeader("Authorization", "Bearer wrong-key");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);
        assertThat(response.getStatus()).isEqualTo(401);

        fr.spectra.mcp.McpRateLimiter limiter = new fr.spectra.mcp.McpRateLimiter(60, 1);
        limiter.acquire("agent-a", "spectra_search");
        // agent-b conserve son propre seau malgré l'épuisement de agent-a
        limiter.acquire("agent-b", "spectra_search");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> limiter.acquire("agent-a", "spectra_search"))
                .isInstanceOf(fr.spectra.mcp.McpRateLimiter.McpRateLimited.class);
    }
}

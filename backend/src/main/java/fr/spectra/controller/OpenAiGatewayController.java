package fr.spectra.controller;

import fr.spectra.config.SpectraProperties;
import fr.spectra.service.LlmChatClient;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Passerelle OpenAI-compatible gouvernée ({@code /v1/models}, {@code /v1/chat/completions}).
 *
 * <p>Permet à Argos Supervisor ({@code RoutingChatModel}) et à tout client OpenAI-compatible
 * d'invoquer le modèle GGUF local (éventuellement fine-tuné via QLoRA/DPO) tout en passant par
 * l'authentification ({@code X-API-Key} ou {@code Authorization: Bearer}), la limitation de débit
 * ({@code QUERY}) et les métriques Prometheus de {@code spectra-api}, sans exposer
 * {@code llama-server} directement.</p>
 */
@RestController
@RequestMapping("/v1")
@Tag(name = "OpenAI Gateway", description = "Passerelle OpenAI-compatible gouvernée vers le modèle local actif")
public class OpenAiGatewayController {

    private static final Logger log = LoggerFactory.getLogger(OpenAiGatewayController.class);
    private static final Duration MODELS_TIMEOUT = Duration.ofSeconds(10);

    private final WebClient chatWebClient;
    private final LlmChatClient llmChatClient;
    private final Duration completionTimeout;
    private final MeterRegistry meterRegistry;

    @Autowired
    public OpenAiGatewayController(@Qualifier("llamaCppChatWebClient") WebClient chatWebClient,
                                   LlmChatClient llmChatClient,
                                   SpectraProperties properties,
                                   @Autowired(required = false) MeterRegistry meterRegistry) {
        this(chatWebClient, llmChatClient, resolveTimeout(properties), meterRegistry);
    }

    OpenAiGatewayController(WebClient chatWebClient,
                            LlmChatClient llmChatClient,
                            Duration completionTimeout,
                            MeterRegistry meterRegistry) {
        this.chatWebClient = chatWebClient;
        this.llmChatClient = llmChatClient;
        this.completionTimeout = completionTimeout;
        this.meterRegistry = meterRegistry;
    }

    private static Duration resolveTimeout(SpectraProperties properties) {
        int seconds = 180;
        if (properties != null && properties.llm() != null && properties.llm().chat() != null
                && properties.pipeline() != null) {
            seconds = properties.llm().chat().effectiveTimeoutSeconds(properties.pipeline().generationTimeoutSeconds());
        } else if (properties != null && properties.pipeline() != null) {
            seconds = properties.pipeline().generationTimeoutSeconds();
        }
        return Duration.ofSeconds(Math.max(10, seconds));
    }

    @GetMapping(value = "/models", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Liste les modèles locaux exposés par la passerelle OpenAI-compatible")
    public ResponseEntity<Map<String, Object>> listModels() {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> upstream = chatWebClient.get()
                    .uri("/v1/models")
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block(MODELS_TIMEOUT);
            if (upstream != null && upstream.get("data") instanceof List<?>) {
                recordMetric("models", "ok", 0);
                return ResponseEntity.ok(upstream);
            }
        } catch (Exception e) {
            log.warn("Repli sur le modèle actif pour GET /v1/models (llama-server indisponible : {})", e.getMessage());
        }
        String activeModel = llmChatClient.getActiveModel();
        Map<String, Object> modelEntry = new LinkedHashMap<>();
        modelEntry.put("id", activeModel != null ? activeModel : "spectra-local");
        modelEntry.put("object", "model");
        modelEntry.put("created", Instant.now().getEpochSecond());
        modelEntry.put("owned_by", "argos-rag");
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("object", "list");
        fallback.put("data", List.of(modelEntry));
        recordMetric("models", "fallback", 0);
        return ResponseEntity.ok(fallback);
    }

    @PostMapping(value = "/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Relaye une complétion chat OpenAI-compatible vers le modèle local actif")
    public ResponseEntity<?> chatCompletions(@RequestBody Map<String, Object> body) {
        if (body == null || !(body.get("messages") instanceof List<?> messages) || messages.isEmpty()) {
            return ResponseEntity.badRequest()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", Map.of(
                            "message", "Le champ 'messages' doit être une liste non vide.",
                            "type", "invalid_request_error")));
        }

        Map<String, Object> payload = new LinkedHashMap<>(body);
        Object requestedModel = payload.get("model");
        String activeModel = llmChatClient.getActiveModel();
        if (activeModel != null && !activeModel.isBlank()
                && (requestedModel == null || requestedModel.toString().isBlank()
                || "default".equalsIgnoreCase(requestedModel.toString())
                || "spectra".equalsIgnoreCase(requestedModel.toString()))) {
            payload.put("model", activeModel);
        }

        boolean streaming = Boolean.TRUE.equals(payload.get("stream"));
        long startNanos = System.nanoTime();
        if (streaming) {
            Flux<DataBuffer> stream = chatWebClient.post()
                    .uri("/v1/chat/completions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.TEXT_EVENT_STREAM)
                    .bodyValue(payload)
                    .retrieve()
                    .bodyToFlux(DataBuffer.class)
                    .doOnComplete(() -> recordMetric("chat_stream", "ok", System.nanoTime() - startNanos))
                    .doOnError(err -> recordMetric("chat_stream", "error", System.nanoTime() - startNanos));
            return ResponseEntity.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(stream);
        }

        try {
            String upstreamJson = chatWebClient.post()
                    .uri("/v1/chat/completions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .bodyValue(payload)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block(completionTimeout);
            recordMetric("chat", "ok", System.nanoTime() - startNanos);
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(upstreamJson != null ? upstreamJson : "{}");
        } catch (WebClientResponseException e) {
            recordMetric("chat", "upstream_" + e.getStatusCode().value(), System.nanoTime() - startNanos);
            return ResponseEntity.status(e.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(e.getResponseBodyAsString());
        } catch (Exception e) {
            recordMetric("chat", "error", System.nanoTime() - startNanos);
            log.warn("Erreur passerelle OpenAI /v1/chat/completions : {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", Map.of(
                            "message", "Le serveur d'inférence local est indisponible.",
                            "type", "upstream_unavailable")));
        }
    }

    private void recordMetric(String operation, String outcome, long elapsedNanos) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("spectra.openai.gateway.requests", "operation", operation, "outcome", outcome).increment();
        if (elapsedNanos > 0) {
            Timer.builder("spectra.openai.gateway.duration")
                    .tag("operation", operation)
                    .tag("outcome", outcome)
                    .register(meterRegistry)
                    .record(elapsedNanos, java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }
}

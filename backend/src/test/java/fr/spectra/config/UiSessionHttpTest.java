package fr.spectra.config;

import fr.spectra.controller.AuthController;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Écran de connexion vu du navigateur : vrai serveur, vrais filtres, vrai CORS. */
class UiSessionHttpTest {

    private static final String UI = "X-Requested-With";

    @RestController
    static class Resource {
        @GetMapping("/api/documents/probe") String read() { return "lu"; }
        @PostMapping("/api/documents/probe") String write() { return "écrit"; }
        @GetMapping("/mcp") String mcp() { return "mcp"; }
    }

    @Configuration
    @EnableAutoConfiguration(excludeName = {
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
            "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
            "org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration"})
    @Import({Resource.class, ApiKeyFilter.class, SseAuthService.class, UiSessionService.class,
            AuthController.class, WebConfig.class})
    static class App {}

    private static ConfigurableApplicationContext context;
    private static String base;

    @BeforeAll
    static void start() {
        context = new SpringApplicationBuilder(App.class).properties(
                "spring.config.location=optional:classpath:/none.yml", "server.port=0", "SPECTRA_API_KEY=la-cle",
                "spring.ai.mcp.server.enabled=false").run();
        base = "http://localhost:" + context.getEnvironment().getProperty("local.server.port");
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    @Test
    void keyOpensASession_thatReadsWritesAndCloses() throws Exception {
        assertThat(call("GET", "/api/auth/status").body()).contains("\"required\":true", "\"authenticated\":false");
        assertThat(call("GET", "/api/documents/probe").statusCode()).isEqualTo(401);
        assertThat(call("POST", "/api/auth/session", "X-API-Key", "fausse").statusCode()).isEqualTo(401);

        var login = call("POST", "/api/auth/session", "X-API-Key", "la-cle", UI, "SpectraUI");
        String setCookie = login.headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(setCookie).contains("HttpOnly", "SameSite=Strict", "Path=/api", "Max-Age=43200")
                .doesNotContain("Secure").doesNotContain("la-cle");
        String cookie = setCookie.split(";")[0];

        assertThat(call("GET", "/api/auth/status", "Cookie", cookie).body()).contains("\"authenticated\":true");
        assertThat(call("GET", "/api/documents/probe", "Cookie", cookie).statusCode()).isEqualTo(200);
        assertThat(call("POST", "/api/documents/probe", "Cookie", cookie, UI, "SpectraUI").statusCode()).isEqualTo(200);

        assertThat(call("DELETE", "/api/auth/session", "Cookie", cookie, UI, "SpectraUI").statusCode()).isEqualTo(204);
        assertThat(call("GET", "/api/documents/probe", "Cookie", cookie).statusCode()).isEqualTo(401);
    }

    @Test
    void cookieAlone_cannotWriteForAnotherSite_norRenewItself_norLeaveTheApi() throws Exception {
        String cookie = openSession();
        assertThat(call("POST", "/api/documents/probe", "Cookie", cookie).statusCode()).isEqualTo(401);
        assertThat(call("POST", "/api/auth/session", "Cookie", cookie, UI, "SpectraUI").statusCode()).isEqualTo(401);
        assertThat(call("GET", "/mcp", "Cookie", cookie).statusCode()).isEqualTo(401);

        // Une autre page servie sur localhost n'obtient pas le droit d'envoyer les cookies.
        var preflight = call("OPTIONS", "/api/documents/probe", "Origin", "http://localhost:9999",
                "Access-Control-Request-Method", "POST", "Access-Control-Request-Headers", "x-requested-with");
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Credentials")).isEmpty();
    }

    @Test
    void behindATlsProxy_cookieIsSecure_andTheOriginMustBeDeclared() throws Exception {
        var https = call("POST", "/api/auth/session", "X-API-Key", "la-cle", "X-Forwarded-Proto", "https");
        assertThat(https.headers().firstValue("Set-Cookie").orElseThrow()).contains("Secure");
        // Comportement documenté dans .env.example (SPECTRA_CORS_ALLOWED_ORIGIN_PATTERNS).
        assertThat(call("POST", "/api/auth/session", "X-API-Key", "la-cle", "Origin", "https://spectra.exemple.fr")
                .statusCode()).isEqualTo(403);
    }

    @Test
    void withoutConfiguredKey_nothingIsAsked() {
        var sessions = new UiSessionService(60);
        var status = new AuthController(new SseAuthService(60, 900), sessions, new ApiKeyFilter("")).status(null);
        assertThat(status).isEqualTo(new AuthController.AuthStatus(false, true));
    }

    @Test
    void sessionsExpireAtAFixedTime_andTheOldestLeavesFirst() {
        Instant start = Instant.parse("2026-12-18T08:00:00Z");
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(start);
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        var sessions = new UiSessionService(3600, clock);
        String token = sessions.open();
        when(clock.instant()).thenReturn(start.plus(Duration.ofMinutes(59)));
        assertThat(sessions.isValid(token)).isTrue();
        when(clock.instant()).thenReturn(start.plus(Duration.ofMinutes(60)));
        assertThat(sessions.isValid(token)).isFalse();

        String first = sessions.open();
        String last = first;
        for (int i = 0; i < UiSessionService.MAX_SESSIONS; i++) last = sessions.open();
        assertThat(sessions.isValid(first)).isFalse();
        assertThat(sessions.isValid(last)).isTrue();
    }

    private static String openSession() throws Exception {
        return call("POST", "/api/auth/session", "X-API-Key", "la-cle")
                .headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
    }

    private static HttpResponse<String> call(String method, String path, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + path)).method(method, HttpRequest.BodyPublishers.noBody());
        if (headers.length > 0) request.headers(headers);
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}

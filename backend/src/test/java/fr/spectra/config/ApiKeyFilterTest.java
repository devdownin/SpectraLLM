package fr.spectra.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Résolution multi-sources de la clé API : header, paramètre de requête et cookie.
 * Le paramètre et le cookie existent pour EventSource (SSE), incapable d'envoyer un en-tête.
 */
class ApiKeyFilterTest {

    private static final String KEY = "s3cr3t-key";

    private final ApiKeyFilter filter = new ApiKeyFilter(KEY);

    @Test
    void headerKey_isAccepted() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/health");
        req.addHeader("X-API-Key", KEY);
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, chain);

        verify(chain).doFilter(req, res);
        assertThat(res.getStatus()).isEqualTo(200);
    }

    @Test
    void queryParamKey_isAccepted_forEventSource() throws Exception {
        // EventSource ne peut pas poser d'en-tête → il passe la clé en paramètre d'URL.
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/models/hub/install/progress");
        req.setParameter("apiKey", KEY);
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, chain);

        verify(chain).doFilter(req, res);
    }

    @Test
    void cookieKey_isAccepted() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/query/stream");
        req.setCookies(new Cookie("X-API-Key", KEY));
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, chain);

        verify(chain).doFilter(req, res);
    }

    @Test
    void blankHeader_fallsBackToQueryParam() throws Exception {
        // Header présent mais vide → on doit basculer sur le paramètre (branche isBlank()).
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/query/stream");
        req.addHeader("X-API-Key", "");
        req.setParameter("apiKey", KEY);
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, chain);

        verify(chain).doFilter(req, res);
    }

    @Test
    void blankQueryParam_fallsBackToCookie() throws Exception {
        // Paramètre présent mais vide → on doit basculer sur le cookie.
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/query/stream");
        req.setParameter("apiKey", "");
        req.setCookies(new Cookie("X-API-Key", KEY));
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, chain);

        verify(chain).doFilter(req, res);
    }

    @Test
    void cookieKey_foundAmongOtherCookies() throws Exception {
        // Plusieurs cookies : le filtre doit itérer et ignorer les noms non pertinents
        // (et un cookie X-API-Key à valeur vide) avant de trouver le bon.
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/query/stream");
        req.setCookies(
                new Cookie("session", "abc"),
                new Cookie("X-API-Key", ""),
                new Cookie("X-API-Key", KEY));
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, chain);

        verify(chain).doFilter(req, res);
    }

    @Test
    void missingKey_isRejectedWith401() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/health");
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, chain);

        verify(chain, never()).doFilter(req, res);
        assertThat(res.getStatus()).isEqualTo(401);
    }

    @Test
    void wrongKey_isRejectedWith401() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/health");
        req.addHeader("X-API-Key", "mauvaise-cle");
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, chain);

        verify(chain, never()).doFilter(req, res);
        assertThat(res.getStatus()).isEqualTo(401);
    }

    @Test
    void noKeyConfigured_allowsEverything() throws Exception {
        ApiKeyFilter openFilter = new ApiKeyFilter("");
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/health");
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse res = new MockHttpServletResponse();

        openFilter.doFilter(req, res, chain);

        verify(chain).doFilter(req, res);
    }

    @Test
    void actuator_isExemptEvenWithoutKey() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/actuator/health");
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, chain);

        // shouldNotFilter court-circuite le filtre : la requête passe sans clé.
        verify(chain).doFilter(req, res);
    }

    @Test
    void prodProfile_withoutKey_failsClosedAtStartup() {
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");

        assertThatThrownBy(() -> new ApiKeyFilter("", prodEnv, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SPECTRA_API_KEY");
    }

    @Test
    void optionsPreflight_isExemptEvenWithKeyConfigured() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("OPTIONS", "/api/query");
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, chain);

        verify(chain).doFilter(req, res);
    }

    @Test
    void actuatorMetricsAndPrometheus_requireKey_whileHealthProbesStayPublic() throws Exception {
        for (String publicProbe : new String[]{"/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness"}) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", publicProbe);
            FilterChain chain = mock(FilterChain.class);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, chain);
            verify(chain).doFilter(req, res);
        }

        for (String protectedEndpoint : new String[]{"/actuator/prometheus", "/actuator/metrics", "/actuator/info"}) {
            MockHttpServletRequest anon = new MockHttpServletRequest("GET", protectedEndpoint);
            FilterChain anonChain = mock(FilterChain.class);
            MockHttpServletResponse anonRes = new MockHttpServletResponse();
            filter.doFilter(anon, anonRes, anonChain);
            verify(anonChain, never()).doFilter(anon, anonRes);
            assertThat(anonRes.getStatus()).isEqualTo(401);

            MockHttpServletRequest authed = new MockHttpServletRequest("GET", protectedEndpoint);
            authed.addHeader("X-API-Key", KEY);
            FilterChain authedChain = mock(FilterChain.class);
            MockHttpServletResponse authedRes = new MockHttpServletResponse();
            filter.doFilter(authed, authedRes, authedChain);
            verify(authedChain).doFilter(authed, authedRes);
        }
    }

    @Test
    void sseHttpOnlySessionAndShortToken_authenticateWithoutExposingApiKey() throws Exception {
        SseAuthService sseAuth = new SseAuthService(60, 900);
        ApiKeyFilter sseFilter = new ApiKeyFilter(KEY, new MockEnvironment(), sseAuth);

        // 1. Cookie HttpOnly SPECTRA_SSE_SESSION accepté sur /api/sse/tasks
        SseAuthService.IssuedToken session = sseAuth.issueSessionCookie();
        MockHttpServletRequest cookieReq = new MockHttpServletRequest("GET", "/api/sse/tasks");
        cookieReq.setCookies(new Cookie(SseAuthService.SESSION_COOKIE_NAME, session.token()));
        FilterChain cookieChain = mock(FilterChain.class);
        MockHttpServletResponse cookieRes = new MockHttpServletResponse();
        sseFilter.doFilter(cookieReq, cookieRes, cookieChain);
        verify(cookieChain).doFilter(cookieReq, cookieRes);

        // 2. Jeton court ?sseToken= accepté sur /api/sse/tasks mais refusé sur un endpoint REST non SSE
        SseAuthService.IssuedToken shortToken = sseAuth.issueShortToken();
        MockHttpServletRequest sseReq = new MockHttpServletRequest("GET", "/api/sse/tasks");
        sseReq.setParameter(SseAuthService.SHORT_TOKEN_PARAM, shortToken.token());
        FilterChain sseChain = mock(FilterChain.class);
        MockHttpServletResponse sseRes = new MockHttpServletResponse();
        sseFilter.doFilter(sseReq, sseRes, sseChain);
        verify(sseChain).doFilter(sseReq, sseRes);

        MockHttpServletRequest nonSseReq = new MockHttpServletRequest("GET", "/api/ged/documents");
        nonSseReq.setParameter(SseAuthService.SHORT_TOKEN_PARAM, shortToken.token());
        FilterChain nonSseChain = mock(FilterChain.class);
        MockHttpServletResponse nonSseRes = new MockHttpServletResponse();
        sseFilter.doFilter(nonSseReq, nonSseRes, nonSseChain);
        verify(nonSseChain, never()).doFilter(nonSseReq, nonSseRes);
        assertThat(nonSseRes.getStatus()).isEqualTo(401);

        // 3. Révocation de session -> 401
        sseAuth.revokeSession(session.token());
        MockHttpServletRequest revokedReq = new MockHttpServletRequest("GET", "/api/sse/tasks");
        revokedReq.setCookies(new Cookie(SseAuthService.SESSION_COOKIE_NAME, session.token()));
        FilterChain revokedChain = mock(FilterChain.class);
        MockHttpServletResponse revokedRes = new MockHttpServletResponse();
        sseFilter.doFilter(revokedReq, revokedRes, revokedChain);
        verify(revokedChain, never()).doFilter(revokedReq, revokedRes);
        assertThat(revokedRes.getStatus()).isEqualTo(401);
    }

    @Test
    void sseSessionCookie_opensOnlySseStreams_andCannotRenewItself() throws Exception {
        SseAuthService sseAuth = new SseAuthService(60, 900);
        ApiKeyFilter sseFilter = new ApiKeyFilter(KEY, new MockEnvironment(), sseAuth);
        String token = sseAuth.issueSessionCookie().token();

        for (String path : new String[]{"/api/sse/tasks", "/api/sse/system-load", "/api/sse/training-logs",
                "/api/models/hub/install/progress"}) {
            assertThat(statusWithSession(sseFilter, "GET", path, token)).as(path).isEqualTo(200);
        }
        String[][] refused = {{"GET", "/api/ged/documents"}, {"DELETE", "/api/ged/documents/abc"},
                {"POST", "/api/query"}, {"POST", "/api/auth/sse-session"}, {"POST", "/api/sse/tasks"},
                {"GET", "/api/sse/../ged/documents"}, {"GET", "/actuator/prometheus"}};
        for (String[] call : refused) {
            assertThat(statusWithSession(sseFilter, call[0], call[1], token)).as(String.join(" ", call)).isEqualTo(401);
        }
    }

    private static int statusWithSession(ApiKeyFilter target, String method, String path, String token)
            throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(method, path);
        req.setCookies(new Cookie(SseAuthService.SESSION_COOKIE_NAME, token));
        MockHttpServletResponse res = new MockHttpServletResponse();
        target.doFilter(req, res, mock(FilterChain.class));
        return res.getStatus();
    }

    @Test
    void legacyCookie_onWrite_requiresTheUiHeader() throws Exception {
        MockHttpServletRequest forged = new MockHttpServletRequest("POST", "/api/ingest");
        forged.setCookies(new Cookie("X-API-Key", KEY));
        FilterChain refused = mock(FilterChain.class);
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(forged, res, refused);
        verify(refused, never()).doFilter(forged, res);
        assertThat(res.getStatus()).isEqualTo(401);

        MockHttpServletRequest fromUi = new MockHttpServletRequest("POST", "/api/ingest");
        fromUi.setCookies(new Cookie("X-API-Key", KEY));
        fromUi.addHeader("X-Requested-With", "SpectraUI");
        FilterChain accepted = mock(FilterChain.class);
        MockHttpServletResponse ok = new MockHttpServletResponse();
        filter.doFilter(fromUi, ok, accepted);
        verify(accepted).doFilter(fromUi, ok);
    }
}

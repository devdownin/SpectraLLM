package fr.spectra.controller;

import fr.spectra.config.ApiKeyFilter;
import fr.spectra.config.SseAuthService;
import fr.spectra.config.UiSessionService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Derrière un proxy TLS, le cookie SSE doit porter {@code Secure} comme celui de l'interface. */
class AuthControllerSseCookieTest {

    private final SseAuthService sse = new SseAuthService(60, 900);
    private final AuthController controller =
            new AuthController(sse, mock(UiSessionService.class), mock(ApiKeyFilter.class));

    @Test
    void sseCookieIsSecureOnlyWhenTheBrowserSeesHttps() {
        MockHttpServletRequest plain = new MockHttpServletRequest();
        assertThat(controller.createSseSession(plain).getHeaders().getFirst(HttpHeaders.SET_COOKIE))
                .doesNotContain("Secure");

        MockHttpServletRequest proxied = new MockHttpServletRequest();
        proxied.addHeader("X-Forwarded-Proto", "https");
        assertThat(controller.createSseSession(proxied).getHeaders().getFirst(HttpHeaders.SET_COOKIE))
                .contains("Secure").contains("HttpOnly");
    }

    @Test
    void clearingTheSessionExpiresTheCookieWithTheSameAttributes() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Forwarded-Proto", "https");
        request.setCookies(new Cookie(SseAuthService.SESSION_COOKIE_NAME, sse.issueSessionCookie().token()));

        assertThat(controller.clearSseSession(request).getHeaders().getFirst(HttpHeaders.SET_COOKIE))
                .contains("Max-Age=0").contains("Secure");
    }
}

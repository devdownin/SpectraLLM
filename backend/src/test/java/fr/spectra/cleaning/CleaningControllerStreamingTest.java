package fr.spectra.cleaning;

import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBodyReturnValueHandler;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Régression : un retour {@code ResponseEntity<?>} n'est pas reconnu comme flux par Spring MVC
 * et provoque « No converter for ... with preset Content-Type » (HTTP 500) sur les exports.
 */
class CleaningControllerStreamingTest {

    private final StreamingResponseBodyReturnValueHandler handler = new StreamingResponseBodyReturnValueHandler();

    @Test
    void streamingDownloadEndpointsAreHandledAsStreamingResponseBody() {
        for (String name : new String[]{"exportPlan", "downloadExportJob", "downloadArchiveXlsx"}) {
            Method m = Arrays.stream(CleaningController.class.getDeclaredMethods())
                    .filter(x -> x.getName().equals(name)).findFirst().orElseThrow();
            assertThat(handler.supportsReturnType(new MethodParameter(m, -1)))
                    .as("%s doit renvoyer ResponseEntity<StreamingResponseBody>", name)
                    .isTrue();
        }
    }
}

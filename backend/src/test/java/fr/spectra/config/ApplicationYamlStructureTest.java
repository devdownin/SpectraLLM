package fr.spectra.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;

/** Un bloc YAML mal indenté ne provoque aucune erreur : la propriété garde simplement son défaut. */
class ApplicationYamlStructureTest {

    @Test
    void sharePointVersionThreshold_staysUnderCleaning() throws Exception {
        var yaml = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml")).getFirst();

        assertThat(yaml.getProperty("spectra.cleaning.sharepoint.version-alert-threshold"))
                .isEqualTo("${SPECTRA_CLEANING_SP_VERSION_ALERT_THRESHOLD:100}");
        assertThat(yaml.getProperty("spectra.auth.sharepoint.version-alert-threshold")).isNull();
    }

    @Test
    void prometheusHistograms_stayUnderManagement() throws Exception {
        var yaml = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml")).getFirst();

        assertThat(yaml.getProperty("management.metrics.distribution.percentiles-histogram.http.server.requests"))
                .isEqualTo(true);
        assertThat(yaml.getProperty("management.metrics.distribution.percentiles-histogram.spectra.rag.query"))
                .isEqualTo(true);
        assertThat(yaml.getProperty("logging.metrics.distribution.percentiles-histogram.http.server.requests"))
                .isNull();
    }
}

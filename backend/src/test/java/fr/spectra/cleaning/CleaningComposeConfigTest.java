package fr.spectra.cleaning;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Le modèle fourni avec docker-compose.cleaning.yml est lu par Spring tel que l'overlay le charge. */
class CleaningComposeConfigTest {

    @EnableConfigurationProperties(CleaningProperties.class)
    static class Config {}

    @Test
    void exampleFile_completesTheEmbeddedConfiguration() {
        Path example = Path.of("../deploy/docker/cleaning.example.yml").toAbsolutePath().normalize();
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(Config.class)
                .withSystemProperties("spring.config.additional-location=" + example.toUri(),
                        "SPECTRA_CLEANING_ENABLED=true", "SPECTRA_CLEANING_MAX_FILES=1234")
                .run(context -> {
                    CleaningProperties cleaning = context.getBean(CleaningProperties.class);
                    assertThat(cleaning.isEnabled()).isTrue();
                    assertThat(cleaning.getMaxFiles()).isEqualTo(1234);
                    assertThat(cleaning.getRoots()).singleElement().satisfies(root -> {
                        assertThat(root.getPath()).isEqualTo("/app/sources");
                        assertThat(root.getDisplayPath()).isEqualTo("\\\\serveur-fichiers\\commun");
                    });
                    assertThat(cleaning.getSharepoint().isEnabled()).isFalse();
                    assertThat(cleaning.getSharepoint().getVersionAlertThreshold()).isEqualTo(100);
                    assertThat(cleaning.getSharepoint().getConnections()).singleElement().satisfies(connection -> {
                        assertThat(connection.getSecretEnv()).isEqualTo("SPECTRA_SP_SECRET");
                        assertThat(connection.getCertificateEnv()).isEqualTo("SPECTRA_SP_CERTIFICATE");
                        assertThat(connection.getSites()).hasSize(1);
                    });
                });
    }
}

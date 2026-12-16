package fr.spectra.service;

import fr.spectra.config.SpectraProperties;
import fr.spectra.persistence.AuditLogEntity;
import fr.spectra.persistence.AuditLogRepository;
import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.persistence.IngestedFileRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:audit_retention_test;DB_CLOSE_DELAY=-1",
        "spectra.startup.auto-install-models=false",
        "spectra.reranker.enabled=false"
})
class GedAuditRetentionServiceTest {

    @Autowired
    private AuditLogRepository auditRepo;

    @Autowired
    private IngestedFileRepository fileRepo;

    @Autowired
    private PlatformTransactionManager txManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanDb() {
        auditRepo.deleteAll();
        fileRepo.deleteAll();
    }

    private static SpectraProperties propsWithYears(Integer years) {
        var ged = new SpectraProperties.GedProperties("./data/archive", 0.0, null, true, years, null);
        return new SpectraProperties(null, null, null, null, null, null, null, null,
                ged, null, null, null, null, null, null, null, null, null, null, null);
    }

    @Test
    void validation_rejectsNegativeOrOver1000Years() {
        assertThatThrownBy(() -> new GedAuditRetentionService(jdbcTemplate, propsWithYears(-1), txManager, Clock.systemUTC()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GedAuditRetentionService(jdbcTemplate, propsWithYears(1001), txManager, Clock.systemUTC()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void zeroRetentionYears_keepsAuditIndefinitely() {
        Instant old = Instant.parse("2000-01-01T00:00:00Z");
        auditRepo.save(new AuditLogEntity("sha-old", AuditLogEntity.Action.DELETED, "ui", old, "{}"));

        Clock fixedNow = Clock.fixed(Instant.parse("2026-12-16T00:00:00Z"), ZoneOffset.UTC);
        var svc = new GedAuditRetentionService(jdbcTemplate, propsWithYears(0), txManager, fixedNow);

        assertThat(svc.purgeExpiredAudits()).isZero();
        assertThat(auditRepo.findByDocumentSha256OrderByTimestampDesc("sha-old")).hasSize(1);
    }

    @Test
    void clockBoundary_keptJustBefore10Years_purgedJustAfter10Years() {
        Instant deletedAt = Instant.parse("2016-12-16T12:00:00Z");
        auditRepo.save(new AuditLogEntity("sha-boundary", AuditLogEntity.Action.INGESTED, "ui", deletedAt.minusSeconds(3600), "{}"));
        auditRepo.save(new AuditLogEntity("sha-boundary", AuditLogEntity.Action.DELETED, "ui", deletedAt, "{\"fileName\":\"b.pdf\"}"));

        // Just before 10 years (10y - 1 min)
        Instant justBefore = ZonedDateTime.ofInstant(deletedAt, ZoneOffset.UTC).plusYears(10).minusMinutes(1).toInstant();
        var svcBefore = new GedAuditRetentionService(jdbcTemplate, propsWithYears(10), txManager, Clock.fixed(justBefore, ZoneOffset.UTC));
        assertThat(svcBefore.purgeExpiredAudits()).isZero();
        assertThat(auditRepo.findByDocumentSha256OrderByTimestampDesc("sha-boundary")).hasSize(2);

        // Just after 10 years (10y + 1 min)
        Instant justAfter = ZonedDateTime.ofInstant(deletedAt, ZoneOffset.UTC).plusYears(10).plusMinutes(1).toInstant();
        var svcAfter = new GedAuditRetentionService(jdbcTemplate, propsWithYears(10), txManager, Clock.fixed(justAfter, ZoneOffset.UTC));
        assertThat(svcAfter.purgeExpiredAudits()).isEqualTo(2L);
        assertThat(auditRepo.findByDocumentSha256OrderByTimestampDesc("sha-boundary")).isEmpty();
    }

    @Test
    void reimportedDocument_orRecentlyRedeltedDocument_isNeverPurged() {
        Instant now = Instant.parse("2026-12-16T12:00:00Z");
        Instant elevenYearsAgo = ZonedDateTime.ofInstant(now, ZoneOffset.UTC).minusYears(11).toInstant();
        Instant oneYearAgo = ZonedDateTime.ofInstant(now, ZoneOffset.UTC).minusYears(1).toInstant();

        // Case 1: Deleted 11y ago, then re-imported and currently present in ingested_files
        fileRepo.save(new IngestedFileEntity("sha-reimported", "alive.pdf", "PDF", oneYearAgo, 5, "spectra_documents", 0.8));
        auditRepo.save(new AuditLogEntity("sha-reimported", AuditLogEntity.Action.DELETED, "ui", elevenYearsAgo, "{}"));
        auditRepo.save(new AuditLogEntity("sha-reimported", AuditLogEntity.Action.INGESTED, "ui", oneYearAgo, "{}"));

        // Case 2: Deleted 11y ago, re-imported, then deleted again 1y ago -> timer restarted
        auditRepo.save(new AuditLogEntity("sha-redeleted", AuditLogEntity.Action.DELETED, "ui", elevenYearsAgo, "{}"));
        auditRepo.save(new AuditLogEntity("sha-redeleted", AuditLogEntity.Action.INGESTED, "ui", oneYearAgo.minusSeconds(60), "{}"));
        auditRepo.save(new AuditLogEntity("sha-redeleted", AuditLogEntity.Action.DELETED, "ui", oneYearAgo, "{}"));

        // Case 3: Deleted 11y ago and never re-imported -> must be purged
        auditRepo.save(new AuditLogEntity("sha-expired", AuditLogEntity.Action.INGESTED, "ui", elevenYearsAgo.minusSeconds(60), "{}"));
        auditRepo.save(new AuditLogEntity("sha-expired", AuditLogEntity.Action.DELETED, "ui", elevenYearsAgo, "{}"));

        var svc = new GedAuditRetentionService(jdbcTemplate, propsWithYears(10), txManager, Clock.fixed(now, ZoneOffset.UTC));
        long deleted = svc.purgeExpiredAudits();

        assertThat(deleted).isEqualTo(2L);
        assertThat(auditRepo.findByDocumentSha256OrderByTimestampDesc("sha-reimported")).hasSize(2);
        assertThat(auditRepo.findByDocumentSha256OrderByTimestampDesc("sha-redeleted")).hasSize(3);
        assertThat(auditRepo.findByDocumentSha256OrderByTimestampDesc("sha-expired")).isEmpty();
    }

    @Test
    void batchPurge_200kExpiredDocumentsOnH2_completesFast() {
        Instant now = Instant.parse("2026-12-16T12:00:00Z");
        Timestamp expiredTs = Timestamp.from(ZonedDateTime.ofInstant(now, ZoneOffset.UTC).minusYears(11).toInstant());
        Timestamp recentTs = Timestamp.from(ZonedDateTime.ofInstant(now, ZoneOffset.UTC).minusYears(1).toInstant());

        // Bulk insert 200,000 expired DELETED rows + 100 recent rows via JDBC batch
        int totalExpired = 200_000;
        String sql = "INSERT INTO ged_audit_log (document_sha256, action, actor, timestamp, details) VALUES (?, ?, ?, ?, ?)";
        int chunkSize = 10_000;
        for (int start = 0; start < totalExpired; start += chunkSize) {
            List<Object[]> batch = new ArrayList<>(chunkSize);
            for (int i = start; i < start + chunkSize; i++) {
                batch.add(new Object[]{"sha-exp-" + i, "DELETED", "ui", expiredTs, "{}"});
            }
            jdbcTemplate.batchUpdate(sql, batch);
        }
        List<Object[]> recentBatch = new ArrayList<>(100);
        for (int i = 0; i < 100; i++) {
            recentBatch.add(new Object[]{"sha-rec-" + i, "DELETED", "ui", recentTs, "{}"});
        }
        jdbcTemplate.batchUpdate(sql, recentBatch);

        var svc = new GedAuditRetentionService(jdbcTemplate, propsWithYears(10), txManager, Clock.fixed(now, ZoneOffset.UTC));
        long t0 = System.nanoTime();
        long deleted = svc.purgeExpiredAudits();
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        System.out.printf("L1-2 H2 200k audit purge: deleted=%d in %d ms%n", deleted, elapsedMs);
        assertThat(deleted).isEqualTo(totalExpired);
        assertThat(auditRepo.count()).isEqualTo(100L);
        assertThat(elapsedMs).isLessThan(30_000L);
    }
}

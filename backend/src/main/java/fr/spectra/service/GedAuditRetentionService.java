package fr.spectra.service;

import fr.spectra.config.SpectraProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * P0-1 / L1-2 — Purge planifiée des entrées d'audit GED après expiration du délai de conservation.
 *
 * <p>Règles :
 * <ul>
 *   <li>Tant que la fiche existe dans {@code ingested_files}, tout l'historique est conservé.</li>
 *   <li>Après suppression, le délai (10 ans par défaut) part du dernier événement {@code DELETED}.</li>
 *   <li>{@code 0} désactive la purge (conservation illimitée) ; une valeur négative ou &gt; 1 000
 *       empêche le démarrage.</li>
 *   <li>Effacement par lots bornés par curseur sur la clé primaire + {@code batchUpdate} JDBC
 *       sans sous-requête sur la table effacée (performant sur H2 à 200 000 documents).</li>
 *   <li>Seul le nombre de lignes supprimées est journalisé, jamais d'identité documentaire.</li>
 * </ul>
 */
@Service
public class GedAuditRetentionService {

    private static final Logger log = LoggerFactory.getLogger(GedAuditRetentionService.class);
    static final int MAX_RETENTION_YEARS = 1000;
    static final int BATCH_SIZE = 2000;

    private static final String SQL_FIND_CANDIDATES = """
            SELECT id, document_sha256
            FROM ged_audit_log
            WHERE id > ? AND action = 'DELETED' AND timestamp < ?
            ORDER BY id ASC
            LIMIT ?
            """;

    private static final String SQL_FIND_EXISTING_DOCS =
            "SELECT sha256 FROM ingested_files WHERE sha256 = ANY(?)";

    private static final String SQL_FIND_RECENT_DELETIONS =
            "SELECT DISTINCT document_sha256 FROM ged_audit_log WHERE action = 'DELETED' AND document_sha256 = ANY(?) AND timestamp >= ?";

    private static final String SQL_DELETE_BY_SHA =
            "DELETE FROM ged_audit_log WHERE document_sha256 = ?";

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;
    private final int retentionYears;
    private final Clock clock;

    @Autowired
    public GedAuditRetentionService(JdbcTemplate jdbcTemplate,
                                    SpectraProperties properties,
                                    PlatformTransactionManager txManager) {
        this(jdbcTemplate, properties, txManager, Clock.systemUTC());
    }

    GedAuditRetentionService(JdbcTemplate jdbcTemplate,
                             SpectraProperties properties,
                             PlatformTransactionManager txManager,
                             Clock clock) {
        int years = properties != null && properties.ged() != null
                ? properties.ged().effectiveAuditRetentionYears() : 10;
        if (years < 0 || years > MAX_RETENTION_YEARS) {
            throw new IllegalArgumentException(
                    "spectra.ged.audit-retention-years must be between 0 and "
                            + MAX_RETENTION_YEARS + " (0 = unlimited), got: " + years);
        }
        this.jdbcTemplate = jdbcTemplate;
        this.txTemplate = new TransactionTemplate(txManager);
        this.retentionYears = years;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public int getRetentionYears() {
        return retentionYears;
    }

    @Scheduled(cron = "${spectra.ged.audit-retention-cron:0 50 3 * * *}")
    public long purgeExpiredAudits() {
        if (retentionYears == 0) {
            return 0L;
        }
        Instant cutoff = ZonedDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)
                .minusYears(retentionYears)
                .toInstant();
        Timestamp cutoffTs = Timestamp.from(cutoff);
        long totalDeleted = 0L;
        long lastId = 0L;

        while (true) {
            long[] maxIdHolder = {lastId};
            Set<String> candidateShas = new LinkedHashSet<>(BATCH_SIZE);
            int[] rowCount = {0};

            jdbcTemplate.query(SQL_FIND_CANDIDATES, rs -> {
                long id = rs.getLong(1);
                if (id > maxIdHolder[0]) {
                    maxIdHolder[0] = id;
                }
                String sha = rs.getString(2);
                if (sha != null && !sha.isBlank()) {
                    candidateShas.add(sha);
                }
                rowCount[0]++;
            }, lastId, cutoffTs, BATCH_SIZE);

            if (rowCount[0] == 0) {
                break;
            }
            lastId = maxIdHolder[0];

            if (!candidateShas.isEmpty()) {
                String[] shaArray = candidateShas.toArray(String[]::new);
                Set<String> stillPresent = new HashSet<>(
                        jdbcTemplate.queryForList(SQL_FIND_EXISTING_DOCS, String.class, (Object) shaArray));
                Set<String> reDeletedRecently = new HashSet<>(
                        jdbcTemplate.queryForList(SQL_FIND_RECENT_DELETIONS, String.class, (Object) shaArray, cutoffTs));

                List<String> eligible = new ArrayList<>(candidateShas.size());
                for (String sha : candidateShas) {
                    if (!stillPresent.contains(sha) && !reDeletedRecently.contains(sha)) {
                        eligible.add(sha);
                    }
                }
                if (!eligible.isEmpty()) {
                    Long deleted = txTemplate.execute(status -> {
                        int[][] counts = jdbcTemplate.batchUpdate(SQL_DELETE_BY_SHA, eligible, eligible.size(),
                                (ps, sha) -> ps.setString(1, sha));
                        long batchTotal = 0L;
                        for (int[] chunk : counts) {
                            for (int c : chunk) {
                                if (c > 0) batchTotal += c;
                            }
                        }
                        return batchTotal;
                    });
                    if (deleted != null) {
                        totalDeleted += deleted;
                    }
                }
            }

            if (rowCount[0] < BATCH_SIZE) {
                break;
            }
        }

        if (totalDeleted > 0) {
            log.info("Purge rétention audit GED : {} ligne(s) supprimée(s)", totalDeleted);
        }
        return totalDeleted;
    }
}

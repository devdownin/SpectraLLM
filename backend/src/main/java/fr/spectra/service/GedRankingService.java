package fr.spectra.service;

import fr.spectra.cleaning.CleaningFileEntity;
import fr.spectra.cleaning.CleaningFileRepository;
import fr.spectra.cleaning.CleaningModels;
import fr.spectra.cleaning.CleaningVersionFamilyEntity;
import fr.spectra.cleaning.CleaningVersionFamilyRepository;
import fr.spectra.cleaning.CleaningVersionMemberEntity;
import fr.spectra.cleaning.CleaningVersionMemberRepository;
import fr.spectra.persistence.AuditLogEntity;
import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.persistence.IngestedFileRepository;
import fr.spectra.util.AfterCommit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Signaux de classement tenus par la GED (version en vigueur, date d'effet, approbation) et bonus
 * de rang qu'ils donnent aux passages retrouvés.
 *
 * <p>Le bonus porte sur le <b>rang</b>, pas sur le score : {@code (1 + bonus) / (60 + rang)}, à la
 * manière du RRF. Il s'applique donc de la même façon après la fusion hybride, après le reranker
 * ou sur la seule recherche dense, sans calibrer des échelles de scores différentes. Avec un bonus
 * de 0,25, un passage de la version en vigueur gagne environ 15 rangs ; une ancienne version reste
 * trouvable quand elle est seule à répondre.</p>
 */
@Service
public class GedRankingService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(GedRankingService.class);

    private static final int RANK_K = 60;

    private final IngestedFileRepository documents;
    private final GedService ged;
    private final CleaningVersionFamilyRepository families;
    private final CleaningVersionMemberRepository members;
    private final CleaningFileRepository cleaningFiles;

    private boolean enabled;
    private double currentWeight = 0.25;
    private double approvedWeight = 0.10;
    private double freshnessWeight = 0.10;
    private double halfLifeDays = 365;
    private RagQueryCache ragQueryCache;
    private ChromaDbClient chromaDbClient;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRagQueryCache(RagQueryCache ragQueryCache) {
        this.ragQueryCache = ragQueryCache;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setChromaDbClient(ChromaDbClient chromaDbClient) {
        this.chromaDbClient = chromaDbClient;
    }

    private GedRankingPayloadSync payloadSync;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPayloadSync(GedRankingPayloadSync payloadSync) {
        this.payloadSync = payloadSync;
    }

    private boolean qdrantFormula;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void configureQdrantFormula(@Value("${spectra.ranking.qdrant-formula-enabled:false}") boolean qdrantFormula) {
        this.qdrantFormula = qdrantFormula;
    }

    /** Après le commit : un rollback ne doit pas laisser dans Qdrant un signal absent de la base. */
    private void syncToVectorStore(IngestedFileEntity doc) {
        if (chromaDbClient == null || doc == null) return;
        String collection = doc.getCollectionName();
        String sha = doc.getSha256();
        Boolean current = doc.getCurrentVersion();
        String approval = doc.getApprovalStatus() != null ? doc.getApprovalStatus().name() : null;
        LocalDate effective = doc.getEffectiveDate();
        AfterCommit.run(() -> {
            if (payloadSync != null) payloadSync.signalsChanged();
            try {
                chromaDbClient.syncRankingPayload(collection, sha, current, approval, effective);
            } catch (Exception e) {
                // Ne jamais faire échouer une mise à jour GED si le magasin vectoriel est indisponible.
                log.warn("Signaux GED de {} non synchronisés dans '{}', reprise planifiée : {}",
                        sha, collection, e.getMessage());
                if (payloadSync != null) payloadSync.requestResync();
            }
        });
    }

    public GedRankingService(IngestedFileRepository documents, GedService ged,
                             CleaningVersionFamilyRepository families, CleaningVersionMemberRepository members,
                             CleaningFileRepository cleaningFiles) {
        this.documents = documents;
        this.ged = ged;
        this.families = families;
        this.members = members;
        this.cleaningFiles = cleaningFiles;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void configure(@Value("${spectra.ranking.enabled:false}") boolean enabled,
                   @Value("${spectra.ranking.current-weight:0.25}") double currentWeight,
                   @Value("${spectra.ranking.approved-weight:0.10}") double approvedWeight,
                   @Value("${spectra.ranking.freshness-weight:0.10}") double freshnessWeight,
                   @Value("${spectra.ranking.freshness-half-life-days:365}") double halfLifeDays) {
        for (double w : new double[]{currentWeight, approvedWeight, freshnessWeight}) {
            if (!Double.isFinite(w) || w < 0 || w > 5) {
                throw new IllegalArgumentException("spectra.ranking weights must be between 0 and 5");
            }
        }
        if (!Double.isFinite(halfLifeDays) || halfLifeDays <= 0) {
            throw new IllegalArgumentException("spectra.ranking.freshness-half-life-days must be positive");
        }
        this.enabled = enabled;
        this.currentWeight = currentWeight;
        this.approvedWeight = approvedWeight;
        this.freshnessWeight = freshnessWeight;
        this.halfLifeDays = halfLifeDays;
    }

    public boolean enabled() {
        return enabled;
    }

    // ── Saisie dans la GED ──────────────────────────────────────────────────

    /** Remplace les trois signaux d'un document ; {@code null} efface le signal. */
    public record RankingUpdate(Boolean currentVersion, LocalDate effectiveDate,
                                IngestedFileEntity.ApprovalStatus approvalStatus) {}

    @Transactional
    public IngestedFileEntity update(String sha256, RankingUpdate update, String actor) {
        IngestedFileEntity doc = documents.findById(sha256)
                .orElseThrow(() -> new NoSuchElementException("Document introuvable : " + sha256));
        Map<String, String> details = new LinkedHashMap<>();
        if (!Objects.equals(doc.getCurrentVersion(), update.currentVersion())) {
            details.put("currentVersion", doc.getCurrentVersion() + " → " + update.currentVersion());
            doc.setCurrentVersion(update.currentVersion());
            doc.setVersionFamily(update.currentVersion() == null ? null : "manual");
        }
        if (!Objects.equals(doc.getEffectiveDate(), update.effectiveDate())) {
            details.put("effectiveDate", doc.getEffectiveDate() + " → " + update.effectiveDate());
            doc.setEffectiveDate(update.effectiveDate());
        }
        if (doc.getApprovalStatus() != update.approvalStatus()) {
            details.put("approvalStatus", doc.getApprovalStatus() + " → " + update.approvalStatus());
            doc.setApprovalStatus(update.approvalStatus());
        }
        if (!details.isEmpty()) {
            documents.save(doc);
            ged.audit(sha256, AuditLogEntity.Action.RANKING_CHANGED, actor, details);
            syncToVectorStore(doc);
            if (ragQueryCache != null) ragQueryCache.invalidateCollection(doc.getCollectionName());
        }
        return doc;
    }

    /** Résultat de l'application d'une famille de versions à la GED. */
    public record FamilyApplication(String family, List<String> current, List<String> previous,
                                    List<String> notInGed, List<String> unordered) {}

    /**
     * Reporte dans la GED la version en vigueur d'une famille Désherber <b>confirmée</b> : le membre
     * CURRENT devient version en vigueur, les membres OLD ne le sont plus. Les membres sans ordre et
     * les fichiers absents de la GED ne changent pas.
     */
    @Transactional
    public FamilyApplication applyVersionFamily(String scanId, long familyId, String actor) {
        CleaningVersionFamilyEntity family = families.findById(familyId)
                .filter(f -> f.getScanId().equals(scanId))
                .orElseThrow(() -> new NoSuchElementException("Famille introuvable : " + familyId));
        if (family.getUserStatus() != CleaningModels.FamilyUserStatus.CONFIRMED) {
            throw new IllegalStateException("La famille doit d'abord être confirmée dans Désherber");
        }
        List<CleaningVersionMemberEntity> rows = members.findByFamilyIdOrderByVersionRankAscIdAsc(familyId);
        if (rows.stream().noneMatch(m -> m.getRole() == CleaningModels.VersionRole.CURRENT)) {
            throw new IllegalStateException("La famille n'a pas de version actuelle désignée");
        }
        Map<Long, CleaningFileEntity> files = cleaningFiles.findAllById(
                        rows.stream().map(CleaningVersionMemberEntity::getFileId).toList()).stream()
                .collect(Collectors.toMap(CleaningFileEntity::getId, Function.identity()));
        String label = "cleaning:" + scanId + ":" + familyId;
        var current = new ArrayList<String>();
        var previous = new ArrayList<String>();
        var notInGed = new ArrayList<String>();
        var unordered = new ArrayList<String>();
        for (CleaningVersionMemberEntity member : rows) {
            CleaningFileEntity file = files.get(member.getFileId());
            String name = file == null ? "#" + member.getFileId() : file.getRelativePath();
            if (member.getRole() == CleaningModels.VersionRole.UNORDERED) {
                unordered.add(name);
                continue;
            }
            String sha = file == null ? null : file.getSha256();
            IngestedFileEntity doc = sha == null ? null : documents.findById(sha).orElse(null);
            if (doc == null) {
                notInGed.add(name);
                continue;
            }
            boolean isCurrent = member.getRole() == CleaningModels.VersionRole.CURRENT;
            if (!Objects.equals(doc.getCurrentVersion(), isCurrent) || !label.equals(doc.getVersionFamily())) {
                ged.audit(sha, AuditLogEntity.Action.RANKING_CHANGED, actor, Map.of(
                        "currentVersion", doc.getCurrentVersion() + " → " + isCurrent, "versionFamily", label));
                doc.setCurrentVersion(isCurrent);
                doc.setVersionFamily(label);
                documents.save(doc);
                syncToVectorStore(doc);
            }
            (isCurrent ? current : previous).add(sha);
        }
        if (ragQueryCache != null && (!current.isEmpty() || !previous.isEmpty())) {
            ragQueryCache.invalidateAll();
        }
        return new FamilyApplication(label, current, previous, notInGed, unordered);
    }

    // ── Bonus de rang ───────────────────────────────────────────────────────

    /**
     * Nouvel ordre des passages (indices dans {@code metadatas}), tri stable par
     * {@code (1 + bonus) / (60 + rang)}. Ordre inchangé si le bonus est désactivé ou si aucun
     * document des passages ne porte de signal.
     */
    public List<Integer> order(List<Map<String, String>> metadatas) {
        List<Integer> identity = IntStream.range(0, metadatas.size()).boxed().toList();
        if (!(enabled || qdrantFormula) || metadatas.size() < 2) return identity;
        List<String> shas = metadatas.stream().map(m -> m == null ? null : m.get("sha256"))
                .filter(Objects::nonNull).distinct().toList();
        if (shas.isEmpty()) return identity;
        Map<String, Double> bonus = new HashMap<>();
        LocalDate today = LocalDate.now();
        for (IngestedFileEntity doc : documents.findAllById(shas)) {
            double b = bonus(doc, today);
            if (b > 0) bonus.put(doc.getSha256(), b);
        }
        if (bonus.isEmpty()) return identity;
        double[] score = new double[metadatas.size()];
        for (int i = 0; i < score.length; i++) {
            Map<String, String> m = metadatas.get(i);
            double b = m == null ? 0 : bonus.getOrDefault(m.get("sha256"), 0.0);
            score[i] = (1 + b) / (RANK_K + i);
        }
        return identity.stream().sorted(Comparator.comparingDouble((Integer i) -> score[i]).reversed()).toList();
    }

    double bonus(IngestedFileEntity doc, LocalDate today) {
        double b = 0;
        if (Boolean.TRUE.equals(doc.getCurrentVersion())) b += currentWeight;
        if (doc.getApprovalStatus() == IngestedFileEntity.ApprovalStatus.APPROVED) b += approvedWeight;
        LocalDate effective = doc.getEffectiveDate();
        if (effective != null && !effective.isAfter(today)) {
            // Pas de bonus avant la date d'effet : un document pas encore applicable n'est pas « frais ».
            long age = ChronoUnit.DAYS.between(effective, today);
            b += freshnessWeight * Math.pow(0.5, age / halfLifeDays);
        }
        return b;
    }
}

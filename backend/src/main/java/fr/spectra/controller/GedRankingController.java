package fr.spectra.controller;

import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.service.GedRankingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;

/** Signaux de classement de la GED : version en vigueur, date d'effet, approbation. */
@RestController
@RequestMapping("/api/ged")
@Tag(name = "GED", description = "Gestion électronique des documents")
public class GedRankingController {

    private final GedRankingService ranking;

    public GedRankingController(GedRankingService ranking) {
        this.ranking = ranking;
    }

    /** Corps de {@code PUT /documents/{sha256}/ranking} ; un champ absent ou null efface le signal. */
    public record RankingRequest(Boolean currentVersion, String effectiveDate, String approvalStatus) {}

    @PutMapping("/documents/{sha256}/ranking")
    @Operation(summary = "Remplace les signaux de classement d'un document (version en vigueur, date d'effet, approbation)")
    public ResponseEntity<Map<String, Object>> update(@PathVariable String sha256,
                                                      @RequestParam(defaultValue = "api") String actor,
                                                      @RequestBody RankingRequest request) {
        try {
            LocalDate effective = request.effectiveDate() == null || request.effectiveDate().isBlank()
                    ? null : LocalDate.parse(request.effectiveDate().strip());
            IngestedFileEntity.ApprovalStatus approval = request.approvalStatus() == null
                    || request.approvalStatus().isBlank()
                    ? null : IngestedFileEntity.ApprovalStatus.valueOf(request.approvalStatus().strip().toUpperCase(Locale.ROOT));
            var doc = ranking.update(sha256,
                    new GedRankingService.RankingUpdate(request.currentVersion(), effective, approval), actor);
            return ResponseEntity.ok(sheet(doc));
        } catch (DateTimeParseException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "effectiveDate attendue au format AAAA-MM-JJ"));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "approvalStatus attendu : DRAFT ou APPROVED"));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        }
    }

    @PostMapping("/cleaning/scans/{scanId}/version-families/{familyId}/apply-to-ged")
    @Operation(summary = "Reporte dans la GED la version en vigueur d'une famille Désherber confirmée")
    public ResponseEntity<?> applyFamily(@PathVariable String scanId, @PathVariable long familyId,
                                         @RequestParam(defaultValue = "api") String actor) {
        try {
            return ResponseEntity.ok(ranking.applyVersionFamily(scanId, familyId, actor));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        }
    }

    static Map<String, Object> sheet(IngestedFileEntity doc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sha256", doc.getSha256());
        m.put("currentVersion", doc.getCurrentVersion());
        m.put("versionFamily", doc.getVersionFamily());
        m.put("effectiveDate", doc.getEffectiveDate() != null ? doc.getEffectiveDate().toString() : null);
        m.put("approvalStatus", doc.getApprovalStatus() != null ? doc.getApprovalStatus().name() : null);
        return m;
    }
}

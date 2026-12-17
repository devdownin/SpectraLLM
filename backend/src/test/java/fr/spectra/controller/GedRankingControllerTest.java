package fr.spectra.controller;

import fr.spectra.persistence.IngestedFileEntity;
import fr.spectra.service.GedRankingService;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.NoSuchElementException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GedRankingControllerTest {

    private final GedRankingService service = mock(GedRankingService.class);
    private final GedRankingController controller = new GedRankingController(service);

    @Test
    void miseAJourValideeEtConvertie() {
        IngestedFileEntity doc = new IngestedFileEntity("a", "a.pdf", "pdf", Instant.now(), 1, "c", null);
        doc.setApprovalStatus(IngestedFileEntity.ApprovalStatus.APPROVED);
        doc.setEffectiveDate(LocalDate.of(2026, 2, 1));
        when(service.update(eq("a"), any(), eq("ui"))).thenReturn(doc);

        var ok = controller.update("a", "ui", new GedRankingController.RankingRequest(true, "2026-02-01", "approved"));
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(ok.getBody()).containsEntry("approvalStatus", "APPROVED").containsEntry("effectiveDate", "2026-02-01");
        verify(service).update("a", new GedRankingService.RankingUpdate(true, LocalDate.of(2026, 2, 1),
                IngestedFileEntity.ApprovalStatus.APPROVED), "ui");

        assertThat(controller.update("a", "ui", new GedRankingController.RankingRequest(null, "01/02/2026", null))
                .getStatusCode().value()).isEqualTo(400);
        assertThat(controller.update("a", "ui", new GedRankingController.RankingRequest(null, null, "FINAL"))
                .getStatusCode().value()).isEqualTo(400);
        when(service.update(eq("z"), any(), anyString())).thenThrow(new NoSuchElementException());
        assertThat(controller.update("z", "ui", new GedRankingController.RankingRequest(null, "", " "))
                .getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void familleAppliqueeOuRefusee() {
        var result = new GedRankingService.FamilyApplication("cleaning:s:1", List.of("x"), List.of(), List.of(), List.of());
        when(service.applyVersionFamily("s", 1, "ui")).thenReturn(result);
        when(service.applyVersionFamily("s", 2, "ui")).thenThrow(new IllegalStateException("non confirmée"));
        when(service.applyVersionFamily("s", 3, "ui")).thenThrow(new NoSuchElementException());
        assertThat(controller.applyFamily("s", 1, "ui").getBody()).isEqualTo(result);
        assertThat(controller.applyFamily("s", 2, "ui").getStatusCode().value()).isEqualTo(409);
        assertThat(controller.applyFamily("s", 3, "ui").getStatusCode().value()).isEqualTo(404);
    }
}

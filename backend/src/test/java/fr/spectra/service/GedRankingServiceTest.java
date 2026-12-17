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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GedRankingServiceTest {

    private IngestedFileRepository documents;
    private GedService ged;
    private CleaningVersionFamilyRepository families;
    private CleaningVersionMemberRepository members;
    private CleaningFileRepository cleaningFiles;
    private GedRankingService service;

    @BeforeEach
    void setUp() {
        documents = mock(IngestedFileRepository.class);
        ged = mock(GedService.class);
        families = mock(CleaningVersionFamilyRepository.class);
        members = mock(CleaningVersionMemberRepository.class);
        cleaningFiles = mock(CleaningFileRepository.class);
        service = new GedRankingService(documents, ged, families, members, cleaningFiles);
        service.configure(true, 0.25, 0.10, 0.10, 365);
    }

    private static IngestedFileEntity doc(String sha) {
        return new IngestedFileEntity(sha, sha + ".pdf", "pdf", Instant.now(), 1, "c", null);
    }

    private static Map<String, String> meta(String sha) {
        return Map.of("sha256", sha);
    }

    @Test
    void bonusCumuleLesTroisSignaux() {
        LocalDate today = LocalDate.of(2026, 6, 1);
        IngestedFileEntity d = doc("a");
        assertThat(service.bonus(d, today)).isZero();
        d.setCurrentVersion(true);
        d.setApprovalStatus(IngestedFileEntity.ApprovalStatus.APPROVED);
        d.setEffectiveDate(today);
        assertThat(service.bonus(d, today)).isCloseTo(0.45, org.assertj.core.data.Offset.offset(1e-9));
        d.setEffectiveDate(today.minusDays(365));
        assertThat(service.bonus(d, today)).isCloseTo(0.40, org.assertj.core.data.Offset.offset(1e-9));
        // Date d'effet future : pas de bonus de fraîcheur.
        d.setEffectiveDate(today.plusDays(10));
        assertThat(service.bonus(d, today)).isCloseTo(0.35, org.assertj.core.data.Offset.offset(1e-9));
        d.setCurrentVersion(false);
        d.setApprovalStatus(IngestedFileEntity.ApprovalStatus.DRAFT);
        assertThat(service.bonus(d, today)).isZero();
    }

    @Test
    void versionEnVigueurRemonteDeQuelquesRangsSeulement() {
        IngestedFileEntity current = doc("new");
        current.setCurrentVersion(true);
        when(documents.findAllById(any())).thenReturn(List.of(current));
        // Passage de la version en vigueur au rang 5 : (1,25)/65 > 1/61 → passe devant les rangs 1 à 4.
        List<Map<String, String>> metas = List.of(meta("o1"), meta("o2"), meta("o3"), meta("o4"), meta("o5"), meta("new"));
        assertThat(service.order(metas)).containsExactly(5, 0, 1, 2, 3, 4);
        // Au rang 30 : (1,25)/90 ≈ 1/72 → il remonte vers le rang 12, pas en tête.
        List<Map<String, String>> far = new java.util.ArrayList<>();
        for (int i = 0; i < 30; i++) far.add(meta("x" + i));
        far.add(meta("new"));
        List<Integer> order = service.order(far);
        assertThat(order.indexOf(30)).isBetween(10, 20);
    }

    @Test
    void ordreInchangeSiDesactiveOuSansSignal() {
        List<Map<String, String>> metas = List.of(meta("a"), meta("b"));
        when(documents.findAllById(any())).thenReturn(List.of(doc("a"), doc("b")));
        assertThat(service.order(metas)).containsExactly(0, 1);
        service.configure(false, 0.25, 0.10, 0.10, 365);
        assertThat(service.order(List.of(meta("a"), meta("b")))).containsExactly(0, 1);
        verify(documents, org.mockito.Mockito.times(1)).findAllById(any());
    }

    @Test
    void poidsHorsBornesRefuses() {
        assertThatThrownBy(() -> service.configure(true, -1, 0, 0, 365)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.configure(true, 0, 0, 0, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void miseAJourAuditeeEtSansEffetSiIdentique() {
        IngestedFileEntity d = doc("a");
        when(documents.findById("a")).thenReturn(Optional.of(d));
        var update = new GedRankingService.RankingUpdate(true, LocalDate.of(2026, 1, 1),
                IngestedFileEntity.ApprovalStatus.APPROVED);
        service.update("a", update, "alice");
        assertThat(d.getCurrentVersion()).isTrue();
        assertThat(d.getVersionFamily()).isEqualTo("manual");
        verify(ged).audit(eq("a"), eq(AuditLogEntity.Action.RANKING_CHANGED), eq("alice"), anyMap());

        GedService ged2 = mock(GedService.class);
        new GedRankingService(documents, ged2, families, members, cleaningFiles).update("a", update, "alice");
        verify(ged2, never()).audit(any(), any(), any(), anyMap());
    }

    @Test
    void familleNonConfirmeeRefusee() {
        CleaningVersionFamilyEntity family = mock(CleaningVersionFamilyEntity.class);
        when(family.getScanId()).thenReturn("s1");
        when(family.getUserStatus()).thenReturn(CleaningModels.FamilyUserStatus.PENDING);
        when(families.findById(7L)).thenReturn(Optional.of(family));
        assertThatThrownBy(() -> service.applyVersionFamily("s1", 7L, "bob"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.applyVersionFamily("autre", 7L, "bob"))
                .isInstanceOf(java.util.NoSuchElementException.class);
    }

    @Test
    void familleConfirmeeReporteeDansLaGed() {
        CleaningVersionFamilyEntity family = mock(CleaningVersionFamilyEntity.class);
        when(family.getScanId()).thenReturn("s1");
        when(family.getUserStatus()).thenReturn(CleaningModels.FamilyUserStatus.CONFIRMED);
        when(families.findById(7L)).thenReturn(Optional.of(family));
        List<CleaningVersionMemberEntity> rows = List.of(
                member(1L, CleaningModels.VersionRole.CURRENT),
                member(2L, CleaningModels.VersionRole.OLD),
                member(3L, CleaningModels.VersionRole.OLD),
                member(4L, CleaningModels.VersionRole.UNORDERED));
        when(members.findByFamilyIdOrderByVersionRankAscIdAsc(7L)).thenReturn(rows);
        List<CleaningFileEntity> files = List.of(
                file(1L, "v2.pdf", "sha-v2"), file(2L, "v1.pdf", "sha-v1"),
                file(3L, "v0.pdf", "sha-absent"), file(4L, "brouillon.pdf", "sha-x"));
        when(cleaningFiles.findAllById(any())).thenReturn(files);
        IngestedFileEntity v2 = doc("sha-v2");
        IngestedFileEntity v1 = doc("sha-v1");
        when(documents.findById("sha-v2")).thenReturn(Optional.of(v2));
        when(documents.findById("sha-v1")).thenReturn(Optional.of(v1));
        when(documents.findById("sha-absent")).thenReturn(Optional.empty());

        var result = service.applyVersionFamily("s1", 7L, "bob");

        assertThat(result.family()).isEqualTo("cleaning:s1:7");
        assertThat(result.current()).containsExactly("sha-v2");
        assertThat(result.previous()).containsExactly("sha-v1");
        assertThat(result.notInGed()).containsExactly("v0.pdf");
        assertThat(result.unordered()).containsExactly("brouillon.pdf");
        assertThat(v2.getCurrentVersion()).isTrue();
        assertThat(v1.getCurrentVersion()).isFalse();
        assertThat(v1.getVersionFamily()).isEqualTo("cleaning:s1:7");
        verify(documents, never()).findById("sha-x");
    }

    private static CleaningVersionMemberEntity member(long fileId, CleaningModels.VersionRole role) {
        CleaningVersionMemberEntity m = mock(CleaningVersionMemberEntity.class);
        when(m.getFileId()).thenReturn(fileId);
        when(m.getRole()).thenReturn(role);
        return m;
    }

    private static CleaningFileEntity file(long id, String path, String sha) {
        CleaningFileEntity f = mock(CleaningFileEntity.class);
        when(f.getId()).thenReturn(id);
        when(f.getRelativePath()).thenReturn(path);
        when(f.getSha256()).thenReturn(sha);
        return f;
    }
}

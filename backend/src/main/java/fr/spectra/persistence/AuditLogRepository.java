package fr.spectra.persistence;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface AuditLogRepository extends JpaRepository<AuditLogEntity, Long> {

    List<AuditLogEntity> findByDocumentSha256OrderByTimestampDesc(String documentSha256);

    /** Suppression en masse côté SQL (index idx_ged_audit_sha256) — pas de chargement d'entités. */
    @Modifying
    @Query("DELETE FROM AuditLogEntity a WHERE a.documentSha256 = :sha256")
    void deleteByDocumentSha256(@Param("sha256") String sha256);

    /** Suppression par lot (P0-1 / L1-2) : évite toute sous-requête sur la table effacée. */
    @Modifying
    @Query("DELETE FROM AuditLogEntity a WHERE a.documentSha256 IN :sha256s")
    int deleteByDocumentSha256In(@Param("sha256s") Collection<String> sha256s);

    /** Journal des suppressions (L1-3), paginé du plus récent au plus ancien. */
    Page<AuditLogEntity> findByActionOrderByTimestampDescIdDesc(AuditLogEntity.Action action, Pageable pageable);

    /** Recherche paginée dans le journal des suppressions (par empreinte ou détails/nom de fichier). */
    @Query("""
            SELECT a FROM AuditLogEntity a
            WHERE a.action = :action
              AND (LOWER(a.documentSha256) LIKE :pattern ESCAPE '\\'
                   OR LOWER(COALESCE(a.details, '')) LIKE :pattern ESCAPE '\\')
            ORDER BY a.timestamp DESC, a.id DESC
            """)
    Page<AuditLogEntity> searchByAction(
            @Param("action") AuditLogEntity.Action action,
            @Param("pattern") String pattern,
            Pageable pageable);
}

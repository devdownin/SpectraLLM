package fr.spectra.cleaning;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface CleaningDecisionRepository extends JpaRepository<CleaningDecisionEntity, Long> {

    List<CleaningDecisionEntity> findByRealPath(String realPath);

    List<CleaningDecisionEntity> findByRealPathIn(Collection<String> realPaths);

    List<CleaningDecisionEntity> findByDecisionAndRealPathIn(CleaningModels.HumanDecision decision,
                                                             Collection<String> realPaths);

    /** {@code needle} : motif LIKE en minuscules, « % » pour tout garder. */
    @Query("""
            SELECT d FROM CleaningDecisionEntity d
            WHERE (:decision IS NULL OR d.decision = :decision)
              AND (LOWER(d.realPath) LIKE :needle ESCAPE '\\'
                   OR LOWER(COALESCE(d.targetRealPath, '')) LIKE :needle ESCAPE '\\'
                   OR LOWER(COALESCE(d.familyLabel, '')) LIKE :needle ESCAPE '\\'
                   OR LOWER(COALESCE(d.reason, '')) LIKE :needle ESCAPE '\\'
                   OR LOWER(d.actor) LIKE :needle ESCAPE '\\'
                   OR d.sha256 LIKE :needle ESCAPE '\\')
            ORDER BY d.decidedAt DESC, d.id DESC
            """)
    Page<CleaningDecisionEntity> search(@Param("decision") CleaningModels.HumanDecision decision,
                                        @Param("needle") String needle,
                                        Pageable pageable);

    void deleteByRealPathInAndDecisionIn(Collection<String> realPaths,
                                         Collection<CleaningModels.HumanDecision> decisions);
}

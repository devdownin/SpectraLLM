package fr.spectra.cleaning;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface CleaningDecisionRepository extends JpaRepository<CleaningDecisionEntity, Long> {

    List<CleaningDecisionEntity> findByRealPath(String realPath);

    List<CleaningDecisionEntity> findByRealPathIn(Collection<String> realPaths);

    List<CleaningDecisionEntity> findByDecisionAndRealPathIn(CleaningModels.HumanDecision decision,
                                                             Collection<String> realPaths);

    Page<CleaningDecisionEntity> findAllByOrderByDecidedAtDesc(Pageable pageable);

    Page<CleaningDecisionEntity> findByDecisionOrderByDecidedAtDesc(CleaningModels.HumanDecision decision,
                                                                    Pageable pageable);

    void deleteByRealPathInAndDecisionIn(Collection<String> realPaths,
                                         Collection<CleaningModels.HumanDecision> decisions);
}

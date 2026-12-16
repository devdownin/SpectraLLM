package fr.spectra.cleaning;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

public interface CleaningScanRepository extends JpaRepository<CleaningScanEntity, String> {

    Page<CleaningScanEntity> findAllByOrderByCreatedAtDesc(Pageable pageable);

    List<CleaningScanEntity> findByStatusIn(Collection<CleaningModels.ScanStatus> statuses);

    List<CleaningScanEntity> findTop20ByOrderByCreatedAtDesc();

    List<CleaningScanEntity> findByCreatedAtBeforeAndStatusNotIn(
            Instant cutoff, Collection<CleaningModels.ScanStatus> excludedStatuses);
}

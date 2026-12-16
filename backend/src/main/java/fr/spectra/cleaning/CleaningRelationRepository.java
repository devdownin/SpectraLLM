package fr.spectra.cleaning;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface CleaningRelationRepository extends JpaRepository<CleaningRelationEntity, Long> {
    List<CleaningRelationEntity> findByScanId(String scanId);
    long countByScanId(String scanId);
}

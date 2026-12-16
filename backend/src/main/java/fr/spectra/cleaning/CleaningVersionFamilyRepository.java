package fr.spectra.cleaning;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface CleaningVersionFamilyRepository extends JpaRepository<CleaningVersionFamilyEntity, Long> {
    List<CleaningVersionFamilyEntity> findByScanId(String scanId);
    Optional<CleaningVersionFamilyEntity> findByIdAndScanId(Long id, String scanId);
}

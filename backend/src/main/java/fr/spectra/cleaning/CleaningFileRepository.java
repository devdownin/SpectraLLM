package fr.spectra.cleaning;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface CleaningFileRepository extends JpaRepository<CleaningFileEntity, Long> {

    long countByScanId(String scanId);

    List<CleaningFileEntity> findByScanIdAndSha256OrderByIdAsc(String scanId, String sha256);
}

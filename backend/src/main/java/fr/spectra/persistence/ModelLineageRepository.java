package fr.spectra.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ModelLineageRepository extends JpaRepository<ModelLineageEntity, String> {

    List<ModelLineageEntity> findByModelNameOrderByVersionDesc(String modelName);

    Optional<ModelLineageEntity> findTopByModelNameOrderByVersionDesc(String modelName);

    Optional<ModelLineageEntity> findByJobId(String jobId);

    List<ModelLineageEntity> findAllByOrderByCreatedAtDesc();
}

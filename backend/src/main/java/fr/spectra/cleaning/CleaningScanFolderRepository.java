package fr.spectra.cleaning;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface CleaningScanFolderRepository extends JpaRepository<CleaningScanFolderEntity, Long> {

    List<CleaningScanFolderEntity> findByScanIdOrderByPositionAsc(String scanId);

    @Modifying
    @Query("DELETE FROM CleaningScanFolderEntity f WHERE f.scanId = :scanId")
    int deleteByScanId(@Param("scanId") String scanId);
}

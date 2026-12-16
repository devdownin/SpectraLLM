package fr.spectra.cleaning;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface CleaningVersionMemberRepository extends JpaRepository<CleaningVersionMemberEntity, Long> {
    List<CleaningVersionMemberEntity> findByFamilyIdOrderByVersionRankAscIdAsc(Long familyId);
    List<CleaningVersionMemberEntity> findByScanId(String scanId);
}

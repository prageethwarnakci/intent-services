package com.intentplatform.intentdefinitionms.persistence;

import jakarta.persistence.LockModeType;
import java.math.BigInteger;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Reads and locks the major tracks. A create takes the create lock on the plain id first and a
 * track row second, always in that order, so that creates of one track serialise without deadlock.
 */
public interface NaasMajorTrackRepository extends JpaRepository<NaasMajorTrack, String> {

  Optional<NaasMajorTrack> findByNaasId(String naasId);

  /** The track of a {@code naasId} under a write lock that is held until the transaction ends. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select t from NaasMajorTrack t where t.naasId = :naasId")
  Optional<NaasMajorTrack> findByNaasIdForUpdate(@Param("naasId") String naasId);

  Optional<NaasMajorTrack> findBySpecKeyAndNaasMajorVersion(
      String specKey, BigInteger naasMajorVersion);

  /** The highest major any track of the {@code specKey} has ever had, whatever became of it. */
  @Query("select max(t.naasMajorVersion) from NaasMajorTrack t where t.specKey = :specKey")
  Optional<BigInteger> findHighestNaasMajorVersion(@Param("specKey") String specKey);
}

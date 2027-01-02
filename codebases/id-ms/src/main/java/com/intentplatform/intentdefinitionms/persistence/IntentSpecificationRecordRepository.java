package com.intentplatform.intentdefinitionms.persistence;

import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface IntentSpecificationRecordRepository
    extends JpaRepository<IntentSpecificationRecord, String>,
        JpaSpecificationExecutor<IntentSpecificationRecord>,
        VisibleSpecificationQueries {

  Optional<IntentSpecificationRecord> findFirstBySpecIdAndLifecycleStatusOrderByActivatedAtDesc(
      String specId, SpecificationLifecycleStatus lifecycleStatus);

  Optional<IntentSpecificationRecord> findFirstBySpecKeyAndLifecycleStatusOrderByActivatedAtDesc(
      String specKey, SpecificationLifecycleStatus lifecycleStatus);

  Optional<IntentSpecificationRecord> findBySpecIdAndVersionAndLifecycleStatusIn(
      String specId, String version, Collection<SpecificationLifecycleStatus> lifecycleStatuses);

  Optional<IntentSpecificationRecord> findByDraftId(String draftId);

  List<IntentSpecificationRecord> findBySpecKeyOrderByCreatedAtAsc(String specKey);

  boolean existsBySpecId(String specId);

  boolean existsBySpecIdAndVersion(String specId, String version);

  boolean existsBySpecIdAndLifecycleStatus(String specId, SpecificationLifecycleStatus status);

  long countBySpecIdAndLifecycleStatus(String specId, SpecificationLifecycleStatus status);

  /**
   * The keys of the rows with the given draft id, read without a lock and without loading the row
   * into the persistence context. The group binding reads the key this way before a write takes its
   * locks; a scalar read leaves nothing for the later locking read to reuse, so that read still
   * sees the current row.
   */
  @Query("select r.specKey from IntentSpecificationRecord r where r.draftId = :draftId")
  List<String> findSpecKeysByDraftId(@Param("draftId") String draftId);

  /** As {@link #findSpecKeysByDraftId} for every row that shares the given resolved id. */
  @Query("select distinct r.specKey from IntentSpecificationRecord r where r.specId = :specId")
  List<String> findSpecKeysBySpecId(@Param("specId") String specId);

  /**
   * Locks, in primary-key order, every row that shares the resolved id or the specKey of the given
   * draft, including the draft itself. Activation takes this single lock before any other row lock
   * so that activations for one resolved id serialize and always acquire rows in the same order.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "select r from IntentSpecificationRecord r"
          + " where r.specId = (select d.specId from IntentSpecificationRecord d"
          + " where d.draftId = :draftId)"
          + " or r.specKey = (select d.specKey from IntentSpecificationRecord d"
          + " where d.draftId = :draftId)"
          + " order by r.draftId asc")
  List<IntentSpecificationRecord> findActivationScopeForUpdate(@Param("draftId") String draftId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select r from IntentSpecificationRecord r where r.draftId = :draftId")
  Optional<IntentSpecificationRecord> findByDraftIdForUpdate(@Param("draftId") String draftId);

  /**
   * Locks, in primary-key order, every row for the given resolved id regardless of lifecycle
   * status. Retirement takes this lock instead of one scoped to {@code lifecycleStatus = ACTIVE}
   * because a concurrent activation may promote a different, already-existing row to ACTIVE while
   * this transaction blocks on the previous ACTIVE row: PostgreSQL's post-unblock EvalPlanQual
   * recheck only re-evaluates the row it blocked on, so a status-filtered lock would come back
   * empty after that race instead of surfacing the row that replaced it.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "select r from IntentSpecificationRecord r where r.specId = :specId order by r.draftId asc")
  List<IntentSpecificationRecord> findAllBySpecIdForUpdate(@Param("specId") String specId);
}

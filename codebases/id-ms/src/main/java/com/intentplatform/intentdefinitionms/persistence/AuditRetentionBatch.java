package com.intentplatform.intentdefinitionms.persistence;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.OptionalLong;
import java.util.concurrent.locks.ReentrantLock;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Deletes one batch of expired audit rows in a transaction of its own, and reads what the dry run
 * and the table-size meter need. It is a bean apart from {@link AuditRetentionJob} on purpose, as
 * {@link WebhookDeliveryClaimService} is apart from the relay: Spring's {@code @Transactional}
 * proxy applies only to a call that arrives from another bean, so the job's call of {@link
 * #deleteBatch} runs in its own transaction, and a failed batch rolls back alone.
 *
 * <p>Each batch first tries a lock without waiting, so that at most one purge batch runs at a time
 * across replicas. On PostgreSQL it is a transaction-scoped advisory lock, which the database
 * releases on commit, on rollback and when the connection is lost, so a pooled connection can never
 * keep it. On the embedded database, which serves one process, it is a lock of the process that is
 * released when the transaction completes. The lock covers one batch, not a run.
 *
 * <p>Every value reaches the database as a statement parameter. The cutoff is bound as an {@link
 * Instant} through Hibernate, the path that wrote the {@code audit_timestamp} of each row, so the
 * cutoff names the same instant the rows were written with whatever the time zone of the JVM or of
 * the database session. This class and {@link AuditRetentionJob} are the only code that deletes
 * audit rows, which keeps the table append-only between purges.
 */
@Component
public class AuditRetentionBatch {

  /**
   * The lock that stands in for the advisory lock when the database is not PostgreSQL. A batch
   * tries it without waiting and releases it when its transaction completes.
   */
  static final ReentrantLock PROCESS_LOCK = new ReentrantLock();

  private static final String POSTGRESQL = "PostgreSQL";

  private static final String TRY_ADVISORY_LOCK =
      "select pg_try_advisory_xact_lock(hashtextextended('id_ms_audit_purge', 0))";

  private static final String TABLE_SIZE = "select pg_total_relation_size('id_ms_audit')";

  /**
   * The decision and operation terms of the allowed-read class: a {@code GET} or {@code HEAD}
   * record whose decision is {@code ALLOW} or {@code OBSERVE_ALLOW}. A record's {@code operation}
   * starts with its method and a space. These are exactly the terms of the partial index on {@code
   * audit_timestamp}.
   */
  private static final String ALLOWED_READ =
      " and decision in ('ALLOW', 'OBSERVE_ALLOW')"
          + " and (operation like 'GET %' or operation like 'HEAD %')";

  /**
   * The result term of the allowed-read class: a read that was refused after an allow decision is a
   * governance row. It follows the index terms, so the query still implies the index predicate and
   * the partial index serves it, the result being checked on the rows the index returns.
   */
  private static final String SUCCESS_ONLY = " and result = 'SUCCESS'";

  private static final String EXPIRED_IDS =
      "select audit_id from id_ms_audit where audit_timestamp < :cutoff";

  private static final String OLDEST_FIRST = " order by audit_timestamp limit :batchSize";

  private static final String DELETE_ANY_BATCH =
      "delete from id_ms_audit where audit_id in (" + EXPIRED_IDS + OLDEST_FIRST + ")";

  private static final String DELETE_ALLOWED_READ_BATCH =
      "delete from id_ms_audit where audit_id in ("
          + EXPIRED_IDS
          + ALLOWED_READ
          + SUCCESS_ONLY
          + OLDEST_FIRST
          + ")";

  private static final String COUNT_ANY =
      "select count(*) from id_ms_audit where audit_timestamp < :cutoff";

  private static final String COUNT_ALLOWED_READ = COUNT_ANY + ALLOWED_READ + SUCCESS_ONLY;

  /**
   * What a dry run found.
   *
   * @param acquired {@code false} when another replica or thread holds the purge lock: nothing was
   *     counted and the run ends without a failure
   * @param allowedRead the rows the allowed-read step would delete
   * @param governance the rows the governance step would delete, disjoint from the allowed reads
   */
  public record Counts(boolean acquired, long allowedRead, long governance) {

    static final Counts NOT_ACQUIRED = new Counts(false, 0, 0);
  }

  /**
   * What a batch did.
   *
   * @param acquired {@code false} when another replica or thread holds the purge lock: the batch
   *     deleted nothing and the run ends without a failure
   * @param deleted the rows the batch deleted
   */
  public record Result(boolean acquired, int deleted) {

    static final Result NOT_ACQUIRED = new Result(false, 0);
  }

  @PersistenceContext private EntityManager entityManager;

  private final DataSource dataSource;

  private volatile Boolean postgres;

  public AuditRetentionBatch(DataSource dataSource) {
    this.dataSource = dataSource;
  }

  /**
   * Deletes up to {@code batchSize} of the oldest rows older than {@code cutoff}, only the
   * allowed-read rows when {@code allowedReadOnly} is set, and commits them before it returns. When
   * the purge lock is held elsewhere it deletes nothing and says so in the result.
   */
  @Transactional
  public Result deleteBatch(Instant cutoff, boolean allowedReadOnly, int batchSize) {
    if (!tryLock()) {
      return Result.NOT_ACQUIRED;
    }
    int deleted =
        entityManager
            .createNativeQuery(allowedReadOnly ? DELETE_ALLOWED_READ_BATCH : DELETE_ANY_BATCH)
            .setParameter("cutoff", cutoff)
            .setParameter("batchSize", batchSize)
            .executeUpdate();
    return new Result(true, deleted);
  }

  /**
   * The dry run: counts the rows each step would delete, the classes disjoint, in one transaction
   * that first tries the purge lock as a batch does. It deletes nothing. When the lock is held
   * elsewhere it counts nothing and says so in the result. The governance count subtracts the
   * allowed reads from the rows past the governance cutoff, and does not negate the allowed-read
   * predicate, because the negation is null for a row whose decision is null, and that row is a
   * governance row.
   */
  @Transactional
  public Counts countEligible(Instant allowedReadCutoff, Instant governanceCutoff) {
    if (!tryLock()) {
      return Counts.NOT_ACQUIRED;
    }
    long allowedRead = countExpired(allowedReadCutoff, true);
    long expired = countExpired(governanceCutoff, false);
    long expiredAllowedReads = countExpired(governanceCutoff, true);
    // Another replica may delete rows between the counts.
    return new Counts(true, allowedRead, Math.max(0, expired - expiredAllowedReads));
  }

  private long countExpired(Instant cutoff, boolean allowedReadOnly) {
    Number count =
        (Number)
            entityManager
                .createNativeQuery(allowedReadOnly ? COUNT_ALLOWED_READ : COUNT_ANY)
                .setParameter("cutoff", cutoff)
                .getSingleResult();
    return count.longValue();
  }

  /**
   * The size of the audit table with its indexes, or empty when the database is not PostgreSQL,
   * which has no function for it.
   */
  public OptionalLong tableSizeBytes() {
    if (!isPostgres()) {
      return OptionalLong.empty();
    }
    Number bytes = (Number) entityManager.createNativeQuery(TABLE_SIZE).getSingleResult();
    return OptionalLong.of(bytes.longValue());
  }

  private boolean tryLock() {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("The audit purge batch needs an active transaction");
    }
    if (isPostgres()) {
      return Boolean.TRUE.equals(
          entityManager.createNativeQuery(TRY_ADVISORY_LOCK).getSingleResult());
    }
    if (!PROCESS_LOCK.tryLock()) {
      return false;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            PROCESS_LOCK.unlock();
          }
        });
    return true;
  }

  /**
   * Whether the database is PostgreSQL, read once from the driver. It is read from the data source
   * and not from the session of an entity manager, because the dry run and the size read run
   * outside a transaction, where the shared entity manager would hand back a session that is
   * already closed.
   */
  private boolean isPostgres() {
    Boolean known = postgres;
    if (known == null) {
      try (Connection connection = dataSource.getConnection()) {
        known = POSTGRESQL.equalsIgnoreCase(connection.getMetaData().getDatabaseProductName());
      } catch (SQLException failure) {
        throw new IllegalStateException("The database product could not be read", failure);
      }
      postgres = known;
    }
    return known;
  }
}

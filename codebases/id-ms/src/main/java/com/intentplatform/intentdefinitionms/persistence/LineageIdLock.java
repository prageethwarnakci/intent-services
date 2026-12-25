package com.intentplatform.intentdefinitionms.persistence;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.concurrent.locks.ReentrantLock;
import org.hibernate.JDBCException;
import org.hibernate.Session;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Serialises the choice of a new lineage's id among the transactions that create a draft of keys
 * deriving the same plain id, until each of them commits or rolls back. A first draft has no row to
 * lock, so the lock is held on the plain id itself: on PostgreSQL a transaction-scoped advisory
 * lock, which every instance of the service shares through the database; on H2, which has no
 * advisory lock and serves only an embedded single-process database, a lock in this process
 * released when the transaction completes. Under read committed, a create that waited reads the
 * rows the previous holder committed before it chooses.
 */
@Component
public class LineageIdLock {

  private static final String POSTGRESQL = "PostgreSQL";
  private static final String ADVISORY_LOCK =
      "select pg_advisory_xact_lock(hashtextextended(?, 0))";
  private static final String LOCK_NOT_AVAILABLE = "55P03";
  private static final int LOCAL_STRIPES = 64;

  private final ReentrantLock[] localLocks = new ReentrantLock[LOCAL_STRIPES];

  @PersistenceContext private EntityManager entityManager;

  private volatile Boolean postgres;

  public LineageIdLock() {
    for (int stripe = 0; stripe < LOCAL_STRIPES; stripe++) {
      localLocks[stripe] = new ReentrantLock();
    }
  }

  /**
   * Locks the given plain id until the current transaction completes. A wait that PostgreSQL ends
   * with its lock timeout is thrown as a {@link CannotAcquireLockException}, a lost lock.
   */
  public void lock(String plainId) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("The lineage id lock needs an active transaction");
    }
    Session session = entityManager.unwrap(Session.class);
    if (isPostgres(session)) {
      try {
        session.doWork(
            connection -> {
              try (PreparedStatement statement = connection.prepareStatement(ADVISORY_LOCK)) {
                statement.setString(1, plainId);
                statement.execute();
              }
            });
      } catch (Exception failure) {
        // This component is not a repository, so Spring does not translate what its statement
        // throws. Hibernate gives the lock timeout (55P03) a LockTimeoutException, a subclass of
        // the LockAcquisitionException it gives a deadlock victim (40P01), so the failure is told
        // apart by its SQLState and not by its class; every other failure is rethrown as it is.
        if (isLockNotAvailable(failure)) {
          throw new CannotAcquireLockException(
              "The wait for the lineage id lock exceeded the lock timeout", failure);
        }
        throw failure;
      }
      return;
    }
    ReentrantLock localLock = localLocks[Math.floorMod(plainId.hashCode(), LOCAL_STRIPES)];
    localLock.lock();
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            localLock.unlock();
          }
        });
  }

  private static boolean isLockNotAvailable(Exception failure) {
    if (failure instanceof JDBCException jdbcException) {
      return LOCK_NOT_AVAILABLE.equals(jdbcException.getSQLState());
    }
    return failure instanceof SQLException sqlException
        && LOCK_NOT_AVAILABLE.equals(sqlException.getSQLState());
  }

  private boolean isPostgres(Session session) {
    Boolean known = postgres;
    if (known == null) {
      known =
          session.doReturningWork(
              connection ->
                  POSTGRESQL.equalsIgnoreCase(connection.getMetaData().getDatabaseProductName()));
      postgres = known;
    }
    return known;
  }
}

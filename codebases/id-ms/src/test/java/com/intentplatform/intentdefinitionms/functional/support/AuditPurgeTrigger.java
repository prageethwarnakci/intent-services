package com.intentplatform.intentdefinitionms.functional.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.api.Trigger;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * A statement-level H2 trigger on the delete of {@code id_ms_audit}, which a purge test uses to see
 * and to steer the batches of the audit retention purge: one purge batch is one {@code delete}
 * statement, so the trigger fires once per batch, after the rows are deleted and before the batch's
 * transaction ends. It can count the statements, make the Nth one fail (the database then refuses
 * the batch, with the rows it deleted still uncommitted, so the rollback is real), or pause the Nth
 * one until the test releases it (the batch then holds its transaction open).
 *
 * <p>H2 creates the trigger object itself from the class name, so its controls are static. A test
 * installs it with {@link #install}, which clears the controls, and removes it with {@link
 * #uninstall}, whatever the outcome. Test classes run one after the other, so the static state is
 * never shared by two tests at once. H2 in PostgreSQL mode, so this is a test of the service's
 * handling of a refused or slow batch, not of the production database.
 */
public final class AuditPurgeTrigger implements Trigger {

  private static final String NAME = "audit_purge_probe";
  private static final long PAUSE_LIMIT_SECONDS = 60;

  private static final AtomicInteger STATEMENTS = new AtomicInteger();
  private static volatile int failOn;
  private static volatile int pauseOn;
  private static volatile CountDownLatch entered = new CountDownLatch(1);
  private static volatile CountDownLatch released = new CountDownLatch(1);

  /** Installs the trigger on {@code id_ms_audit} and clears its controls. */
  public static void install(JdbcTemplate jdbc) {
    jdbc.execute("drop trigger if exists " + NAME);
    reset();
    jdbc.execute(
        "create trigger "
            + NAME
            + " after delete on id_ms_audit call \""
            + AuditPurgeTrigger.class.getName()
            + "\"");
  }

  /** Removes the trigger, lets a paused statement go and clears the controls. */
  public static void uninstall(JdbcTemplate jdbc) {
    release();
    jdbc.execute("drop trigger if exists " + NAME);
    reset();
  }

  /** The Nth delete statement since {@link #install} fails; 0 means none. */
  public static void failOnStatement(int statementNumber) {
    failOn = statementNumber;
  }

  /** The Nth delete statement since {@link #install} waits for {@link #release()}; 0 means none. */
  public static void pauseOnStatement(int statementNumber) {
    pauseOn = statementNumber;
  }

  /** The number of delete statements on {@code id_ms_audit} seen since {@link #install}. */
  public static int statements() {
    return STATEMENTS.get();
  }

  /** Waits until a statement is paused, which means the batch holds its transaction open. */
  public static boolean awaitPaused(long seconds) throws InterruptedException {
    return entered.await(seconds, TimeUnit.SECONDS);
  }

  /** Lets the paused statement go on. Safe to call when nothing is paused. */
  public static void release() {
    released.countDown();
  }

  private static void reset() {
    STATEMENTS.set(0);
    failOn = 0;
    pauseOn = 0;
    entered = new CountDownLatch(1);
    released = new CountDownLatch(1);
  }

  @Override
  public void fire(Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
    int number = STATEMENTS.incrementAndGet();
    if (number == pauseOn) {
      entered.countDown();
      try {
        if (!released.await(PAUSE_LIMIT_SECONDS, TimeUnit.SECONDS)) {
          throw new SQLException("the test did not release the paused purge batch", "HY000");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new SQLException("interrupted while the purge batch was paused", "HY000");
      }
    }
    if (number == failOn) {
      throw new SQLException("the audit store refuses this purge batch", "HY000");
    }
  }
}

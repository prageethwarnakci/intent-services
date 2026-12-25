package com.intentplatform.intentintelligencems.resolution;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

class ResolutionLeaseTest extends ResolutionDatabaseTestSupport {

  @Autowired DataSource dataSource;
  @Autowired PlatformTransactionManager transactionManager;

  private static boolean isTrue(String condition, String intentId) {
    return sql()
        .queryForObject(
            "select " + condition + " from intent_resolution_state where intent_id = ?",
            Boolean.class,
            intentId);
  }

  @Test
  void claimReturnsTheStoredRowWithALeaseAndTheNextToken() {
    String intentId = recordedIntent();

    Claim claim = claimed(intentId);

    assertThat(claim.intentId()).isEqualTo(intentId);
    assertThat(claim.state()).isEqualTo("pending");
    assertThat(claim.adapterId()).isNull();
    assertThat(claim.admittedHeaders()).isEqualTo(HEADERS);
    assertThat(claim.admittedEvent()).isEqualTo(EVENT);
    assertThat(claim.claimOwner()).isEqualTo("worker-1");
    assertThat(claim.fencingToken()).isEqualTo(1);
    assertThat(claim.leaseExpiresAt()).isNotNull();
    assertThat(
            isTrue(
                "lease_expires_at between clock_timestamp() + interval '50 seconds'"
                    + " and clock_timestamp() + interval '60 seconds'",
                intentId))
        .isTrue();
  }

  @Test
  void ofManyClaimersOnlyOneWinsAndTheTokenRisesByOne() throws Exception {
    String intentId = recordedIntent();
    int threads = 8;
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<Optional<Claim>> results = new ArrayList<>();
    try {
      List<Future<Optional<Claim>>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        String owner = "worker-" + i;
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return states.claim(intentId, owner, LEASE);
                }));
      }
      start.countDown();
      for (Future<Optional<Claim>> future : futures) {
        results.add(future.get(30, TimeUnit.SECONDS));
      }
    } finally {
      pool.shutdownNow();
    }

    assertThat(results).filteredOn(Optional::isPresent).hasSize(1);
    assertThat(row(intentId)).containsEntry("fencing_token", 1L);
  }

  @Test
  void anUnexpiredLeaseIsNotClaimedAndAnExpiredOneIsWithAHigherToken() {
    String intentId = recordedIntent();
    claimed(intentId);

    assertThat(states.claim(intentId, "worker-2", LEASE)).isEmpty();
    expireLease(intentId);
    Claim second = states.claim(intentId, "worker-2", LEASE).orElseThrow();

    assertThat(second.claimOwner()).isEqualTo("worker-2");
    assertThat(second.fencingToken()).isEqualTo(2);
  }

  @Test
  void aRowNotYetDueReadyTerminatingOrUnknownIsNotClaimed() {
    String notDue = recordedIntent();
    sql()
        .update(
            "update intent_resolution_state set next_try_at = clock_timestamp()"
                + " + interval '1 hour' where intent_id = ?",
            notDue);
    String ready = recordedIntent();
    assertThat(states.finish(ready, claimed(ready).fencingToken())).isTrue();
    String terminating = recordedIntent();
    setTerminating(terminating);

    for (String intentId : List.of(notDue, ready, terminating)) {
      Map<String, Object> before = row(intentId);
      assertThat(states.claim(intentId, "worker-2", LEASE)).isEmpty();
      assertThat(row(intentId)).isEqualTo(before);
    }
    assertThat(states.claim(newId("unknown"), "worker-2", LEASE)).isEmpty();
  }

  @Test
  void holdReleasesTheClaimAndADueHeldRowIsClaimedAgainWithAHigherToken() {
    String intentId = recordedIntent();
    Claim first = claimed(intentId);

    assertThat(states.hold(intentId, first.fencingToken(), "adapter-a", Duration.ZERO)).isTrue();

    assertThat(row(intentId))
        .containsEntry("state", "held")
        .containsEntry("adapter_id", "adapter-a")
        .containsEntry("claim_owner", null)
        .containsEntry("lease_expires_at", null)
        .containsEntry("fencing_token", 1L)
        .containsEntry("admitted_event", EVENT);
    Claim second = claimed(intentId);
    assertThat(second.state()).isEqualTo("held");
    assertThat(second.adapterId()).isEqualTo("adapter-a");
    assertThat(second.fencingToken()).isEqualTo(2);
  }

  @Test
  void holdSetsTheNextTryAfterTheDelay() {
    String intentId = recordedIntent();
    Claim claim = claimed(intentId);

    assertThat(states.hold(intentId, claim.fencingToken(), "adapter-a", Duration.ofHours(1)))
        .isTrue();

    assertThat(
            isTrue(
                "next_try_at between clock_timestamp() + interval '59 minutes'"
                    + " and clock_timestamp() + interval '1 hour'",
                intentId))
        .isTrue();
    assertThat(states.claim(intentId, "worker-2", LEASE)).isEmpty();
  }

  @Test
  void renewExtendsTheLeaseAndKeepsTheToken() {
    String intentId = recordedIntent();
    Claim claim = claimed(intentId);

    assertThat(states.renew(intentId, claim.fencingToken(), Duration.ofHours(1))).isTrue();

    assertThat(isTrue("lease_expires_at > clock_timestamp() + interval '59 minutes'", intentId))
        .isTrue();
    assertThat(row(intentId)).containsEntry("fencing_token", 1L);
  }

  @Test
  void finishMakesTheRowReadyAndDeletesTheStoredEvent() {
    String intentId = recordedIntent();
    Claim claim = claimed(intentId);

    assertThat(states.finish(intentId, claim.fencingToken())).isTrue();

    assertThat(row(intentId))
        .containsEntry("state", "ready")
        .containsEntry("next_try_at", null)
        .containsEntry("claim_owner", null)
        .containsEntry("lease_expires_at", null)
        .containsEntry("admitted_headers", null)
        .containsEntry("admitted_event", null)
        .containsEntry("fencing_token", 1L);
  }

  @Test
  void aStaleTokenWritesNothing() {
    String intentId = recordedIntent();
    long stale = claimed(intentId).fencingToken();
    expireLease(intentId);
    claimed(intentId);

    assertNothingWritten(intentId, stale);
  }

  @Test
  void anExpiredLeaseWritesNothingBeforeAndAfterASuccessorClaims() {
    String intentId = recordedIntent();
    long token = claimed(intentId).fencingToken();
    expireLease(intentId);

    assertNothingWritten(intentId, token);
    claimed(intentId);
    assertNothingWritten(intentId, token);
  }

  @Test
  void leaseExpiryIsComparedWithClockTimeNotTheTransactionStart() {
    String intentId = recordedIntent();
    long token = claimed(intentId).fencingToken();
    JdbcTemplate inTransaction = new JdbcTemplate(dataSource);

    Boolean renewed =
        new TransactionTemplate(transactionManager)
            .execute(
                status -> {
                  inTransaction.queryForObject("select now()::text", String.class);
                  inTransaction.update(
                      "update intent_resolution_state set lease_expires_at = clock_timestamp()"
                          + " where intent_id = ?",
                      intentId);
                  inTransaction.queryForList("select pg_sleep(0.05)");
                  return states.renew(intentId, token, LEASE);
                });

    assertThat(renewed).isFalse();
  }

  @Test
  void aRenewalThatWaitsForTheRowPastTheLeaseEndWritesNothing() throws Exception {
    assertWaiterWritesNothing((intentId, token) -> states.renew(intentId, token, LEASE));
  }

  @Test
  void aHoldThatWaitsForTheRowPastTheLeaseEndWritesNothing() throws Exception {
    assertWaiterWritesNothing(
        (intentId, token) -> states.hold(intentId, token, "adapter-a", Duration.ZERO));
  }

  @Test
  void aFinishThatWaitsForTheRowPastTheLeaseEndWritesNothing() throws Exception {
    assertWaiterWritesNothing((intentId, token) -> states.finish(intentId, token));
  }

  @Test
  void aClaimThatWaitsForTheRowLongerThanTheLeaseReturnsNoEndedLease() throws Exception {
    String intentId = recordedIntent();
    Map<String, Object> before = row(intentId);
    Duration lease = Duration.ofSeconds(2);
    PostgreSQLContainer postgres = SharedPostgres.container();
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (Connection holder =
        DriverManager.getConnection(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
      holder.setAutoCommit(false);
      try (PreparedStatement lock =
          holder.prepareStatement(
              "select 1 from intent_resolution_state where intent_id = ? for update")) {
        lock.setString(1, intentId);
        lock.executeQuery().close();
      }
      Future<Optional<Claim>> result = pool.submit(() -> states.claim(intentId, "worker-1", lease));
      // The waiter has been blocked for longer than the whole lease when this is true.
      await(
          () ->
              sql()
                      .queryForObject(
                          "select count(*) from pg_stat_activity where wait_event_type = 'Lock'"
                              + " and datname = current_database()"
                              + " and clock_timestamp() > query_start + interval '3 seconds'",
                          Integer.class)
                  > 0);
      holder.commit();

      Optional<Claim> claim = result.get(30, TimeUnit.SECONDS);
      if (claim.isPresent()) {
        assertThat(isTrue("lease_expires_at > clock_timestamp()", intentId))
            .as("a returned claim holds a lease that has not ended")
            .isTrue();
      } else {
        assertThat(row(intentId)).isEqualTo(before);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void holdFinishAndRenewDoNotChangeARowSetToTerminatingWhileClaimed() {
    String intentId = recordedIntent();
    long token = claimed(intentId).fencingToken();
    setTerminating(intentId);

    assertNothingWritten(intentId, token);
    assertThat(row(intentId)).containsEntry("state", "terminating");
  }

  @Test
  void finishJoinsTheCallersTransactionAndItsRollback() {
    String intentId = recordedIntent();
    long token = claimed(intentId).fencingToken();
    Map<String, Object> before = row(intentId);

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              assertThat(states.finish(intentId, token)).isTrue();
              status.setRollbackOnly();
            });

    assertThat(row(intentId)).isEqualTo(before);
  }

  private void assertNothingWritten(String intentId, long token) {
    Map<String, Object> before = row(intentId);

    assertThat(states.renew(intentId, token, LEASE)).isFalse();
    assertThat(states.hold(intentId, token, "adapter-a", Duration.ZERO)).isFalse();
    assertThat(states.finish(intentId, token)).isFalse();

    assertThat(row(intentId)).isEqualTo(before);
  }

  private interface Write {
    boolean apply(String intentId, long token);
  }

  /** Holds the row lock, unchanged, until the waiting writer's lease has ended. */
  private void assertWaiterWritesNothing(Write write) throws Exception {
    String intentId = recordedIntent();
    long token =
        states.claim(intentId, "worker-1", Duration.ofSeconds(3)).orElseThrow().fencingToken();
    Map<String, Object> before = row(intentId);
    PostgreSQLContainer postgres = SharedPostgres.container();
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (Connection holder =
        DriverManager.getConnection(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
      holder.setAutoCommit(false);
      try (PreparedStatement lock =
          holder.prepareStatement(
              "select 1 from intent_resolution_state where intent_id = ? for update")) {
        lock.setString(1, intentId);
        lock.executeQuery().close();
      }
      Future<Boolean> result = pool.submit(() -> write.apply(intentId, token));
      await(
          () ->
              sql()
                      .queryForObject(
                          "select count(*) from pg_stat_activity where wait_event_type = 'Lock'"
                              + " and datname = current_database()",
                          Integer.class)
                  > 0);
      assertThat(isTrue("lease_expires_at > clock_timestamp()", intentId))
          .as("the writer must be waiting while its lease is still live")
          .isTrue();
      await(() -> isTrue("lease_expires_at < clock_timestamp()", intentId));
      holder.commit();

      assertThat(result.get(30, TimeUnit.SECONDS)).isFalse();
    } finally {
      pool.shutdownNow();
    }
    assertThat(row(intentId)).isEqualTo(before);
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (!condition.getAsBoolean()) {
      assertThat(System.nanoTime()).as("condition reached in time").isLessThan(deadline);
      Thread.sleep(20);
    }
  }
}

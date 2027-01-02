package com.intentplatform.intentintelligencems.resolution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class ResolutionIntakeTest extends ResolutionDatabaseTestSupport {

  @Autowired PlatformTransactionManager transactionManager;

  @Test
  void intakeCommitsStateIdempotencyAndSequenceRowsTogether() {
    String intentId = newId("intent");
    String ceId = newId("ce");

    assertThat(states.recordCreate(create(intentId, ceId, 7))).isEqualTo(RecordResult.RECORDED);

    Map<String, Object> row = row(intentId);
    assertThat(row)
        .containsEntry("state", "pending")
        .containsEntry("adapter_id", null)
        .containsEntry("claim_owner", null)
        .containsEntry("lease_expires_at", null)
        .containsEntry("fencing_token", 0L)
        .containsEntry("admitted_headers", HEADERS)
        .containsEntry("admitted_event", EVENT);
    assertThat(
            sql()
                .queryForObject(
                    "select next_try_at <= clock_timestamp() from intent_resolution_state"
                        + " where intent_id = ?",
                    Boolean.class,
                    intentId))
        .isTrue();
    assertThat(
            sql().queryForMap("select * from intent_resolution_idempotency where ce_id = ?", ceId))
        .containsEntry("intent_id", intentId)
        .containsEntry("ce_type", TYPE);
    assertThat(sequences.lastApplied(intentId, SOURCE, TYPE)).isEqualTo(7);
  }

  @Test
  void intakeStoresTheAdapterIdWhenGiven() {
    String intentId = newId("intent");

    states.recordCreate(
        new AdmittedCreate(newId("ce"), SOURCE, TYPE, 1, intentId, HEADERS, EVENT, "adapter-a"));

    assertThat(row(intentId)).containsEntry("adapter_id", "adapter-a");
  }

  @Test
  void aFailureInTheLastInsertLeavesNoRowAtAll() {
    String intentId = newId("boom");
    String ceId = newId("ce");
    sql()
        .execute(
            "create or replace function test_fail_state_insert() returns trigger language plpgsql"
                + " as $$ begin if new.intent_id like 'boom-%' then raise exception"
                + " 'test failure'; end if; return new; end $$");
    sql()
        .execute(
            "create trigger test_fail_state_insert before insert on intent_resolution_state"
                + " for each row execute function test_fail_state_insert()");
    try {
      assertThatThrownBy(() -> states.recordCreate(create(intentId, ceId, 1)))
          .hasStackTraceContaining("test failure");
    } finally {
      sql().execute("drop trigger test_fail_state_insert on intent_resolution_state");
    }

    assertThat(count("intent_resolution_state", "intent_id", intentId)).isZero();
    assertThat(count("intent_resolution_idempotency", "ce_id", ceId)).isZero();
    assertThat(count("intent_resolution_consumed_sequence", "intent_id", intentId)).isZero();
  }

  @Test
  void theSameCeIdAgainAddsNothing() {
    String intentId = recordedIntent();
    String ceId =
        sql()
            .queryForObject(
                "select ce_id from intent_resolution_idempotency where intent_id = ?",
                String.class,
                intentId);
    Map<String, Object> before = row(intentId);
    String otherIntent = newId("intent");

    assertThat(states.recordCreate(create(intentId, ceId, 2))).isEqualTo(RecordResult.DUPLICATE);
    assertThat(states.recordCreate(create(otherIntent, ceId, 1))).isEqualTo(RecordResult.DUPLICATE);

    assertThat(row(intentId)).isEqualTo(before);
    assertThat(sequences.lastApplied(intentId, SOURCE, TYPE)).isEqualTo(1);
    assertThat(count("intent_resolution_state", "intent_id", otherIntent)).isZero();
    assertThat(count("intent_resolution_consumed_sequence", "intent_id", otherIntent)).isZero();
    assertThat(count("intent_resolution_idempotency", "ce_id", ceId)).isEqualTo(1);
  }

  @Test
  void theSameCeIdFromManyThreadsIsRecordedOnce() throws Exception {
    String intentId = newId("intent");
    String ceId = newId("ce");
    int threads = 8;
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<RecordResult> results = new ArrayList<>();
    try {
      List<Future<RecordResult>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return states.recordCreate(create(intentId, ceId, 1));
                }));
      }
      start.countDown();
      for (Future<RecordResult> future : futures) {
        results.add(future.get(30, TimeUnit.SECONDS));
      }
    } finally {
      pool.shutdownNow();
    }

    assertThat(results).containsOnlyOnce(RecordResult.RECORDED);
    assertThat(results).filteredOn(RecordResult.DUPLICATE::equals).hasSize(threads - 1);
    assertThat(count("intent_resolution_state", "intent_id", intentId)).isEqualTo(1);
    assertThat(count("intent_resolution_idempotency", "ce_id", ceId)).isEqualTo(1);
  }

  @Test
  void anEqualOrLowerSequenceIsRefusedAndLeavesNoIdempotencyRow() {
    String intentId = newId("intent");
    assertThat(sequences.recordApplied(intentId, SOURCE, TYPE, 5)).isTrue();

    for (long sequence : new long[] {5, 4}) {
      String ceId = newId("ce");
      assertThat(states.recordCreate(create(intentId, ceId, sequence)))
          .isEqualTo(RecordResult.SEQUENCE_REFUSED);
      // A replay is refused again, not dropped as a repeat.
      assertThat(states.recordCreate(create(intentId, ceId, sequence)))
          .isEqualTo(RecordResult.SEQUENCE_REFUSED);
      assertThat(count("intent_resolution_idempotency", "ce_id", ceId)).isZero();
    }

    assertThat(sequences.lastApplied(intentId, SOURCE, TYPE)).isEqualTo(5);
    assertThat(count("intent_resolution_state", "intent_id", intentId)).isZero();
  }

  @Test
  void recordCreateInsideACallersTransactionIsRefusedAndLeavesThatTransactionUsable() {
    String intentId = newId("intent");
    String ceId = newId("ce");
    String callerIntent = newId("caller");

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              assertThat(sequences.recordApplied(callerIntent, SOURCE, TYPE, 1)).isTrue();
              assertThatThrownBy(() -> states.recordCreate(create(intentId, ceId, 1)))
                  .isInstanceOf(IllegalStateException.class);
              assertThat(status.isRollbackOnly()).isFalse();
            });

    assertThat(sequences.lastApplied(callerIntent, SOURCE, TYPE)).isEqualTo(1);
    assertThat(count("intent_resolution_state", "intent_id", intentId)).isZero();
    assertThat(count("intent_resolution_idempotency", "ce_id", ceId)).isZero();
    assertThat(count("intent_resolution_consumed_sequence", "intent_id", intentId)).isZero();
  }

  @Test
  void anExistingIntentIsRefusedAndLeavesNoIdempotencyRowOrNewSequence() {
    String intentId = recordedIntent();
    Map<String, Object> before = row(intentId);
    String ceId = newId("ce");

    assertThat(states.recordCreate(create(intentId, ceId, 9)))
        .isEqualTo(RecordResult.INTENT_EXISTS);
    assertThat(states.recordCreate(create(intentId, ceId, 9)))
        .isEqualTo(RecordResult.INTENT_EXISTS);

    assertThat(count("intent_resolution_idempotency", "ce_id", ceId)).isZero();
    assertThat(sequences.lastApplied(intentId, SOURCE, TYPE)).isEqualTo(1);
    assertThat(row(intentId)).isEqualTo(before);
  }
}

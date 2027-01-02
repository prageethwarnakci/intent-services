package com.intentplatform.intentintelligencems.resolution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A missing argument is refused in Java, so the database server never logs a failing row. */
class ResolutionArgumentTest extends ResolutionDatabaseTestSupport {

  // Short: PostgreSQL cuts each field of a "Failing row" line off after 64 bytes.
  private final String marker = "SECRET-" + UUID.randomUUID().toString().substring(0, 8);

  @Test
  void holdWithoutAnAdapterIdIsRefusedBeforeAnySql() throws Exception {
    String intentId = markedIntent();
    long token = claimed(intentId).fencingToken();
    Map<String, Object> before = row(intentId);

    Throwable thrown = catchThrowable(() -> states.hold(intentId, token, null, Duration.ZERO));

    assertRefused(thrown, "adapterId");
    assertThat(row(intentId)).isEqualTo(before);
  }

  @Test
  void claimWithoutAnOwnerIsRefusedBeforeAnySql() throws Exception {
    String intentId = markedIntent();
    Map<String, Object> before = row(intentId);

    Throwable thrown = catchThrowable(() -> states.claim(intentId, null, LEASE));

    assertRefused(thrown, "owner");
    assertThat(row(intentId)).isEqualTo(before);
  }

  @ParameterizedTest
  @ValueSource(strings = {"ceId", "ceSource", "ceType", "intentId", "headers", "event"})
  void anAdmittedCreateWithoutARequiredFieldIsRefusedBeforeAnySql(String field) throws Exception {
    String intentId = newId("intent");
    String ceId = newId("ce");

    Throwable thrown =
        catchThrowable(
            () ->
                states.recordCreate(
                    new AdmittedCreate(
                        without(field, "ceId", ceId),
                        without(field, "ceSource", SOURCE),
                        without(field, "ceType", TYPE),
                        1,
                        without(field, "intentId", intentId),
                        without(field, "headers", marked("h")),
                        without(field, "event", marked("c")),
                        null)));

    assertRefused(thrown, field);
    assertThat(count("intent_resolution_state", "intent_id", intentId)).isZero();
    assertThat(count("intent_resolution_idempotency", "ce_id", ceId)).isZero();
    assertThat(count("intent_resolution_consumed_sequence", "intent_id", intentId)).isZero();
  }

  private static String without(String missing, String field, String value) {
    return missing.equals(field) ? null : value;
  }

  private String marked(String key) {
    return "{\"" + key + "\":\"" + marker + "\"}";
  }

  private String markedIntent() {
    String intentId = newId("intent");
    assertThat(
            states.recordCreate(
                new AdmittedCreate(
                    newId("ce"), SOURCE, TYPE, 1, intentId, marked("h"), marked("c"), null)))
        .isEqualTo(RecordResult.RECORDED);
    return intentId;
  }

  private void assertRefused(Throwable thrown, String field) throws InterruptedException {
    String serverLog = serverLog();
    SoftAssertions softly = new SoftAssertions();
    softly
        .assertThat(thrown)
        .isInstanceOfAny(IllegalArgumentException.class, NullPointerException.class)
        .hasMessageContaining(field)
        .satisfies(
            refusal -> assertThat(String.valueOf(refusal.getMessage())).doesNotContain(marker));
    softly
        .assertThat(
            Arrays.stream(serverLog.split("\\R"))
                .filter(line -> line.contains("Failing row") && line.contains(marker)))
        .as("server log lines that quote the stored row")
        .isEmpty();
    softly.assertAll();
  }

  /** The server log, read once it holds everything written up to this call. */
  private static String serverLog() throws InterruptedException {
    String sentinel = newId("log-sentinel");
    sql().execute("do $$ begin raise log '" + sentinel + "'; end $$");
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    String logs = SharedPostgres.container().getLogs();
    while (!logs.contains(sentinel)) {
      assertThat(System.nanoTime()).as("server log caught up").isLessThan(deadline);
      Thread.sleep(20);
      logs = SharedPostgres.container().getLogs();
    }
    return logs;
  }
}

package com.intentplatform.intentintelligencems.resolution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The migration applied to an empty database, without the service. */
@Testcontainers
class ResolutionMigrationTest {

  @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.4");

  private static JdbcTemplate sql;
  private static MigrateResult migration;

  @BeforeAll
  static void migrate() {
    sql =
        new JdbcTemplate(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    migration =
        Flyway.configure()
            .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
            .load()
            .migrate();
  }

  @Test
  void versionOneAppliesToAnEmptyDatabase() {
    assertThat(migration.migrationsExecuted).isEqualTo(1);
    assertThat(migration.targetSchemaVersion).isEqualTo("1");
    assertThat(
            sql.queryForList(
                "select table_name from information_schema.tables where table_schema = 'public'",
                String.class))
        .contains(
            "intent_resolution_state",
            "intent_resolution_idempotency",
            "intent_resolution_consumed_sequence");
    assertThat(
            sql.queryForList(
                "select indexname from pg_indexes where schemaname = 'public'", String.class))
        .contains("idx_intent_resolution_state_due");
  }

  @Test
  void validRowsOfEveryStateAreAccepted() {
    assertThatCode(
            () -> {
              insertState("ok-pending", "pending", null, "now()", null, null, 0, "h", "e");
              insertState("ok-held", "held", "a", "now()", "w", "now()", 1, "h", "e");
              insertState("ok-ready", "ready", null, "null", null, null, 2, null, null);
              insertState("ok-term", "terminating", "a", "null", null, null, 0, null, null);
              sql.update(
                  "insert into intent_resolution_consumed_sequence"
                      + " (intent_id, ce_source, ce_type, last_sequence)"
                      + " values ('ok', 's', 't', 1), ('ok', 's', 'u', 9999999999)");
            })
        .doesNotThrowAnyException();
  }

  static Stream<Arguments> badStateRows() {
    String state = "ck_intent_resolution_state_state";
    String open = "ck_intent_resolution_state_open";
    String held = "ck_intent_resolution_state_held";
    String closed = "ck_intent_resolution_state_closed";
    String claim = "ck_intent_resolution_state_claim";
    String token = "ck_intent_resolution_state_token";
    return Stream.of(
        row(state, "rejected", null, "null", null, null, 0, null, null),
        row(open, "pending", null, "null", null, null, 0, "h", "e"),
        row(open, "pending", null, "now()", null, null, 0, null, "e"),
        row(open, "pending", null, "now()", null, null, 0, "h", null),
        row(open, "held", "a", "null", null, null, 0, "h", "e"),
        row(held, "held", null, "now()", null, null, 0, "h", "e"),
        row(closed, "ready", null, "now()", null, null, 0, null, null),
        row(closed, "ready", null, "null", "w", "now()", 0, null, null),
        row(closed, "terminating", null, "null", null, null, 0, "h", null),
        row(closed, "terminating", null, "null", null, null, 0, null, "e"),
        row(claim, "pending", null, "now()", "w", null, 0, "h", "e"),
        row(claim, "pending", null, "now()", null, "now()", 0, "h", "e"),
        row(token, "pending", null, "now()", null, null, -1, "h", "e"));
  }

  private static Arguments row(Object... values) {
    return Arguments.of(values);
  }

  @ParameterizedTest(name = "{0}: {1}")
  @MethodSource("badStateRows")
  void aCheckConstraintRefusesItsBadStateRow(
      String constraint,
      String state,
      String adapterId,
      String nextTry,
      String owner,
      String lease,
      int token,
      String headers,
      String event) {
    assertThatThrownBy(
            () ->
                insertState("bad", state, adapterId, nextTry, owner, lease, token, headers, event))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining(constraint);
  }

  @ParameterizedTest
  @MethodSource("badSequences")
  void theSequenceConstraintRefusesAValueOutOfRange(long sequence) {
    assertThatThrownBy(
            () ->
                sql.update(
                    "insert into intent_resolution_consumed_sequence"
                        + " (intent_id, ce_source, ce_type, last_sequence)"
                        + " values ('bad', 's', 't', ?)",
                    sequence))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ck_intent_resolution_consumed_sequence_last");
  }

  static Stream<Long> badSequences() {
    return Stream.of(0L, 10_000_000_000L);
  }

  /** {@code nextTry} and {@code lease} are SQL expressions; the rest are bound values. */
  private static void insertState(
      String intentId,
      String state,
      String adapterId,
      String nextTry,
      String owner,
      String lease,
      int token,
      String headers,
      String event) {
    sql.update(
        "insert into intent_resolution_state (intent_id, state, adapter_id, next_try_at,"
            + " claim_owner, lease_expires_at, fencing_token, admitted_headers, admitted_event)"
            + " values (?, ?, ?, "
            + nextTry
            + ", ?, "
            + (lease == null ? "null" : lease)
            + ", ?, ?, ?)",
        intentId,
        state,
        adapterId,
        owner,
        token,
        headers,
        event);
  }
}

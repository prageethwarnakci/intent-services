package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * The statement of one purge batch runs on H2 in PostgreSQL mode (OpenSpec change {@code
 * id-ms-audit-retention}, task 3.2 and design "Classes and the delete"). This is a guard, not a
 * test of the purge: it passes before the purge exists and pins the form of the statement, so that
 * a change to an H2 version that stops accepting it fails here and not in a purge test.
 *
 * <p>The statement is the one of the design: a {@code delete} of the rows whose id is in a
 * subselect that orders by {@code audit_timestamp} and takes {@code limit ?}, with an integer bound
 * for the limit. It runs against the table that the migrations make. The tests show that it deletes
 * exactly {@code limit} rows, the oldest, that the allowed-read predicate keeps every other row,
 * and that a row with no decision is a governance row only because the governance count subtracts
 * the allowed-read count and does not negate its predicate (a negation is null for a null decision,
 * and a null is not true).
 */
class AuditRetentionBatchStatementTest {

  private static final String ALLOWED_READ =
      "decision in ('ALLOW', 'OBSERVE_ALLOW')"
          + " and (operation like 'GET %' or operation like 'HEAD %')"
          + " and result = 'SUCCESS'";

  private static final String BATCH =
      "delete from id_ms_audit where audit_id in ("
          + "select audit_id from id_ms_audit where audit_timestamp < ?%s"
          + " order by audit_timestamp limit ?)";

  private static JdbcTemplate jdbc;

  @BeforeAll
  static void migrateAPrivateDatabase() {
    String url =
        "jdbc:h2:mem:audit-retention-statement-"
            + UUID.randomUUID()
            + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1";
    Flyway.configure()
        .dataSource(url, "sa", "")
        .locations("classpath:db/migration")
        .load()
        .migrate();
    jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
  }

  @BeforeEach
  void emptyTable() {
    jdbc.update("delete from id_ms_audit");
  }

  private static String insert(String operation, String decision, long ageDays) {
    String id = UUID.randomUUID().toString();
    jdbc.update(
        "insert into id_ms_audit (audit_id, audit_timestamp, service, operation, result, decision)"
            + " values (?, ?, ?, ?, ?, ?)",
        id,
        Timestamp.from(Instant.now().minus(Duration.ofDays(ageDays))),
        "intent-definition-ms",
        operation,
        "SUCCESS",
        decision);
    return id;
  }

  private static List<String> remaining() {
    return new ArrayList<>(
        jdbc.queryForList(
            "select audit_id from id_ms_audit order by audit_timestamp", String.class));
  }

  private static Timestamp cutoff(long days) {
    return Timestamp.from(Instant.now().minus(Duration.ofDays(days)));
  }

  @Test
  @DisplayName(
      "ID-AC-049: the batch statement deletes exactly limit rows, the oldest, with an integer bound")
  void theBatchDeletesTheOldestRowsUpToTheLimit() {
    List<String> byAgeOldestFirst = new ArrayList<>();
    for (int age = 109; age >= 100; age--) {
      byAgeOldestFirst.add(insert("GET /x", "ALLOW", age));
    }

    int deleted = jdbc.update(String.format(BATCH, ""), cutoff(90), 3);

    assertThat(deleted).isEqualTo(3);
    assertThat(remaining()).containsExactlyElementsOf(byAgeOldestFirst.subList(3, 10));
  }

  @Test
  @DisplayName(
      "ID-AC-049: a limit larger than the rows deletes them all, and the largest batch size binds")
  void aLimitLargerThanTheRowsDeletesThemAll() {
    for (int age = 100; age < 105; age++) {
      insert("GET /x", "ALLOW", age);
    }

    int deleted = jdbc.update(String.format(BATCH, ""), cutoff(90), 10000);

    assertThat(deleted).isEqualTo(5);
    assertThat(remaining()).isEmpty();
  }

  @Test
  @DisplayName("ID-AC-049: a row younger than the cutoff is never deleted, whatever the limit")
  void aRowYoungerThanTheCutoffStays() {
    String young = insert("GET /x", "ALLOW", 10);
    insert("GET /x", "ALLOW", 100);

    int deleted = jdbc.update(String.format(BATCH, ""), cutoff(90), 10000);

    assertThat(deleted).isEqualTo(1);
    assertThat(remaining()).containsExactly(young);
  }

  @Test
  @DisplayName(
      "ID-AC-047: the allowed-read predicate takes a GET or HEAD with an allowed decision, and nothing else")
  void theAllowedReadPredicateTakesOnlyAllowedReads() {
    String getAllow = insert("GET /x", "ALLOW", 100);
    String headObserveAllow = insert("HEAD /x", "OBSERVE_ALLOW", 100);
    String getDeny = insert("GET /x", "DENY", 100);
    String getNull = insert("GET /x", null, 100);
    String postAllow = insert("POST /x", "ALLOW", 100);
    String putAllow = insert("PUT /x", "ALLOW", 100);
    String getUnderscore = insert("GET_SPECIFICATION", "ALLOW", 100);
    String getWithoutSpace = insert("GETAWAY /x", "ALLOW", 100);

    int deleted = jdbc.update(String.format(BATCH, " and " + ALLOWED_READ), cutoff(90), 100);

    assertThat(deleted).isEqualTo(2);
    assertThat(remaining())
        .containsExactlyInAnyOrder(
            getDeny, getNull, postAllow, putAllow, getUnderscore, getWithoutSpace);
    assertThat(remaining()).doesNotContain(getAllow, headObserveAllow);
  }

  @Test
  @DisplayName(
      "ID-AC-052: the governance count subtracts the allowed reads, so a null decision stays in it")
  void theGovernanceCountSubtractsAndDoesNotNegate() {
    insert("GET /x", "ALLOW", 400); // an allowed read past both cutoffs
    insert("GET /x", "DENY", 400);
    insert("GET /x", null, 400); // a null decision
    insert("POST /x", "ALLOW", 400);
    Timestamp cutoff = cutoff(365);

    Integer older =
        jdbc.queryForObject(
            "select count(*) from id_ms_audit where audit_timestamp < ?", Integer.class, cutoff);
    Integer allowedReads =
        jdbc.queryForObject(
            "select count(*) from id_ms_audit where audit_timestamp < ? and " + ALLOWED_READ,
            Integer.class,
            cutoff);
    Integer negated =
        jdbc.queryForObject(
            "select count(*) from id_ms_audit where audit_timestamp < ? and not ("
                + ALLOWED_READ
                + ")",
            Integer.class,
            cutoff);

    assertThat(older - allowedReads)
        .as("rows past the governance cutoff less the allowed reads: DENY, null, POST")
        .isEqualTo(3);
    assertThat(negated)
        .as("the negation misses the null decision: this is why the dry run subtracts")
        .isEqualTo(2);
  }
}

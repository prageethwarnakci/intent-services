package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupSendOnce;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.functional.support.LostRecordLine;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The success record of a state change on PostgreSQL (OpenSpec change {@code
 * chore-1441-audit-write-failure}, task 2.1 and 2.4; ID MS specification 3.18 "Success record of a
 * state change"; ID-AC-059, ID-AC-060). H2 keeps a transaction usable after a failed statement;
 * PostgreSQL does not: the failed insert aborts the transaction, and the change commits without the
 * row only if the insert ran under a savepoint that was rolled back to. This class proves the rule
 * against the real database, with the real Flyway migrations.
 *
 * <p>Three faults are injected in the database by a trigger on {@code id_ms_audit}, for the rows of
 * a success only (the failure records of the same requests are not touched):
 *
 * <ul>
 *   <li>a refused insert: {@code RAISE EXCEPTION}. The state change is answered {@code 201}, the
 *       specification is stored, no audit row exists, the counter rises by one and one {@code
 *       ERROR} line with {@code severity=CRITICAL} and {@code record=success} is logged;
 *   <li>a statement timeout (SQLState {@code 57014}) of the audit insert alone: the connection sets
 *       {@code statement_timeout} to two seconds and the trigger sleeps longer. Same expectation;
 *   <li>the connection lost while the row is written: the trigger ends its own backend with {@code
 *       pg_terminate_backend}. The answer is {@code 503 ID_MS_DATABASE_UNAVAILABLE}, nothing is
 *       stored, and the lost success record is not counted.
 * </ul>
 *
 * <p>The class is skipped, not passed, on a machine without Docker ({@code disabledWithoutDocker}):
 * a run report shows it as skipped. The image is {@code postgres:18.4}, the version the platform
 * pins ({@code sdd/core/architecture/infra-version-baseline.md}).
 */
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditWriteFailurePostgresFunctionalTest extends GroupFunctionalTestBase {

  private static final Fixture FIXTURE = Fixture.ROLES_ENFORCE;
  private static final String SECRET_DETAIL = "injected-audit-fault-7f3a91";
  private static final String FAILED_LINE = "audit persistence failed";

  @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.4");

  @Autowired private JdbcTemplate jdbc;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private DataSource dataSource;

  @DynamicPropertySource
  static void application(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, FIXTURE);
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    // The shared migrations and the PostgreSQL ones, as the main configuration names them (the
    // test configuration replaces the main file).
    registry.add("spring.flyway.locations", () -> "classpath:db/migration,classpath:db/{vendor}");
    registry.add("spring.flyway.postgresql.transactional-lock", () -> "false");
    // Every connection times a statement out after two seconds: the migrations and the requests
    // take milliseconds, and the trigger of the timeout fault sleeps longer.
    registry.add(
        "spring.datasource.hikari.connection-init-sql", () -> "set statement_timeout = '2s'");
  }

  @BeforeEach
  void startHealthy() {
    dropTheTrigger();
  }

  @AfterEach
  void leaveHealthy() {
    dropTheTrigger();
  }

  private void dropTheTrigger() {
    jdbc.execute("drop trigger if exists fail_audit_insert on id_ms_audit");
    jdbc.execute("drop function if exists fail_audit_insert_fn()");
  }

  /** A trigger that runs {@code body} for the success rows of the audit table. */
  private void installTrigger(String body) {
    jdbc.execute(
        "create function fail_audit_insert_fn() returns trigger language plpgsql as $$ begin "
            + body
            + " end $$");
    jdbc.execute(
        "create trigger fail_audit_insert before insert on id_ms_audit for each row when"
            + " (new.result = 'SUCCESS') execute function fail_audit_insert_fn()");
  }

  private static String devops() {
    return GroupTestTokens.withRoles(List.of("devops"), "audit-postgres-caller");
  }

  private Reply createOnce() {
    return GroupSendOnce.send(
        port,
        HttpMethod.POST,
        SPEC_BASE,
        Request.with(devops())
            .group(GROUP_TWO)
            .body(
                NaasFixtures.completeCreate(
                    naasFixtureJdbc,
                    "{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"Postgres Spec\"}")));
  }

  private double count(String name) {
    Counter counter = meterRegistry.find(name).counter();
    return counter == null ? 0.0 : counter.count();
  }

  private List<ILoggingEvent> failedLines(Reply reply) {
    return logs.events().stream()
        .filter(event -> event.getLoggerName().endsWith("IdMsAuditService"))
        .filter(event -> event.getFormattedMessage().contains(FAILED_LINE))
        .filter(
            event -> event.getFormattedMessage().contains("correlationId=" + reply.correlationId()))
        .toList();
  }

  private void assertKeptWithoutItsRecord(Reply reply, long specificationsBefore, double before) {
    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    assertThat(recordRepository.count())
        .as("the change is kept")
        .isEqualTo(specificationsBefore + 1);
    assertThat(rowsFor(reply.correlationId())).as("no success record is stored").isEmpty();
    assertThat(count("id_ms_audit_write_failure_count") - before)
        .as("one lost record, one count")
        .isEqualTo(1.0);
    List<ILoggingEvent> lines = failedLines(reply);
    assertThat(lines).as("one line of the failed write, at any level").hasSize(1);
    ILoggingEvent line = lines.get(0);
    LostRecordLine.assertCarriesRecordIdentity(line.getFormattedMessage());
    assertThat(line.getLevel()).isEqualTo(Level.ERROR);
    assertThat(line.getKeyValuePairs())
        .extracting(pair -> pair.key + "=" + pair.value)
        .contains("severity=CRITICAL", "record=success");
    assertThat(line.getFormattedMessage())
        .contains("operation=CREATE_SPECIFICATION")
        .contains("result=SUCCESS")
        .contains("reasonCode=SPECIFICATION_CREATED")
        .contains("correlationId=" + reply.correlationId())
        .contains("specKey=" + SHARED_KEY)
        .contains("newLifecycleStatus=DRAFT")
        .containsPattern("errorType=[A-Za-z]+")
        .doesNotContain(SECRET_DETAIL)
        .doesNotContain("statement timeout");
    assertThat(line.getThrowableProxy()).isNull();
  }

  @Test
  @DisplayName(
      "PostgreSQL: a create whose audit insert is refused is 201, stored, counted and critical")
  void aRefusedAuditInsertKeepsTheCreate() {
    installTrigger("raise exception '" + SECRET_DETAIL + "'; return new;");
    long specifications = recordRepository.count();
    double before = count("id_ms_audit_write_failure_count");

    Reply reply = createOnce();

    assertKeptWithoutItsRecord(reply, specifications, before);
  }

  @Test
  @DisplayName(
      "PostgreSQL: a create whose audit insert times out is 201, stored, counted and critical")
  void aTimedOutAuditInsertKeepsTheCreate() {
    installTrigger("perform pg_sleep(6); return new;");
    long specifications = recordRepository.count();
    double before = count("id_ms_audit_write_failure_count");

    Reply reply = createOnce();

    assertKeptWithoutItsRecord(reply, specifications, before);
  }

  @Test
  @DisplayName("PostgreSQL: after a refused audit insert the next create is stored with its record")
  void theNextCreateAfterARefusedInsertIsStoredWithItsRecord() {
    installTrigger("raise exception '" + SECRET_DETAIL + "'; return new;");
    assertThat(createOnce().status()).isEqualTo(201);
    dropTheTrigger();
    double before = count("id_ms_audit_write_failure_count");

    Reply next = createOnce();

    assertThat(next.status()).isEqualTo(201);
    check(onlyRowFor(next)).operation("CREATE_SPECIFICATION").result("SUCCESS");
    assertThat(count("id_ms_audit_write_failure_count") - before).as("a healthy write").isZero();
    assertThat(failedLines(next)).isEmpty();
  }

  @Test
  @DisplayName("PostgreSQL: a healthy create is stored with its record, no critical line, no count")
  void aHealthyCreateIsStoredWithItsRecord() {
    double before = count("id_ms_audit_write_failure_count");

    Reply reply = createOnce();

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    check(onlyRowFor(reply)).operation("CREATE_SPECIFICATION").result("SUCCESS");
    assertThat(count("id_ms_audit_write_failure_count") - before).isZero();
    assertThat(failedLines(reply)).isEmpty();
  }

  @Test
  @DisplayName(
      "PostgreSQL: a connection lost while the success record is written is 503 and keeps nothing")
  void aLostConnectionWhileTheSuccessRecordIsWrittenIsA503() {
    installTrigger(
        "perform pg_terminate_backend(pg_backend_pid()); perform pg_sleep(2); return new;");
    long specifications = recordRepository.count();
    double auditFailures = count("id_ms_audit_write_failure_count");
    double dbErrors = count("id_ms_db_error_count");
    double breaker = count("id_ms_db_circuit_breaker_open_count");

    Reply reply = createOnce();
    if (dataSource instanceof HikariDataSource hikari && hikari.getHikariPoolMXBean() != null) {
      hikari.getHikariPoolMXBean().softEvictConnections();
    }
    dropTheTrigger();

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(503);
    assertThat(json(reply).path("reason").asText()).isEqualTo("ID_MS_DATABASE_UNAVAILABLE");
    assertThat(reply.header("Retry-After")).isEqualTo("30");
    assertThat(recordRepository.count()).as("nothing is kept").isEqualTo(specifications);
    // The failure record of the 503 is best effort and may itself meet the lost connection in the
    // pool: that loss is counted (ID-AC-061, record failure). The success record never is.
    List<ILoggingEvent> lost = failedLines(reply);
    assertThat(lost.stream().map(ILoggingEvent::getFormattedMessage))
        .as("the success record is not reported as a lost record")
        .allSatisfy(message -> assertThat(message).contains("result=FAILURE"))
        .allSatisfy(LostRecordLine::assertCarriesRecordIdentity);
    assertThat(count("id_ms_audit_write_failure_count") - auditFailures)
        .isEqualTo((double) lost.size());
    assertThat(count("id_ms_db_error_count") - dbErrors).isEqualTo(1.0);
    assertThat(count("id_ms_db_circuit_breaker_open_count") - breaker).isEqualTo(1.0);
  }
}

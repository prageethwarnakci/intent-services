package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.FaultyAuditInsertTrigger;
import com.intentplatform.intentdefinitionms.functional.support.FaultyAuditInsertTrigger.Fault;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupSendOnce;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.functional.support.LostRecordLine;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A database failure while the success record is written still fails the request (OpenSpec change
 * {@code chore-1441-audit-write-failure}, task 2.4; ID MS specification 3.18 "Success record of a
 * state change" and section 15; ID-AC-060): the connection is lost, so the rollback to the
 * savepoint cannot work. The request is answered {@code 503 ID_MS_DATABASE_UNAVAILABLE} with {@code
 * Retry-After: 30}, no specification is kept, {@code id_ms_db_error_count} and {@code
 * id_ms_db_circuit_breaker_open_count} each rise by one, and the lost success record is not counted
 * in {@code id_ms_audit_write_failure_count}.
 *
 * <p>The connection is lost by a trigger that ends the inserting session (H2 {@code
 * ABORT_SESSION}); the lost connection on PostgreSQL ({@code pg_terminate_backend}) is in {@code
 * AuditWriteFailurePostgresFunctionalTest}. This guards the rule on H2: the code before the change
 * already answers this way, because it never swallows the failure of a success record, and the
 * change must not start swallowing it. The test is alone in its class and its database, because the
 * pool holds the lost connection afterwards.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditWriteLostConnectionFunctionalTest extends GroupFunctionalTestBase {

  private static final Fixture FIXTURE = Fixture.ROLES_ENFORCE;
  private static final String DATABASE = "idms-audit-write-lost-connection";
  private static final String URL =
      "jdbc:h2:mem:" + DATABASE + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1";

  @Autowired private JdbcTemplate jdbc;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private DataSource dataSource;

  @DynamicPropertySource
  static void application(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, FIXTURE);
    registry.add("spring.datasource.url", () -> URL);
  }

  @AfterAll
  static void dropTheDatabase() {
    try (Connection connection = DriverManager.getConnection(URL, "sa", "");
        Statement statement = connection.createStatement()) {
      statement.execute("SHUTDOWN");
    } catch (SQLException e) {
      throw new IllegalStateException("could not drop the private database", e);
    }
  }

  @AfterEach
  void leaveHealthy() {
    FaultyAuditInsertTrigger.disarm();
    jdbc.execute("drop trigger if exists fail_audit_insert");
  }

  private double count(String name) {
    Counter counter = meterRegistry.find(name).counter();
    return counter == null ? 0.0 : counter.count();
  }

  @Test
  @DisplayName(
      "ID-AC-060: a connection lost while the success record is written is 503 and keeps nothing")
  void aLostConnectionWhileTheSuccessRecordIsWrittenIsA503() {
    String devops = GroupTestTokens.withRoles(List.of("devops"), "audit-lost-connection-caller");
    long specifications = recordRepository.count();
    jdbc.execute(
        "create trigger fail_audit_insert before insert on id_ms_audit for each row call \""
            + FaultyAuditInsertTrigger.class.getName()
            + "\"");
    FaultyAuditInsertTrigger.arm(Fault.LOSE_CONNECTION, URL, "CREATE_SPECIFICATION");
    FaultyAuditInsertTrigger.onlyForResult("SUCCESS");
    double auditFailures = count("id_ms_audit_write_failure_count");
    double dbErrors = count("id_ms_db_error_count");
    double breaker = count("id_ms_db_circuit_breaker_open_count");

    Reply reply =
        GroupSendOnce.send(
            port,
            HttpMethod.POST,
            SPEC_BASE,
            Request.with(devops)
                .group(GROUP_TWO)
                .body(
                    NaasFixtures.completeCreate(
                        naasFixtureJdbc,
                        "{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"Lost Connection\"}")));
    if (dataSource instanceof HikariDataSource hikari && hikari.getHikariPoolMXBean() != null) {
      hikari.getHikariPoolMXBean().softEvictConnections();
    }

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(503);
    assertThat(json(reply).path("reason").asText()).isEqualTo("ID_MS_DATABASE_UNAVAILABLE");
    assertThat(reply.header("Retry-After")).isEqualTo("30");
    FaultyAuditInsertTrigger.disarm();
    assertThat(recordRepository.count()).as("nothing is kept").isEqualTo(specifications);
    // The failure record of the 503 is best effort and may itself meet the lost connection in the
    // pool: that loss is counted (ID-AC-061, record failure). The success record never is.
    List<String> lostRecords =
        logs.events().stream()
            .filter(event -> event.getLoggerName().endsWith("IdMsAuditService"))
            .map(event -> event.getFormattedMessage())
            .filter(message -> message.contains("audit persistence failed"))
            .filter(message -> message.contains("correlationId=" + reply.correlationId()))
            .toList();
    assertThat(lostRecords)
        .as("the success record is not reported as a lost record")
        .allSatisfy(message -> assertThat(message).contains("result=FAILURE"))
        .allSatisfy(LostRecordLine::assertCarriesRecordIdentity);
    assertThat(count("id_ms_audit_write_failure_count") - auditFailures)
        .as("only the lost failure records, if any, are counted; the lost success record is not")
        .isEqualTo((double) lostRecords.size());
    assertThat(count("id_ms_db_error_count") - dbErrors).isEqualTo(1.0);
    assertThat(count("id_ms_db_circuit_breaker_open_count") - breaker).isEqualTo(1.0);
    assertThat(
            logs.events("IdMsAuditService", Level.ERROR).stream()
                .filter(event -> event.getFormattedMessage().contains("audit persistence failed"))
                .filter(event -> event.getFormattedMessage().contains(reply.correlationId()))
                .filter(
                    event ->
                        event.getKeyValuePairs() != null
                            && event.getKeyValuePairs().stream()
                                .anyMatch(
                                    pair ->
                                        "record".equals(pair.key) && "success".equals(pair.value))))
        .as("no line of a lost success record: the change was not kept without it")
        .isEmpty();
  }
}

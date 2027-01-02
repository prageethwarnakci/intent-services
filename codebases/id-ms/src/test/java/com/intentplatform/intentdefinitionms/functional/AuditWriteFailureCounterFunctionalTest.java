package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.FailingAuditInsertTrigger;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.functional.support.LostRecordLine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A refused audit write is counted (OpenSpec change {@code id-ms-audit-retention}, task 3.7;
 * capability {@code id-ms-audit-retention}, requirement "The purge and the audit writes are
 * observable", scenario "A failed audit write"; ID MS specification 3.17 "Metrics"; ID-AC-057).
 * {@code id_ms_audit_write_failure_count} rises by one each time the write of an audit record fails
 * and the {@code audit persistence failed} line is logged; the response is what it would have been
 * with the store healthy (ADR-021 section 14.1).
 *
 * <p>The audit store really refuses the write: the application runs under {@code enforce} on a
 * database of its own, with a trigger that rejects every insert into {@code id_ms_audit}. Scope, as
 * the specification words it ("counts audit records whose write fails, each one also logged as
 * {@code audit persistence failed}"): the failures that {@code IdMsAuditService.persist} catches.
 * The success record of a state-changing request is counted too (ID-AC-059, tested in {@code
 * AuditWriteFailureRecordKindsFunctionalTest} and the PostgreSQL class); the paths tested here are
 * those whose only database write is the decision record: a read and a denial. The line is logged
 * at {@code ERROR} with {@code severity=CRITICAL}. H2 in PostgreSQL mode.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditWriteFailureCounterFunctionalTest extends GroupFunctionalTestBase {

  private static final Fixture FIXTURE = Fixture.ROLES_ENFORCE;
  private static final String CALLER = "audit-write-failure-caller";
  private static final String COUNTER = "id_ms_audit_write_failure_count";
  private static final String FAILED_LINE = "audit persistence failed";

  @Autowired private JdbcTemplate jdbc;
  @Autowired private MeterRegistry meterRegistry;

  @DynamicPropertySource
  static void application(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, FIXTURE);
    registry.add(
        "spring.datasource.url",
        () ->
            "jdbc:h2:mem:idms-audit-write-failure-counter;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1");
  }

  private void breakTheAuditStore() {
    jdbc.execute(
        "create trigger fail_audit_insert before insert on id_ms_audit for each row call \""
            + FailingAuditInsertTrigger.class.getName()
            + "\"");
  }

  private void repairTheAuditStore() {
    jdbc.execute("drop trigger if exists fail_audit_insert");
  }

  @BeforeEach
  void startHealthy() {
    repairTheAuditStore();
  }

  @AfterEach
  void leaveHealthy() {
    repairTheAuditStore();
  }

  private static String token(String... roles) {
    return GroupTestTokens.withRoles(List.of(roles), CALLER);
  }

  private double failures() {
    Counter counter = meterRegistry.find(COUNTER).counter();
    return counter == null ? 0.0 : counter.count();
  }

  /** The ERROR lines of the audit service that report a failed write of this request's record. */
  private List<String> failedWriteLines(String correlationId) {
    List<String> lines = new ArrayList<>();
    for (ILoggingEvent event : logs.events("IdMsAuditService", Level.ERROR)) {
      String message = event.getFormattedMessage();
      if (message.contains(FAILED_LINE) && message.contains("correlationId=" + correlationId)) {
        lines.add(message);
      }
    }
    return lines;
  }

  @Test
  @DisplayName("ID-AC-057: a healthy store writes the record and the counter does not move")
  void aHealthyStoreWritesTheRecordAndTheCounterDoesNotMove() {
    double before = failures();

    Reply reply = list(Request.with(token("busops")).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    check(onlyRowFor(reply)).decision("ALLOW");
    assertThat(failures() - before).as("no write failed").isZero();
    assertThat(failedWriteLines(reply.correlationId())).isEmpty();
  }

  @Test
  @DisplayName(
      "ID-AC-057: an allowed read whose record the store refuses is answered as before, counted once and logged once")
  void aRefusedRecordOfAnAllowedReadIsCountedOnceAndLoggedOnce() {
    Reply healthy = list(Request.with(token("busops")).group(GROUP_ONE));
    assertThat(healthy.status()).isEqualTo(200);
    breakTheAuditStore();
    double before = failures();

    Reply outage = list(Request.with(token("busops")).group(GROUP_ONE));

    assertThat(outage.status()).as(outage.shortBody()).isEqualTo(200);
    assertThat(outage.header("X-Total-Count")).isEqualTo(healthy.header("X-Total-Count"));
    assertThat(rowsFor(outage.correlationId())).as("the store refused the row").isEmpty();
    assertThat(failures() - before).as("one failed record, one failure").isEqualTo(1.0);
    assertThat(failedWriteLines(outage.correlationId()))
        .as("the audit persistence failed line of this request, next to the count")
        .hasSize(1)
        .allSatisfy(LostRecordLine::assertCarriesRecordIdentity);
  }

  @Test
  @DisplayName(
      "ID-AC-057: a denial whose record the store refuses is the same 403, counted once and logged once")
  void aRefusedRecordOfADenialIsCountedOnceAndLoggedOnce() {
    // g1 holds busops only, so a token that claims devops is a role mismatch.
    Reply healthy = list(Request.with(token("devops")).group(GROUP_ONE));
    assertSecurityErrorResponse(healthy, 403, "FORBIDDEN", "GROUP_ROLE_MISMATCH");
    breakTheAuditStore();
    double before = failures();

    Reply outage = list(Request.with(token("devops")).group(GROUP_ONE));

    assertSecurityErrorResponse(outage, 403, "FORBIDDEN", "GROUP_ROLE_MISMATCH");
    assertThat(outage.body()).isEqualTo(healthy.body());
    assertThat(rowsFor(outage.correlationId())).isEmpty();
    assertThat(failures() - before).isEqualTo(1.0);
    assertThat(failedWriteLines(outage.correlationId()))
        .hasSize(1)
        .allSatisfy(LostRecordLine::assertCarriesRecordIdentity);
  }

  @Test
  @DisplayName("ID-AC-057: the counter rises by one for each failed record, and no more")
  void theCounterRisesByOneForEachFailedRecord() {
    breakTheAuditStore();
    double before = failures();
    List<Reply> replies = new ArrayList<>();

    for (int i = 0; i < 5; i++) {
      replies.add(list(Request.with(token("busops")).group(GROUP_ONE)));
    }

    assertThat(replies).allSatisfy(reply -> assertThat(reply.status()).isEqualTo(200));
    assertThat(failures() - before).as("five requests, five failed records").isEqualTo(5.0);
    for (Reply reply : replies) {
      assertThat(failedWriteLines(reply.correlationId()))
          .hasSize(1)
          .allSatisfy(LostRecordLine::assertCarriesRecordIdentity);
    }
  }

  @Test
  @DisplayName(
      "ID-AC-057: once the store accepts rows again the counter stays and the records are written")
  void onceTheStoreRecoversTheCounterStaysAndRecordsAreWritten() {
    breakTheAuditStore();
    list(Request.with(token("busops")).group(GROUP_ONE));
    repairTheAuditStore();
    double afterTheOutage = failures();

    Reply recovered = list(Request.with(token("busops")).group(GROUP_ONE));

    assertThat(recovered.status()).isEqualTo(200);
    check(onlyRowFor(recovered)).decision("ALLOW");
    assertThat(failures()).as("a successful write adds nothing").isEqualTo(afterTheOutage);
  }
}

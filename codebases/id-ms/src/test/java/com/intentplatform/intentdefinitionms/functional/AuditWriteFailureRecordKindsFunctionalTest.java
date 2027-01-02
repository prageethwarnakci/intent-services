package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.FaultyAuditInsertTrigger;
import com.intentplatform.intentdefinitionms.functional.support.FaultyAuditInsertTrigger.Fault;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupSendOnce;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.functional.support.LostRecordLine;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.event.KeyValuePair;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A failed audit write of each record kind is critical, counted and changes nothing (OpenSpec
 * change {@code chore-1441-audit-write-failure}, task 2.2 and 2.3; ID MS specification 3.18 "A
 * failed write"; ID-AC-059, ID-AC-061, ID-AC-062). The three kinds are the {@code success} record
 * of a state change, the {@code decision} record of a read and the {@code failure} record of a
 * rejected request. For each: the answer is the one a healthy store gives, the counter {@code
 * id_ms_audit_write_failure_count} rises by one, and exactly one {@code ERROR} line {@code audit
 * persistence failed} carries {@code severity=CRITICAL} and {@code record=<kind>} as key-value
 * pairs, every field of the lost record, and the failure type without the message of the failure.
 *
 * <p>The fault is injected in the database, by a trigger on {@code id_ms_audit} (that the audit row
 * is refused is the database's doing, so it is independent of whether the service writes through
 * the repository or through plain JDBC). The application runs under {@code enforce} on a database
 * of its own. H2 in PostgreSQL mode: the abort of a PostgreSQL transaction is covered by {@code
 * AuditWriteFailurePostgresFunctionalTest}.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditWriteFailureRecordKindsFunctionalTest extends GroupFunctionalTestBase {

  private static final Fixture FIXTURE = Fixture.ROLES_ENFORCE;
  private static final String CALLER = "audit-record-kinds-caller";
  private static final String DATABASE = "idms-audit-write-failure-kinds";
  private static final String URL =
      "jdbc:h2:mem:" + DATABASE + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1";
  private static final String COUNTER = "id_ms_audit_write_failure_count";
  private static final String FAILED_LINE = "audit persistence failed";
  private static final String TRIGGER = "fail_audit_insert";

  @Autowired private JdbcTemplate jdbc;
  @Autowired private MeterRegistry meterRegistry;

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

  @BeforeEach
  void startHealthy() {
    FaultyAuditInsertTrigger.disarm();
    jdbc.execute("drop trigger if exists " + TRIGGER);
  }

  @AfterEach
  void leaveHealthy() {
    FaultyAuditInsertTrigger.disarm();
    jdbc.execute("drop trigger if exists " + TRIGGER);
  }

  /** The trigger refuses the audit rows of {@code operations}, or every row when none is named. */
  private void refuseAuditRows(String... operations) {
    jdbc.execute(
        "create trigger "
            + TRIGGER
            + " before insert on id_ms_audit for each row call \""
            + FaultyAuditInsertTrigger.class.getName()
            + "\"");
    FaultyAuditInsertTrigger.arm(Fault.REFUSE_INSERT, URL, operations);
  }

  private static String devops() {
    return GroupTestTokens.withRoles(List.of("devops"), CALLER);
  }

  private static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  private Reply once(HttpMethod method, String path, Request request) {
    return GroupSendOnce.send(port, method, path, request);
  }

  private Reply createOnce() {
    return once(
        HttpMethod.POST,
        SPEC_BASE,
        Request.with(devops())
            .group(GROUP_TWO)
            .body(
                NaasFixtures.completeCreate(
                    naasFixtureJdbc,
                    "{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"Kinds Spec\"}")));
  }

  private Reply activateOnce(Reply created) {
    return once(
        HttpMethod.PUT,
        SPEC_BASE + "/draft/" + draftIdOf(created),
        Request.with(devops())
            .group(GROUP_TWO)
            .ifMatch(created.header("ETag"))
            .body(activationBody(SHARED_KEY)));
  }

  private double failures() {
    Counter counter = meterRegistry.find(COUNTER).counter();
    return counter == null ? 0.0 : counter.count();
  }

  /** The ERROR lines of the audit service that report a failed write of this request's record. */
  private List<ILoggingEvent> failedLines(String correlationId) {
    return logs.events("IdMsAuditService", Level.ERROR).stream()
        .filter(event -> event.getFormattedMessage().contains(FAILED_LINE))
        .filter(event -> event.getFormattedMessage().contains("correlationId=" + correlationId))
        .toList();
  }

  /** Every line of the audit service, of any level, that names a failed write of this request. */
  private List<ILoggingEvent> anyFailedLines(String correlationId) {
    return logs.events().stream()
        .filter(event -> event.getLoggerName().endsWith("IdMsAuditService"))
        .filter(event -> event.getFormattedMessage().contains(FAILED_LINE))
        .filter(event -> event.getFormattedMessage().contains("correlationId=" + correlationId))
        .toList();
  }

  private static Map<String, String> keyValues(ILoggingEvent event) {
    List<KeyValuePair> pairs = event.getKeyValuePairs();
    assertThat(pairs).as("key-value pairs of the line").isNotNull();
    return pairs.stream()
        .collect(Collectors.toMap(pair -> pair.key, pair -> String.valueOf(pair.value)));
  }

  /**
   * The one critical line of a lost record: ERROR, the two key-value pairs, the fields of the
   * record in the message, the failure type and neither the message nor the stack of the failure.
   */
  private ILoggingEvent assertOneCriticalLine(
      Reply reply, String record, String operation, String result, String reasonCode) {
    List<ILoggingEvent> lines = failedLines(reply.correlationId());
    assertThat(lines).as("ERROR lines of the failed write of %s", reply.correlationId()).hasSize(1);
    assertThat(anyFailedLines(reply.correlationId()))
        .as("no other line of the failed write, at any level")
        .hasSize(1);
    ILoggingEvent line = lines.get(0);
    assertThat(keyValues(line))
        .containsEntry("severity", "CRITICAL")
        .containsEntry("record", record);
    String message = line.getFormattedMessage();
    LostRecordLine.assertCarriesRecordIdentity(message);
    assertThat(message)
        .startsWith(FAILED_LINE)
        .contains("operation=" + operation)
        .contains("correlationId=" + reply.correlationId())
        .contains("result=" + result)
        .contains("reasonCode=" + reasonCode)
        .contains("resourceId=")
        .containsPattern("errorType=[A-Za-z]+");
    assertThat(message)
        .as("the message of the failure")
        .doesNotContain(FaultyAuditInsertTrigger.SECRET_DETAIL);
    assertThat(line.getThrowableProxy()).as("no stack, which carries the message").isNull();
    assertThat(
            line.getArgumentArray() == null
                ? ""
                : String.join(
                    " ",
                    java.util.Arrays.stream(line.getArgumentArray()).map(String::valueOf).toList()))
        .doesNotContain(FaultyAuditInsertTrigger.SECRET_DETAIL);
    return line;
  }

  private void assertNoFailureLineAndNoCount(Reply reply, double before) {
    assertThat(failures() - before).as("nothing failed, nothing counted").isZero();
    assertThat(anyFailedLines(reply.correlationId())).isEmpty();
  }

  // ---- the success record -----------------------------------------------------------------------

  @Test
  @DisplayName("ID-AC-059: a create whose success record the store refuses is 201, stored, counted")
  void aCreateWhoseSuccessRecordIsRefusedIsKept() {
    long specifications = recordRepository.count();
    refuseAuditRows();
    double before = failures();

    Reply reply = createOnce();

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    assertThat(recordRepository.count()).as("the change is kept").isEqualTo(specifications + 1);
    assertThat(rowsFor(reply.correlationId())).as("no success record is stored").isEmpty();
    assertThat(failures() - before).as("one lost record, one count").isEqualTo(1.0);
    ILoggingEvent line =
        assertOneCriticalLine(
            reply, "success", "CREATE_SPECIFICATION", "SUCCESS", "SPECIFICATION_CREATED");
    // The success record of a create holds the draftId it assigned (ID-AC-122 (f)).
    String draftId = json(reply).path("draftId").asText();
    assertThat(line.getFormattedMessage())
        .contains("resourceId=" + draftId + " ")
        .contains("specKey=" + SHARED_KEY)
        .contains("newLifecycleStatus=DRAFT");
  }

  @Test
  @DisplayName("ID-AC-059: a draft replace whose success record is refused is 200 and is kept")
  void aDraftReplaceWhoseSuccessRecordIsRefusedIsKept() {
    Reply created = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    String draftId = draftIdOf(created);
    refuseAuditRows();
    double before = failures();

    Reply reply =
        once(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + draftId,
            Request.with(devops())
                .group(GROUP_TWO)
                .ifMatch(created.header("ETag"))
                .body("{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"Replaced Name\"}"));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(recordRepository.findByDraftId(draftId).orElseThrow().getResourceBody())
        .as("the replacement is kept")
        .contains("Replaced Name");
    assertThat(rowsFor(reply.correlationId())).isEmpty();
    assertThat(failures() - before).isEqualTo(1.0);
    ILoggingEvent line =
        assertOneCriticalLine(
            reply,
            "success",
            "REPLACE_DRAFT_SPECIFICATION",
            "SUCCESS",
            "DRAFT_SPECIFICATION_REPLACED");
    assertThat(line.getFormattedMessage())
        .contains("previousLifecycleStatus=DRAFT")
        .contains("newLifecycleStatus=DRAFT");
  }

  @Test
  @DisplayName("ID-AC-059: a draft patch whose success record is refused is 200 and is kept")
  void aDraftPatchWhoseSuccessRecordIsRefusedIsKept() {
    Reply created = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    String draftId = draftIdOf(created);
    refuseAuditRows();
    double before = failures();

    Reply reply =
        once(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + draftId,
            Request.with(devops())
                .group(GROUP_TWO)
                .ifMatch(created.header("ETag"))
                .body("{\"name\": \"Patched Name\"}"));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(recordRepository.findByDraftId(draftId).orElseThrow().getResourceBody())
        .contains("Patched Name");
    assertThat(rowsFor(reply.correlationId())).isEmpty();
    assertThat(failures() - before).isEqualTo(1.0);
    assertOneCriticalLine(
        reply, "success", "PATCH_DRAFT_SPECIFICATION", "SUCCESS", "DRAFT_SPECIFICATION_UPDATED");
  }

  @Test
  @DisplayName("ID-AC-059: a draft delete whose success record is refused is 204 and is kept")
  void aDraftDeleteWhoseSuccessRecordIsRefusedIsKept() {
    Reply created = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    String draftId = draftIdOf(created);
    refuseAuditRows();
    double before = failures();

    Reply reply =
        once(
            HttpMethod.DELETE,
            SPEC_BASE + "/draft/" + draftId,
            Request.with(devops()).group(GROUP_TWO).ifMatch(created.header("ETag")));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(204);
    assertThat(recordRepository.findByDraftId(draftId)).as("the delete is kept").isEmpty();
    assertThat(rowsFor(reply.correlationId())).isEmpty();
    assertThat(failures() - before).isEqualTo(1.0);
    ILoggingEvent line =
        assertOneCriticalLine(
            reply,
            "success",
            "DELETE_DRAFT_SPECIFICATION",
            "SUCCESS",
            "DRAFT_SPECIFICATION_DELETED");
    assertThat(line.getFormattedMessage()).contains("previousLifecycleStatus=DRAFT");
  }

  @Test
  @DisplayName("ID-AC-059: an activation whose success record is refused is 200 and is kept")
  void anActivationWhoseSuccessRecordIsRefusedIsKept() {
    Reply created = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    String draftId = draftIdOf(created);
    refuseAuditRows();
    double before = failures();

    Reply reply = activateOnce(created);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(recordRepository.findByDraftId(draftId).orElseThrow().getLifecycleStatus().name())
        .as("the activation is kept")
        .isEqualTo("ACTIVE");
    assertThat(rowsFor(reply.correlationId())).isEmpty();
    // The activation may also retire an earlier active version; each record is its own loss.
    assertThat(failures() - before).isGreaterThanOrEqualTo(1.0);
    List<ILoggingEvent> lines = failedLines(reply.correlationId());
    assertThat(lines).isNotEmpty();
    assertThat(lines)
        .allSatisfy(line -> assertThat(keyValues(line)).containsEntry("record", "success"));
    assertThat(lines.stream().map(ILoggingEvent::getFormattedMessage))
        .anyMatch(
            message ->
                message.contains("operation=ACTIVATE_SPECIFICATION")
                    && message.contains("previousLifecycleStatus=DRAFT")
                    && message.contains("newLifecycleStatus=ACTIVE")
                    && message.contains("version="));
  }

  // ---- an activation that retires a version ----------------------------------------------------

  @Test
  @DisplayName("ID-AC-062: when only the retire-previous record is refused the activation commits")
  void onlyTheRetirePreviousRecordIsRefused() {
    Reply first = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    assertThat(activateOnce(first).status()).isEqualTo(200);
    Reply second = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    refuseAuditRows("RETIRE_PREVIOUS_ACTIVE_SPECIFICATION");
    double before = failures();

    Reply reply = activateOnce(second);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(
            recordRepository
                .findByDraftId(draftIdOf(second))
                .orElseThrow()
                .getLifecycleStatus()
                .name())
        .isEqualTo("ACTIVE");
    assertThat(
            recordRepository
                .findByDraftId(draftIdOf(first))
                .orElseThrow()
                .getLifecycleStatus()
                .name())
        .as("the earlier version is retired")
        .isEqualTo("RETIRED");
    assertThat(rowsFor(reply.correlationId()))
        .extracting(IdMsAuditRecord::getOperation)
        .as("the other record of the effect is stored")
        .containsExactly("ACTIVATE_SPECIFICATION");
    assertThat(failures() - before).as("one lost record").isEqualTo(1.0);
    ILoggingEvent line =
        assertOneCriticalLine(
            reply,
            "success",
            "RETIRE_PREVIOUS_ACTIVE_SPECIFICATION",
            "SUCCESS",
            "PREVIOUS_ACTIVE_SPECIFICATION_RETIRED");
    assertThat(line.getFormattedMessage())
        .contains("previousLifecycleStatus=ACTIVE")
        .contains("newLifecycleStatus=RETIRED");
  }

  @Test
  @DisplayName("ID-AC-062: when only the activate record is refused the activation commits")
  void onlyTheActivateRecordIsRefused() {
    Reply first = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    assertThat(activateOnce(first).status()).isEqualTo(200);
    Reply second = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    refuseAuditRows("ACTIVATE_SPECIFICATION");
    double before = failures();

    Reply reply = activateOnce(second);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(
            recordRepository
                .findByDraftId(draftIdOf(first))
                .orElseThrow()
                .getLifecycleStatus()
                .name())
        .isEqualTo("RETIRED");
    assertThat(rowsFor(reply.correlationId()))
        .extracting(IdMsAuditRecord::getOperation)
        .as("the other record of the effect is stored")
        .containsExactly("RETIRE_PREVIOUS_ACTIVE_SPECIFICATION");
    assertThat(failures() - before).isEqualTo(1.0);
    assertOneCriticalLine(
        reply, "success", "ACTIVATE_SPECIFICATION", "SUCCESS", "SPECIFICATION_ACTIVATED");
  }

  // ---- the decision record ----------------------------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-061: a read whose decision record is refused is answered as before and critical")
  void aReadWhoseDecisionRecordIsRefusedIsCritical() {
    Reply healthy = list(Request.with(busops()).group(GROUP_ONE));
    assertThat(healthy.status()).isEqualTo(200);
    refuseAuditRows();
    double before = failures();

    Reply reply = list(Request.with(busops()).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.header("X-Total-Count")).isEqualTo(healthy.header("X-Total-Count"));
    assertThat(rowsFor(reply.correlationId())).isEmpty();
    assertThat(failures() - before).isEqualTo(1.0);
    assertOneCriticalLine(
        reply, "decision", "GET_/intentManagement/v5/intentSpecification", "SUCCESS", "");
  }

  // ---- the failure record -----------------------------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-061: a rejected request whose failure record is refused is the same 422 and critical")
  void aRejectedRequestWhoseFailureRecordIsRefusedIsCritical() {
    String invalid = "{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"\"}";
    Reply healthy = post(SPEC_BASE, Request.with(devops()).group(GROUP_TWO).body(invalid));
    assertThat(healthy.status()).isEqualTo(422);
    refuseAuditRows();
    double before = failures();

    Reply reply = post(SPEC_BASE, Request.with(devops()).group(GROUP_TWO).body(invalid));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(422);
    assertThat(json(reply).path("reason").asText())
        .isEqualTo(json(healthy).path("reason").asText());
    assertThat(rowsFor(reply.correlationId())).isEmpty();
    assertThat(failures() - before).isEqualTo(1.0);
    assertOneCriticalLine(reply, "failure", "CREATE_SPECIFICATION", "FAILURE", "VALIDATION_FAILED");
  }

  @Test
  @DisplayName("Failure record: a 500 whose failure record is refused is the same 500, critical")
  void aServerErrorWhoseFailureRecordIsRefusedIsCritical() {
    // A stored body that cannot be read is a server defect (ID-AC-092): 500 UNEXPECTED_ERROR.
    String draftId = "kinds-defect-draft";
    recordRepository.save(
        new IntentSpecificationRecord(
            "kinds-defect-spec",
            SHARED_KEY,
            draftId,
            "v9.9.9",
            SpecificationLifecycleStatus.DRAFT,
            "kinds-defect-spec",
            "etag-kinds-defect",
            "not-valid-json",
            null,
            null,
            NaasFixtures.naasIdFor(SHARED_KEY),
            BigInteger.ONE));
    try {
      Reply healthy = get(SPEC_BASE + "/draft/" + draftId, Request.with(devops()).group(GROUP_TWO));
      assertThat(healthy.status()).isEqualTo(500);
      assertThat(rowsFor(healthy.correlationId()))
          .as("with a healthy store the 500 stores one failure record (ID-AC-121)")
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.getResult()).isEqualTo("FAILURE");
                assertThat(row.getReasonCode()).isEqualTo("UNEXPECTED_ERROR");
              });
      refuseAuditRows();
      double before = failures();

      Reply reply = get(SPEC_BASE + "/draft/" + draftId, Request.with(devops()).group(GROUP_TWO));

      assertThat(reply.status()).as(reply.shortBody()).isEqualTo(500);
      assertThat(json(reply).path("reason").asText())
          .isEqualTo(json(healthy).path("reason").asText());
      assertThat(rowsFor(reply.correlationId())).isEmpty();
      assertThat(failures() - before).isEqualTo(1.0);
      assertOneCriticalLine(
          reply, "failure", "GET_" + SPEC_BASE + "/draft/{draftId}", "FAILURE", "UNEXPECTED_ERROR");
    } finally {
      recordRepository.deleteById(draftId);
    }
  }

  // ---- negatives: a healthy write -------------------------------------------------------------

  @Test
  @DisplayName("Negative: a create with a healthy store logs no failed write and does not count")
  void aHealthyCreateLogsNoFailedWriteAndDoesNotCount() {
    double before = failures();

    Reply reply = createOnce();

    assertThat(reply.status()).isEqualTo(201);
    check(onlyRowFor(reply)).operation("CREATE_SPECIFICATION").result("SUCCESS");
    assertNoFailureLineAndNoCount(reply, before);
  }

  @Test
  @DisplayName("Negative: a read and a rejection with a healthy store log no failed write")
  void aHealthyReadAndRejectionLogNoFailedWrite() {
    double before = failures();

    Reply read = list(Request.with(busops()).group(GROUP_ONE));
    Reply rejected =
        post(
            SPEC_BASE,
            Request.with(devops())
                .group(GROUP_TWO)
                .body("{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"\"}"));

    assertThat(read.status()).isEqualTo(200);
    assertThat(rejected.status()).isEqualTo(422);
    assertNoFailureLineAndNoCount(read, before);
    assertNoFailureLineAndNoCount(rejected, before);
  }
}

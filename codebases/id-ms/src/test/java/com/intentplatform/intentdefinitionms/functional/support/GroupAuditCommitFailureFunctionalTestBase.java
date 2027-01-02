package com.intentplatform.intentdefinitionms.functional.support;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import com.intentplatform.intentdefinitionms.persistence.WebhookDeliveryOutboxRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * The success record of a state-changing request when the audit store refuses its write (OpenSpec
 * change {@code chore-1441-audit-write-failure}; ID MS specification 3.18 "Success record of a
 * state change"; ID-AC-059). The same cases run in {@code off}, {@code observe} and {@code
 * enforce}; a subclass names the mode and its rules file.
 *
 * <p>The audit store really refuses the write: the application runs on a database of its own (its
 * name is the subclass's, so the shared test database of the other classes is never touched) with a
 * trigger that rejects every insert into {@code id_ms_audit}. The refusal comes from the database,
 * which a double standing in front of the repository cannot show. The trigger is dropped after
 * every test and the database is shut down after the class, whatever the outcome. H2 in PostgreSQL
 * mode; the PostgreSQL behaviour is proven in {@code AuditWriteFailurePostgresFunctionalTest}.
 *
 * <p>The rule under test (ID-AC-059): the success record is written in the transaction of the
 * change under a savepoint. A refused insert is rolled back to the savepoint, the change commits
 * without the row, the answer is the normal one ({@code 201} or {@code 200}), {@code
 * id_ms_audit_write_failure_count} rises by one and one {@code ERROR} line with {@code
 * severity=CRITICAL} and {@code record=success} is logged. A read or a denial writes its decision
 * record outside a business transaction, with the same handling.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class GroupAuditCommitFailureFunctionalTestBase extends GroupFunctionalTestBase {

  protected static final String CALLER = "audit-commit-failure-caller";
  private static final String TRIGGER = "fail_audit_insert";

  @Autowired protected JdbcTemplate jdbc;
  @Autowired protected WebhookDeliveryOutboxRepository outboxRepository;
  @Autowired protected MeterRegistry meterRegistry;

  protected double lostRecords() {
    Counter counter = meterRegistry.find("id_ms_audit_write_failure_count").counter();
    return counter == null ? 0.0 : counter.count();
  }

  /** The one ERROR line of a lost success record of this request, with its key-values. */
  protected void assertOneCriticalSuccessLine(Reply reply, String operation) {
    assertCriticalSuccessLines(reply, operation);
  }

  /** Exactly one ERROR line of this request for the lost success record of {@code operation}. */
  protected void assertCriticalSuccessLines(Reply reply, String operation) {
    List<ILoggingEvent> lines =
        logs.events("IdMsAuditService", Level.ERROR).stream()
            .filter(e -> e.getFormattedMessage().contains("audit persistence failed"))
            .filter(e -> e.getFormattedMessage().contains(reply.correlationId()))
            .filter(e -> e.getFormattedMessage().contains("operation=" + operation + " "))
            .toList();
    assertThat(lines).as("ERROR lines of the lost %s record", operation).hasSize(1);
    assertThat(lines.get(0).getKeyValuePairs())
        .extracting(pair -> pair.key + "=" + pair.value)
        .contains("severity=CRITICAL", "record=success");
    assertThat(lines.get(0).getFormattedMessage()).contains("operation=" + operation);
    LostRecordLine.assertCarriesRecordIdentity(lines.get(0).getFormattedMessage());
  }

  /** The decision a bound, allowed request carries in this mode; {@code null} in mode off. */
  protected abstract String allowDecision();

  /** The policy version of the rules file of this mode. */
  protected abstract String policyVersion();

  // ---- the private database and the trigger ----------------------------------------------------

  private static String privateDatabaseUrl(String name) {
    return "jdbc:h2:mem:" + name + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1";
  }

  /** Points the application at a database of its own, which no other test class uses. */
  protected static void registerPrivateDatabase(DynamicPropertyRegistry registry, String name) {
    registry.add("spring.datasource.url", () -> privateDatabaseUrl(name));
  }

  /** Shuts the private database down, so nothing of it outlives the class. */
  protected static void dropPrivateDatabase(String name) {
    try (Connection connection = DriverManager.getConnection(privateDatabaseUrl(name), "sa", "");
        Statement statement = connection.createStatement()) {
      statement.execute("SHUTDOWN");
    } catch (SQLException e) {
      throw new IllegalStateException("could not drop the private database " + name, e);
    }
  }

  protected void breakTheAuditStore() {
    jdbc.execute(
        "create trigger "
            + TRIGGER
            + " before insert on id_ms_audit for each row call \""
            + FailingAuditInsertTrigger.class.getName()
            + "\"");
  }

  protected void repairTheAuditStore() {
    jdbc.execute("drop trigger if exists " + TRIGGER);
  }

  @AfterEach
  void leaveTheAuditStoreHealthy() {
    repairTheAuditStore();
  }

  // ---- what a test needs -----------------------------------------------------------------------

  /**
   * One request sent exactly once. The HTTP client of the functional tests waits {@code
   * Retry-After} and re-sends a request that was answered {@code 503}, which would run the request
   * twice and make each of these tests wait 30 seconds.
   */
  protected Reply sendOnce(HttpMethod method, String path, Request request) {
    HttpEntity<String> entity = request.toEntity();
    return GroupRawWire.sendOnce(
        port, method.name(), path, entity.getHeaders(), entity.getBody(), request.correlationId());
  }

  protected Reply createOnce(String group, String specKey) {
    return sendOnce(
        HttpMethod.POST,
        SPEC_BASE,
        Request.with(devops())
            .group(group)
            .body(
                NaasFixtures.completeCreate(
                    naasFixtureJdbc,
                    "{\"specKey\": \"" + specKey + "\", \"name\": \"Group Test Spec\"}")));
  }

  protected Reply activateOnce(String group, String draftId, String etag, String specKey) {
    return sendOnce(
        HttpMethod.PUT,
        SPEC_BASE + "/draft/" + draftId,
        Request.with(devops()).group(group).ifMatch(etag).body(activationBody(specKey)));
  }

  protected String devops() {
    return GroupTestTokens.withRoles(List.of("devops"), CALLER);
  }

  protected String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  /** The 503 of a database failure, with the headers every outage answer carries. */
  protected void assertOutageResponse(Reply reply) {
    assertThat(reply.status()).as("status of %s", reply.shortBody()).isEqualTo(503);
    assertThat(json(reply).path("code").asText()).isEqualTo("SERVICE_UNAVAILABLE");
    assertThat(json(reply).path("reason").asText()).isEqualTo("ID_MS_DATABASE_UNAVAILABLE");
    assertThat(json(reply).path("status").asInt()).isEqualTo(503);
    assertThat(reply.header("Retry-After")).isEqualTo("30");
    assertThat(reply.header("Content-Type")).startsWith("application/json");
    assertThat(reply.header("Content-Language")).isEqualTo("en-AU");
    assertThat(reply.header("X-Platform-Extension")).isEqualTo("true");
    assertThat(reply.header("Cache-Control")).isEqualTo("no-store");
    assertThat(reply.header("X-Correlation-Id")).isEqualTo(reply.correlationId());
    assertThat(reply.body()).doesNotContain("<html").doesNotContain("Whitelabel");
  }

  /**
   * The decision line of the request is in the log: under {@code observe} and {@code enforce}
   * whether or not the row could be stored, and not at all under {@code off}, which makes no group
   * decision.
   */
  protected void assertDecisionLine(Reply reply, String expectedDecision) {
    List<String> lines = logs.decisionLines(reply.correlationId());
    if (allowDecision() == null) {
      assertThat(lines).as("off makes no group decision, so there is no decision line").isEmpty();
      return;
    }
    assertThat(String.join("\n", lines))
        .as("the decision line of %s", reply.correlationId())
        .contains("groupId=" + GROUP_TWO)
        .contains("decision=" + expectedDecision)
        .contains("policyVersion=" + policyVersion())
        .contains("correlationId=" + reply.correlationId());
  }

  /** The seven group columns of a row are those of a bound, allowed request of this mode. */
  protected void assertGroupFieldsOf(IdMsAuditRecord row, String derivedRole) {
    // The record of the version an activation retires is that of an effect: no group decision
    // fields in any mode (ID-AC-062); it keeps the caller.
    boolean effectRecord = "RETIRE_PREVIOUS_ACTIVE_SPECIFICATION".equals(row.getOperation());
    if (allowDecision() == null || effectRecord) {
      assertThat(row.getGroupId()).isNull();
      assertThat(row.getDerivedRoles()).isNull();
      assertThat(row.getTokenRoles()).isNull();
      assertThat(row.getPeerIdentity()).isNull();
      assertThat(row.getDecision()).isNull();
      assertThat(row.getGrantSource()).isNull();
      assertThat(row.getPolicyVersion()).isNull();
      if (effectRecord) {
        assertThat(row.getCallerIdentity()).isEqualTo(CALLER);
      }
      return;
    }
    check(row)
        .decision(allowDecision())
        .grantSource("group")
        .group(GROUP_TWO)
        .derivedRoles(derivedRole)
        .tokenRoles(derivedRole)
        .policyVersion(policyVersion())
        .caller(CALLER);
  }

  // ---- a bound create --------------------------------------------------------------------------

  @Test
  @DisplayName("A create whose audit row the database refuses is 201, stored, counted and critical")
  void aCreateWhoseAuditRowIsRefusedIsStillCreated() {
    long specifications = recordRepository.count();
    double before = lostRecords();
    breakTheAuditStore();

    Reply reply = createOnce(GROUP_TWO, SHARED_KEY);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    assertThat(recordRepository.count())
        .as("the specification is kept")
        .isEqualTo(specifications + 1);
    assertThat(rowsFor(reply.correlationId())).as("the store refused every row").isEmpty();
    assertThat(lostRecords() - before).as("one lost record, one count").isEqualTo(1.0);
    assertOneCriticalSuccessLine(reply, "CREATE_SPECIFICATION");
    assertDecisionLine(reply, allowDecision());
  }

  @Test
  @DisplayName("A create is stored, with its one row, once the audit table accepts rows again")
  void aCreateSucceedsOnceTheAuditTableRecovers() {
    long specifications = recordRepository.count();
    breakTheAuditStore();
    assertThat(createOnce(GROUP_TWO, SHARED_KEY).status()).isEqualTo(201);
    repairTheAuditStore();
    double before = lostRecords();

    Reply retried = createOnce(GROUP_TWO, SHARED_KEY);

    assertThat(retried.status()).as(retried.shortBody()).isEqualTo(201);
    assertThat(recordRepository.count()).isEqualTo(specifications + 2);
    IdMsAuditRecord row = onlyRowFor(retried);
    check(row).operation("CREATE_SPECIFICATION").result("SUCCESS").reason("SPECIFICATION_CREATED");
    assertGroupFieldsOf(row, "devops");
    assertThat(lostRecords() - before).as("a healthy write is not counted").isZero();
    assertDecisionLine(retried, allowDecision());
  }

  // ---- one more state-changing operation: an activation ----------------------------------------

  @Test
  @DisplayName(
      "An activation whose audit row the database refuses is 200, applied, counted and critical")
  void anActivationWhoseAuditRowIsRefusedIsStillApplied() {
    Reply created = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    String draftId = draftIdOf(created);
    IntentSpecificationRecord before = recordRepository.findByDraftId(draftId).orElseThrow();
    assertThat(before.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.DRAFT);
    // An earlier test may have left an ACTIVE version of the slice: activating then also retires it
    // and writes a second record, so the lost records are counted per record, not per request.
    boolean retiresAPrevious =
        recordRepository
            .findFirstBySpecKeyAndLifecycleStatusOrderByActivatedAtDesc(
                SHARED_KEY, SpecificationLifecycleStatus.ACTIVE)
            .isPresent();
    double lost = lostRecords();
    breakTheAuditStore();

    Reply activation = activateOnce(GROUP_TWO, draftId, created.header("ETag"), SHARED_KEY);

    assertThat(activation.status()).as(activation.shortBody()).isEqualTo(200);
    IntentSpecificationRecord after = recordRepository.findByDraftId(draftId).orElseThrow();
    assertThat(after.getLifecycleStatus())
        .as("the activation is kept")
        .isNotEqualTo(SpecificationLifecycleStatus.DRAFT);
    assertThat(rowsFor(activation.correlationId())).as("no audit row").isEmpty();
    assertThat(lostRecords() - lost)
        .as("one count per lost record")
        .isEqualTo(retiresAPrevious ? 2.0 : 1.0);
    assertCriticalSuccessLines(activation, "ACTIVATE_SPECIFICATION");
    if (retiresAPrevious) {
      assertCriticalSuccessLines(activation, "RETIRE_PREVIOUS_ACTIVE_SPECIFICATION");
    }
    assertDecisionLine(activation, allowDecision());
  }

  @Test
  @DisplayName("The next activation has its rows once the audit table recovers")
  void anActivationSucceedsOnceTheAuditTableRecovers() {
    Reply created = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    breakTheAuditStore();
    Reply first = activateOnce(GROUP_TWO, draftIdOf(created), created.header("ETag"), SHARED_KEY);
    assertThat(first.status()).as(first.shortBody()).isEqualTo(200);
    repairTheAuditStore();
    double before = lostRecords();
    Reply second = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);

    Reply retried = activateOnce(GROUP_TWO, draftIdOf(second), second.header("ETag"), SHARED_KEY);

    assertThat(retried.status()).as(retried.shortBody()).isEqualTo(200);
    assertThat(recordRepository.findByDraftId(draftIdOf(second)).orElseThrow().getLifecycleStatus())
        .isNotEqualTo(SpecificationLifecycleStatus.DRAFT);
    assertThat(rowsFor(retried.correlationId()))
        .extracting(IdMsAuditRecord::getOperation)
        .contains("ACTIVATE_SPECIFICATION");
    rowsFor(retried.correlationId()).forEach(row -> assertGroupFieldsOf(row, "devops"));
    assertThat(lostRecords() - before).as("healthy writes are not counted").isZero();
    assertDecisionLine(retried, allowDecision());
  }

  // ---- a read, with the same store --------------------------------------------------------------

  @Test
  @DisplayName(
      "An allowed retrieve is answered as with a healthy store, and its decision is logged")
  void anAllowedReadIsAnsweredAsWithAHealthyStore() {
    Reply created = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    String path = SPEC_BASE + "/draft/" + draftIdOf(created);
    Reply healthy = get(path, Request.with(busops()).group("g1"));
    assertThat(healthy.status()).as(healthy.shortBody()).isEqualTo(200);
    breakTheAuditStore();

    Reply outage = get(path, Request.with(busops()).group("g1"));

    assertThat(outage.status()).as(outage.shortBody()).isEqualTo(200);
    assertThat(outage.body()).isEqualTo(healthy.body());
    assertThat(outage.header("ETag")).isEqualTo(healthy.header("ETag"));
    assertThat(outage.header("Cache-Control")).isEqualTo(healthy.header("Cache-Control"));
    assertThat(rowsFor(outage.correlationId())).as("the store refused the row").isEmpty();
    if (allowDecision() != null) {
      assertThat(String.join("\n", logs.decisionLines(outage.correlationId())))
          .contains("groupId=g1")
          .contains("decision=" + allowDecision())
          .contains("policyVersion=" + policyVersion());
    } else {
      assertThat(logs.decisionLines(outage.correlationId())).isEmpty();
    }
  }

  // ---- a state-changing request that fails -----------------------------------------------------

  @Test
  @DisplayName("A create that fails validation is still 422 when the audit table refuses rows")
  void aFailedStateChangingRequestIsAnsweredAsBefore() {
    String invalid = "{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"\"}";
    Reply healthy = post(SPEC_BASE, Request.with(devops()).group(GROUP_TWO).body(invalid));
    assertThat(healthy.status()).as(healthy.shortBody()).isEqualTo(422);
    long specifications = recordRepository.count();
    long outboxRows = outboxRepository.count();
    breakTheAuditStore();

    Reply outage = post(SPEC_BASE, Request.with(devops()).group(GROUP_TWO).body(invalid));

    // The failure record is best effort: its refused write changes nothing about the answer.
    assertThat(outage.status()).as(outage.shortBody()).isEqualTo(422);
    assertThat(json(outage).path("code").asText()).isEqualTo(json(healthy).path("code").asText());
    assertThat(json(outage).path("reason").asText())
        .isEqualTo(json(healthy).path("reason").asText());
    assertThat(recordRepository.count()).isEqualTo(specifications);
    assertThat(outboxRepository.count()).isEqualTo(outboxRows);
    assertThat(rowsFor(outage.correlationId())).as("the store refused the row").isEmpty();
    assertDecisionLine(outage, allowDecision());
  }
}

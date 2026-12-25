package com.intentplatform.intentdefinitionms.functional.support;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import com.intentplatform.intentdefinitionms.persistence.WebhookDeliveryOutboxRepository;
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
 * The success record of a state-changing request is written with the change (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.21, answer 13; capability {@code
 * id-ms-group-audit}, requirement "The audit record is best effort and the loss is bounded",
 * scenarios "A state-changing request when the audit table rejects its insert" and "The audit table
 * recovers"; ID MS specification 3.15 "Modes"; ADR-021 14.1). The same cases run in {@code off},
 * {@code observe} and {@code enforce}; a subclass names the mode and its rules file.
 *
 * <p>The audit store really refuses the write: the application runs on a database of its own (its
 * name is the subclass's, so the shared test database of the other classes is never touched) with a
 * trigger that rejects every insert into {@code id_ms_audit}. The refusal comes from the database
 * at flush or commit, which a double standing in front of the repository cannot show. The trigger
 * is dropped after every test and the database is shut down after the class, whatever the outcome.
 * H2 in PostgreSQL mode, so this is a test of the service's handling of a refused write, not of the
 * production database.
 *
 * <p>The rule under test: the success record of a state-changing request is the operation's own
 * audit record, written in the transaction of the change, so a refused write rolls the change back
 * and the request answers {@code 503 ID_MS_DATABASE_UNAVAILABLE}; a read or a denial writes its
 * decision record outside a business transaction, so a refused write there is logged and the
 * response is unchanged.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class GroupAuditCommitFailureFunctionalTestBase extends GroupFunctionalTestBase {

  protected static final String CALLER = "audit-commit-failure-caller";
  private static final String TRIGGER = "fail_audit_insert";

  @Autowired protected JdbcTemplate jdbc;
  @Autowired protected WebhookDeliveryOutboxRepository outboxRepository;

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
            .body("{\"specKey\": \"" + specKey + "\", \"name\": \"Group Test Spec\"}"));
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
    if (allowDecision() == null) {
      assertThat(row.getGroupId()).isNull();
      assertThat(row.getDerivedRoles()).isNull();
      assertThat(row.getTokenRoles()).isNull();
      assertThat(row.getPeerIdentity()).isNull();
      assertThat(row.getDecision()).isNull();
      assertThat(row.getGrantSource()).isNull();
      assertThat(row.getPolicyVersion()).isNull();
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
  @DisplayName("A create whose audit row the database refuses is 503 and stores nothing")
  void aCreateWhoseAuditRowIsRefusedAnswers503AndStoresNothing() {
    long specifications = recordRepository.count();
    long outboxRows = outboxRepository.count();
    breakTheAuditStore();

    Reply reply = createOnce(GROUP_TWO, SHARED_KEY);

    assertOutageResponse(reply);
    assertThat(recordRepository.count()).as("no specification row").isEqualTo(specifications);
    assertThat(outboxRepository.count()).as("no webhook outbox row").isEqualTo(outboxRows);
    assertThat(rowsFor(reply.correlationId())).as("the store refused every row").isEmpty();
    assertDecisionLine(reply, allowDecision());
  }

  @Test
  @DisplayName("A create is stored, with its one row, once the audit table accepts rows again")
  void aCreateSucceedsOnceTheAuditTableRecovers() {
    long specifications = recordRepository.count();
    breakTheAuditStore();
    assertOutageResponse(createOnce(GROUP_TWO, SHARED_KEY));
    repairTheAuditStore();

    Reply retried = createOnce(GROUP_TWO, SHARED_KEY);

    assertThat(retried.status()).as(retried.shortBody()).isEqualTo(201);
    assertThat(recordRepository.count()).isEqualTo(specifications + 1);
    IdMsAuditRecord row = onlyRowFor(retried);
    check(row).operation("CREATE_SPECIFICATION").result("SUCCESS").reason("SPECIFICATION_CREATED");
    assertGroupFieldsOf(row, "devops");
    assertDecisionLine(retried, allowDecision());
  }

  // ---- one more state-changing operation: an activation ----------------------------------------

  @Test
  @DisplayName("An activation whose audit row the database refuses is 503 and changes nothing")
  void anActivationWhoseAuditRowIsRefusedChangesNothing() {
    Reply created = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    String draftId = draftIdOf(created);
    IntentSpecificationRecord before = recordRepository.findByDraftId(draftId).orElseThrow();
    assertThat(before.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.DRAFT);
    long specifications = recordRepository.count();
    long outboxRows = outboxRepository.count();
    breakTheAuditStore();

    Reply activation = activateOnce(GROUP_TWO, draftId, created.header("ETag"), SHARED_KEY);

    assertOutageResponse(activation);
    IntentSpecificationRecord after = recordRepository.findByDraftId(draftId).orElseThrow();
    assertThat(after.getLifecycleStatus())
        .as("the row keeps its earlier status")
        .isEqualTo(SpecificationLifecycleStatus.DRAFT);
    assertThat(after.getVersion())
        .as("the row keeps its earlier version")
        .isEqualTo(before.getVersion());
    assertThat(recordRepository.count())
        .as("no specification row appears")
        .isEqualTo(specifications);
    assertThat(outboxRepository.count()).as("no webhook outbox row").isEqualTo(outboxRows);
    assertThat(rowsFor(activation.correlationId())).isEmpty();
    assertDecisionLine(activation, allowDecision());
  }

  @Test
  @DisplayName("The same activation succeeds, with its one row, once the audit table recovers")
  void anActivationSucceedsOnceTheAuditTableRecovers() {
    Reply created = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    String draftId = draftIdOf(created);
    String etag = created.header("ETag");
    breakTheAuditStore();
    assertOutageResponse(activateOnce(GROUP_TWO, draftId, etag, SHARED_KEY));
    repairTheAuditStore();

    Reply retried = activateOnce(GROUP_TWO, draftId, etag, SHARED_KEY);

    assertThat(retried.status()).as(retried.shortBody()).isEqualTo(200);
    assertThat(recordRepository.findByDraftId(draftId).orElseThrow().getLifecycleStatus())
        .isNotEqualTo(SpecificationLifecycleStatus.DRAFT);
    IdMsAuditRecord row = onlyRowFor(retried);
    check(row).result("SUCCESS");
    assertGroupFieldsOf(row, "devops");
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

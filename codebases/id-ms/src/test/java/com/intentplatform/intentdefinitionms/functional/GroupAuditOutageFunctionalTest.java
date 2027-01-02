package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.FailingAuditInsertTrigger;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Denial load and audit outage (OpenSpec change {@code id-ms-group-authorization-phase-2-observe},
 * task 2.15; capability {@code id-ms-group-audit}, requirement "The audit record is best effort and
 * the loss is bounded", scenarios "Denial load" and "Audit outage"; ADR-021 14.1). The application
 * runs under {@code enforce} with a database of its own, so that the trigger that makes the audit
 * store refuse every insert touches no other test.
 *
 * <p>With the store refusing every write, each response is what it would have been with the store
 * healthy, and each decision is in the structured log line; nothing is retried, buffered or queued,
 * so the decisions of the outage are not stored when the store returns. A sustained burst of denied
 * requests keeps being answered and writes exactly one row each; the growth rate is printed on a
 * line starting {@code DENIAL-LOAD} for the evidence pack. The paths tested are those whose only
 * database write is the decision record (a read and the denials): a real failure in the middle of a
 * state-changing transaction is outside this class. H2 in PostgreSQL mode.
 */
class GroupAuditOutageFunctionalTest extends GroupFunctionalTestBase {

  private static final Fixture FIXTURE = Fixture.ROLES_ENFORCE;
  private static final String CALLER = "audit-outage-caller";
  private static final int BURST_REQUESTS = 200;
  private static final int BURST_THREADS = 8;

  @Autowired private JdbcTemplate jdbc;

  @DynamicPropertySource
  static void application(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, FIXTURE);
    registry.add(
        "spring.datasource.url",
        () ->
            "jdbc:h2:mem:idms-audit-outage;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1");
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

  // ---- the store refuses every write
  // ---------------------------------------------------------------

  @Test
  @DisplayName("Outage: an allowed read is answered as with a healthy store, and logged")
  void anAllowedReadIsAnsweredAsWithAHealthyStore() {
    Reply healthy = list(Request.with(token("busops")).group(GROUP_ONE));
    breakTheAuditStore();

    Reply outage = list(Request.with(token("busops")).group(GROUP_ONE));

    assertThat(healthy.status()).isEqualTo(200);
    assertThat(outage.status()).as(outage.shortBody()).isEqualTo(200);
    assertThat(outage.header("X-Total-Count")).isEqualTo(healthy.header("X-Total-Count"));
    assertThat(rowsFor(outage.correlationId())).as("the store refused the row").isEmpty();
    assertThat(String.join("\n", logs.decisionLines(outage.correlationId())))
        .contains("groupId=g1")
        .contains("decision=ALLOW")
        .contains("policyVersion=" + FIXTURE.sha256());
  }

  @Test
  @DisplayName("Outage: each refusal is the same answer as with a healthy store, and logged")
  void eachRefusalIsTheSameAnswerAndIsLogged() {
    List<Request> requests =
        List.of(
            Request.with(token("busops")), // no header
            Request.with(token("busops")).group("not valid!"), // malformed
            Request.with(token("busops")).group("g1", "g2"), // repeated
            Request.with(token("devops")).group(GROUP_ONE)); // a role the entry lacks
    List<String> reasons =
        List.of(
            "GROUP_CONTEXT_REQUIRED",
            "GROUP_HEADER_MALFORMED",
            "GROUP_HEADER_MALFORMED",
            "GROUP_ROLE_MISMATCH");
    List<Integer> statuses = List.of(403, 400, 400, 403);
    breakTheAuditStore();

    for (int i = 0; i < requests.size(); i++) {
      Reply reply = list(requests.get(i));

      assertSecurityErrorResponse(
          reply,
          statuses.get(i),
          statuses.get(i) == 400 ? "BAD_REQUEST" : "FORBIDDEN",
          reasons.get(i));
      assertThat(rowsFor(reply.correlationId())).isEmpty();
      assertThat(String.join("\n", logs.decisionLines(reply.correlationId())))
          .contains("decision=DENY")
          .contains("reasonCode=" + reasons.get(i))
          .contains("policyVersion=" + FIXTURE.sha256());
    }
  }

  @Test
  @DisplayName("Outage: nothing is retried, buffered or queued, so the lost decisions stay lost")
  void theLostDecisionsStayLost() {
    breakTheAuditStore();
    Reply lost = list(Request.with(token("busops")).group(GROUP_ONE));
    repairTheAuditStore();

    Reply next = list(Request.with(token("busops")).group(GROUP_ONE));

    assertThat(rowsFor(lost.correlationId())).isEmpty();
    check(onlyRowFor(next)).decision("ALLOW").group("g1");
    assertThat(rowsFor(lost.correlationId())).as("still lost after the store returned").isEmpty();
  }

  // ---- a burst of denied requests
  // ---------------------------------------------------------------------

  @Test
  @DisplayName(
      "Denial load: a sustained burst of denied requests is answered and writes one row each")
  void aBurstOfDeniedRequestsWritesOneRowEach() throws Exception {
    String runId = "load-" + UUID.randomUUID() + "-";
    ExecutorService pool = Executors.newFixedThreadPool(BURST_THREADS);
    List<Callable<Reply>> calls = new ArrayList<>();
    for (int i = 0; i < BURST_REQUESTS; i++) {
      String correlation = runId + i;
      // Authenticated, no x-group-id: each is denied with GROUP_CONTEXT_REQUIRED.
      calls.add(() -> list(Request.with(token("busops")).correlation(correlation)));
    }

    long started = System.nanoTime();
    List<Future<Reply>> futures = pool.invokeAll(calls, 120, TimeUnit.SECONDS);
    pool.shutdown();
    long elapsedMillis = Math.max(1, (System.nanoTime() - started) / 1_000_000);

    int denied = 0;
    for (Future<Reply> future : futures) {
      Reply reply = future.get();
      assertThat(reply.status())
          .as("every request is answered, none with a server error")
          .isEqualTo(403);
      assertThat(json(reply).path("reason").asText()).isEqualTo("GROUP_CONTEXT_REQUIRED");
      denied++;
    }
    List<IdMsAuditRecord> rows =
        auditRepository.findAll().stream()
            .filter(
                row -> row.getCorrelationId() != null && row.getCorrelationId().startsWith(runId))
            .toList();
    System.out.printf(
        "DENIAL-LOAD requests=%d rows=%d elapsedMs=%d rowsPerSecond=%.1f%n",
        denied, rows.size(), elapsedMillis, rows.size() * 1000.0 / elapsedMillis);

    assertThat(denied).isEqualTo(BURST_REQUESTS);
    assertThat(rows).as("one row per denied request").hasSize(BURST_REQUESTS);
    assertThat(rows)
        .allSatisfy(
            row -> {
              assertThat(row.getDecision()).isEqualTo("DENY");
              assertThat(row.getReasonCode()).isEqualTo("GROUP_CONTEXT_REQUIRED");
              assertThat(row.getGroupId()).isNull();
            });
    assertThat(rows.stream().map(IdMsAuditRecord::getCorrelationId).distinct().count())
        .isEqualTo(BURST_REQUESTS);
  }

  @Test
  @DisplayName("Denial load: a burst with the store refusing every write is still answered")
  void aBurstWithTheStoreDownIsStillAnswered() throws Exception {
    breakTheAuditStore();
    ExecutorService pool = Executors.newFixedThreadPool(BURST_THREADS);
    List<Callable<Reply>> calls = new ArrayList<>();
    for (int i = 0; i < 50; i++) {
      calls.add(() -> list(Request.with(token("busops"))));
    }

    List<Future<Reply>> futures = pool.invokeAll(calls, 120, TimeUnit.SECONDS);
    pool.shutdown();

    for (Future<Reply> future : futures) {
      Reply reply = future.get();
      assertThat(reply.status()).isEqualTo(403);
      assertThat(json(reply).path("reason").asText()).isEqualTo("GROUP_CONTEXT_REQUIRED");
      assertThat(rowsFor(reply.correlationId())).isEmpty();
    }
  }
}

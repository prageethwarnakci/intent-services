package com.intentplatform.intentdefinitionms.persistence;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.days;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.h2Url;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ids;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.seed;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.AuditPurgeTrigger;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * No request waits for the purge (OpenSpec change {@code id-ms-audit-retention}, task 3.8;
 * capability {@code id-ms-audit-retention}, requirement "At most one purge batch runs at a time
 * across replicas", scenario "Requests during a purge"; ID-AC-057).
 *
 * <p>The real application runs under {@code enforce} with the purge enabled, a schedule that never
 * fires, and a database of its own. A purge batch is held open inside its transaction, after it has
 * deleted its rows and before it commits, by an H2 trigger that waits for the test. While it is
 * held, a checked read and a checked state change are sent over HTTP: each must be answered as
 * usual within the time limit and write its audit record. The batch is then released and the purge
 * ends. H2 in PostgreSQL mode, so this shows that the purge's statement takes no lock that an audit
 * insert needs there; the same fact on PostgreSQL is shown on the kind stack.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditRetentionRequestDuringBatchTest extends GroupFunctionalTestBase {

  private static final Fixture FIXTURE = Fixture.ROLES_ENFORCE;
  private static final String DATABASE = "idms-audit-retention-request";
  private static final String CALLER = "audit-retention-caller";
  private static final String GET = "GET /intentManagement/v5/intentSpecification/ispec-1";
  private static final int REQUEST_LIMIT_SECONDS = 20;

  @Autowired private AuditRetentionJob job;
  @Autowired private JdbcTemplate jdbc;

  @DynamicPropertySource
  static void application(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, FIXTURE);
    registry.add("spring.datasource.url", () -> h2Url(DATABASE));
    registry.add("intent.audit.retention.enabled", () -> "true");
    registry.add("intent.audit.retention.dry-run", () -> "false");
    registry.add("intent.audit.retention.allowed-read-days", () -> "90");
    registry.add("intent.audit.retention.governance-days", () -> "365");
    registry.add("intent.audit.retention.batch-size", () -> "3");
    registry.add("intent.audit.retention.max-batches", () -> "2");
    registry.add("intent.audit.retention.cron", () -> AuditRetentionTestSupport.NEVER_FIRES);
  }

  @AfterEach
  void leaveTheStoreAsItWas() {
    AuditPurgeTrigger.uninstall(jdbc);
  }

  @Test
  @DisplayName(
      "ID-AC-057: a checked request is served and audited while a purge batch holds its transaction")
  void aCheckedRequestIsServedAndAuditedWhileAPurgeBatchHoldsItsTransaction() throws Exception {
    List<String> expired = new ArrayList<>();
    for (int age = 100; age <= 104; age++) {
      expired.add(seed(auditRepository, jdbc, GET, "ALLOW", days(age)));
    }
    AuditPurgeTrigger.install(jdbc);
    AuditPurgeTrigger.pauseOnStatement(1);
    ExecutorService executor = Executors.newFixedThreadPool(3);
    Reply read;
    Reply create;
    Future<?> purge = executor.submit(() -> job.run(Instant.now()));
    try {
      assertThat(AuditPurgeTrigger.awaitPaused(30))
          .as("a purge batch is running and holds its transaction open")
          .isTrue();

      Future<Reply> readRequest =
          executor.submit(() -> list(Request.with(token("busops")).group(GROUP_ONE)));
      read = readRequest.get(REQUEST_LIMIT_SECONDS, TimeUnit.SECONDS);
      Future<Reply> createRequest =
          executor.submit(() -> createDraftAs(token("devops"), GROUP_TWO, SHARED_KEY));
      create = createRequest.get(REQUEST_LIMIT_SECONDS, TimeUnit.SECONDS);
    } finally {
      AuditPurgeTrigger.release();
    }
    purge.get(60, TimeUnit.SECONDS);
    executor.shutdown();

    assertThat(read.status()).as(read.shortBody()).isEqualTo(200);
    check(onlyRowFor(read)).decision("ALLOW").result("SUCCESS").group(GROUP_ONE);
    assertThat(create.status()).as(create.shortBody()).isEqualTo(201);
    check(onlyRowFor(create))
        .operation("CREATE_SPECIFICATION")
        .result("SUCCESS")
        .decision("ALLOW")
        .group(GROUP_TWO);
    assertThat(ids(jdbc))
        .as("the purge then finished: the expired rows are gone and the two new records are kept")
        .doesNotContainAnyElementsOf(expired)
        .contains(onlyRowFor(read).getAuditId(), onlyRowFor(create).getAuditId());
  }

  private static String token(String role) {
    return GroupTestTokens.withRoles(List.of(role), CALLER);
  }
}

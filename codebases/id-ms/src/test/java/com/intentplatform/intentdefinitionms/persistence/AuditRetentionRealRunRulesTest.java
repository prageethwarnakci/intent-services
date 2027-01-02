package com.intentplatform.intentdefinitionms.persistence;

import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ALLOWED_READ;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.FAILURES;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.GOVERNANCE;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.LAST_SUCCESS;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.PURGED;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.counter;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.days;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.gauge;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ids;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.IntentDefinitionApplication;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

/**
 * The classes of an audit row and the lock in a real run (OpenSpec change
 * feat-1775-audit-values-retention-alerts, group 2; ID-AC-047 and ID-AC-051). The purge is enabled
 * with dry run off, the periods are the examples of 90 and 365 days, and the schedule never fires.
 */
@SpringBootTest(
    classes = IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-audit-retention-real-rules;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.audit.retention.enabled=true",
      "intent.audit.retention.dry-run=false",
      "intent.audit.retention.allowed-read-days=90",
      "intent.audit.retention.governance-days=365",
      "intent.audit.retention.cron=0 0 0 31 2 *"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditRetentionRealRunRulesTest {

  private static final String GET = "GET /intentManagement/v5/intentSpecification/ispec-1";

  @Autowired private AuditRetentionJob job;
  @Autowired private AuditRetentionBatch batch;
  @Autowired private AuditMetrics auditMetrics;
  @Autowired private IdMsAuditRepository repository;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private MeterRegistry meters;

  @BeforeEach
  void startFromAnEmptyTable() {
    jdbc.update("delete from id_ms_audit");
  }

  private String seedWithResult(String operation, String decision, String result, Duration age) {
    String id = AuditRetentionTestSupport.seed(repository, jdbc, operation, decision, age);
    jdbc.update("update id_ms_audit set result = ? where audit_id = ?", result, id);
    return id;
  }

  @Test
  @DisplayName(
      "ID-AC-047: a refused read with an allow decision is a governance row: the allowed-read period does not purge it")
  void aRefusedReadWithAnAllowDecisionIsAGovernanceRow() {
    String refused = seedWithResult(GET, "ALLOW", "FAILURE", days(100));
    String refusedObserve = seedWithResult(GET, "OBSERVE_ALLOW", "FAILURE", days(100));
    String succeeded = seedWithResult(GET, "ALLOW", "SUCCESS", days(100));
    double governanceBefore = counter(meters, PURGED, "class", GOVERNANCE);
    double allowedReadBefore = counter(meters, PURGED, "class", ALLOWED_READ);

    job.run(Instant.now());

    assertThat(ids(jdbc))
        .as("the refused reads are kept for the governance period; the successful read is purged")
        .containsExactlyInAnyOrder(refused, refusedObserve);
    assertThat(counter(meters, PURGED, "class", ALLOWED_READ) - allowedReadBefore).isEqualTo(1.0);
    assertThat(counter(meters, PURGED, "class", GOVERNANCE) - governanceBefore).isZero();
    assertThat(succeeded).isNotIn(ids(jdbc));

    seedWithResult(GET, "ALLOW", "FAILURE", days(400));
    job.run(Instant.now());

    assertThat(ids(jdbc))
        .as("past the governance period the refused read at 400 days is purged, as governance")
        .containsExactlyInAnyOrder(refused, refusedObserve);
    assertThat(counter(meters, PURGED, "class", GOVERNANCE) - governanceBefore).isEqualTo(1.0);
  }

  @Test
  @DisplayName(
      "ID-AC-047: the allowed-read predicate of a batch takes a result of SUCCESS only, whatever the decision")
  void theAllowedReadPredicateNeedsResultSuccess() {
    String success = seedWithResult(GET, "ALLOW", "SUCCESS", days(100));
    String failure = seedWithResult(GET, "ALLOW", "FAILURE", days(100));
    String noResult = seedWithResult(GET, "OBSERVE_ALLOW", "OTHER", days(100));

    AuditRetentionBatch.Result result = batch.deleteBatch(Instant.now().minus(days(90)), true, 100);

    assertThat(result.deleted()).isEqualTo(1);
    assertThat(ids(jdbc)).containsExactlyInAnyOrder(failure, noResult).doesNotContain(success);
  }

  @Test
  @DisplayName(
      "ID-AC-051: a run that finds the lock held leaves the last-success gauge; a run with the lock free sets it")
  void aRunThatFindsTheLockHeldLeavesTheLastSuccessGauge() throws Exception {
    seedWithResult(GET, "ALLOW", "SUCCESS", days(100));
    auditMetrics.setLastSuccess(12345L);
    double failuresBefore = counter(meters, FAILURES);

    try (AuditRetentionLockHolder holder = AuditRetentionLockHolder.holdOnAnotherThread()) {
      job.run(Instant.now());

      assertThat(gauge(meters, LAST_SUCCESS))
          .as("a run that did not complete does not set the gauge")
          .isEqualTo(12345.0);
      assertThat(ids(jdbc)).as("nothing was deleted").hasSize(1);
      assertThat(counter(meters, FAILURES) - failuresBefore).isZero();
    }

    job.run(Instant.now());

    assertThat(gauge(meters, LAST_SUCCESS))
        .as("control: with the lock free the run completes and sets the gauge")
        .isGreaterThan(12345.0);
    assertThat(ids(jdbc)).isEmpty();
  }
}

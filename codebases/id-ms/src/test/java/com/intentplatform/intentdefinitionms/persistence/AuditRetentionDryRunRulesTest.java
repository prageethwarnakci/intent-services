package com.intentplatform.intentdefinitionms.persistence;

import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ALLOWED_READ;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ELIGIBLE;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.FAILURES;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.GOVERNANCE;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.LAST_SUCCESS;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.counter;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.days;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.gauge;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.purgeLines;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.seed;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.IntentDefinitionApplication;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

/**
 * The dry run and the lock, the caps and a failed count (OpenSpec change
 * feat-1775-audit-values-retention-alerts, group 2; ID-AC-051, ID-AC-052, ID-AC-056). The purge is
 * enabled with dry run at its default, and the batch settings are the smallest that cap a run: a
 * batch of 2 rows and one batch per step, so a count that the settings capped would show.
 */
@SpringBootTest(
    classes = IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-audit-retention-dry-run-rules;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.audit.retention.enabled=true",
      "intent.audit.retention.allowed-read-days=90",
      "intent.audit.retention.governance-days=365",
      "intent.audit.retention.batch-size=2",
      "intent.audit.retention.max-batches=1",
      "intent.audit.retention.cron=0 0 0 31 2 *"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditRetentionDryRunRulesTest {

  private static final String GET = "GET /intentManagement/v5/intentSpecification/ispec-1";
  private static final String POST = "POST /intentManagement/v5/intentSpecification/unmatched";

  @Autowired private AuditRetentionJob job;
  @Autowired private AuditMetrics auditMetrics;
  @Autowired private IdMsAuditRepository repository;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private MeterRegistry meters;

  @BeforeEach
  void startFromAnEmptyTable() {
    jdbc.update("delete from id_ms_audit");
  }

  @Test
  @DisplayName(
      "ID-AC-051: a dry run that finds the lock held counts nothing, leaves both gauges and is not a completed run")
  void aDryRunThatFindsTheLockHeldCountsNothingAndLeavesTheGauge() throws Exception {
    seed(repository, jdbc, GET, "ALLOW", days(100));
    seed(repository, jdbc, POST, "ALLOW", days(400));
    auditMetrics.setEligible(ALLOWED_READ, 99);
    auditMetrics.setEligible(GOVERNANCE, 98);
    auditMetrics.setLastSuccess(12345L);
    double failuresBefore = counter(meters, FAILURES);

    try (GroupLogCapture logs = new GroupLogCapture();
        AuditRetentionLockHolder holder = AuditRetentionLockHolder.holdOnAnotherThread()) {
      job.run(Instant.now());

      assertThat(gauge(meters, ELIGIBLE, "class", ALLOWED_READ)).isEqualTo(99.0);
      assertThat(gauge(meters, ELIGIBLE, "class", GOVERNANCE)).isEqualTo(98.0);
      assertThat(gauge(meters, LAST_SUCCESS)).isEqualTo(12345.0);
      assertThat(counter(meters, FAILURES) - failuresBefore)
          .as("a held lock is not a failure")
          .isZero();
      assertThat(purgeLines(logs)).as("no count was logged").isEmpty();
    }

    job.run(Instant.now());

    assertThat(gauge(meters, ELIGIBLE, "class", ALLOWED_READ))
        .as("control: with the lock free the dry run counts")
        .isEqualTo(1.0);
    assertThat(gauge(meters, ELIGIBLE, "class", GOVERNANCE)).isEqualTo(1.0);
    assertThat(gauge(meters, LAST_SUCCESS)).isGreaterThan(12345.0);
    assertThat(AuditRetentionBatch.PROCESS_LOCK.isLocked()).as("the dry run released it").isFalse();
  }

  @Test
  @DisplayName("ID-AC-052: the dry-run counts are not capped by batch-size or max-batches")
  void theDryRunCountsAreNotCappedByBatchSizeOrMaxBatches() {
    for (int age = 100; age < 105; age++) {
      seed(repository, jdbc, GET, "ALLOW", days(age));
    }
    for (int age = 400; age < 405; age++) {
      seed(repository, jdbc, POST, "ALLOW", days(age));
    }

    job.run(Instant.now());

    assertThat(gauge(meters, ELIGIBLE, "class", ALLOWED_READ))
        .as("five rows, though a run would take 2 at most")
        .isEqualTo(5.0);
    assertThat(gauge(meters, ELIGIBLE, "class", GOVERNANCE)).isEqualTo(5.0);
  }

  @Test
  @DisplayName(
      "ID-AC-056: a failed dry-run count ends the run, raises the failure counter and is not a completed run")
  void aFailedDryRunCountRaisesTheFailureCounter() {
    seed(repository, jdbc, GET, "ALLOW", days(100));
    auditMetrics.setLastSuccess(12345L);
    double failuresBefore = counter(meters, FAILURES);

    jdbc.execute("alter table id_ms_audit rename to id_ms_audit_away");
    try {
      job.run(Instant.now());
    } finally {
      jdbc.execute("alter table id_ms_audit_away rename to id_ms_audit");
    }

    assertThat(counter(meters, FAILURES) - failuresBefore).isEqualTo(1.0);
    assertThat(gauge(meters, LAST_SUCCESS)).isEqualTo(12345.0);
    assertThat(AuditRetentionBatch.PROCESS_LOCK.isLocked()).isFalse();

    job.run(Instant.now());

    assertThat(counter(meters, FAILURES) - failuresBefore)
        .as("control: the next run counts and adds no failure")
        .isEqualTo(1.0);
    assertThat(gauge(meters, ELIGIBLE, "class", ALLOWED_READ)).isEqualTo(1.0);
  }
}

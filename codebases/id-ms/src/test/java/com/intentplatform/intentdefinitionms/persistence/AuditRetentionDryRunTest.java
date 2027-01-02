package com.intentplatform.intentdefinitionms.persistence;

import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ALLOWED_READ;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ELIGIBLE;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.FAILURES;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.GOVERNANCE;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.LAST_SUCCESS;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.PURGED;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.TABLE_BYTES;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.counter;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.days;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.gauge;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.lineOf;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.purgeLines;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.rawPurgeLines;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.seed;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.snapshot;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.IntentDefinitionApplication;
import com.intentplatform.intentdefinitionms.functional.support.AuditPurgeTrigger;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;
import com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.PurgeLine;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

/**
 * The dry run of the audit retention purge (OpenSpec change {@code id-ms-audit-retention}, task
 * 3.4; capability {@code id-ms-audit-retention}, requirement "The dry run counts and deletes
 * nothing"; ID-AC-052 and ID-AC-056).
 *
 * <p>The application runs with the purge enabled and with {@code dry-run} left at its default,
 * which is {@code true}, so these tests also show the default. The periods are the examples of 90
 * and 365 days, the batch settings are the defaults (so no count here is capped by a batch budget),
 * the schedule never fires, and the database is the class's own. The positive control of a dry run,
 * the same data deleted by a real run, is {@code AuditRetentionRunTest}.
 */
@SpringBootTest(
    classes = IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-audit-retention-dry-run;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.audit.retention.enabled=true",
      "intent.audit.retention.allowed-read-days=90",
      "intent.audit.retention.governance-days=365",
      "intent.audit.retention.cron=0 0 0 31 2 *"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditRetentionDryRunTest {

  private static final String GET = "GET /intentManagement/v5/intentSpecification/ispec-1";
  private static final String HEAD = "HEAD /intentManagement/v5/intentSpecification";
  private static final String POST = "POST /intentManagement/v5/intentSpecification/unmatched";

  @Autowired private AuditRetentionJob job;
  @Autowired private IdMsAuditRepository repository;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private MeterRegistry meters;

  private GroupLogCapture logs;

  @BeforeEach
  void startFromAnEmptyTable() {
    AuditPurgeTrigger.uninstall(jdbc);
    jdbc.update("delete from id_ms_audit");
    logs = new GroupLogCapture();
  }

  @AfterEach
  void leaveNothingBehind() {
    logs.close();
    AuditPurgeTrigger.uninstall(jdbc);
  }

  private void seedRow(String operation, String decision, long ageDays) {
    seed(repository, jdbc, operation, decision, days(ageDays));
  }

  /** Three allowed-read rows and four governance rows past their periods, and four that are not. */
  private void seedExpiredRowsOfBothClasses() {
    seedRow(GET, "ALLOW", 100);
    seedRow(HEAD, "OBSERVE_ALLOW", 100);
    seedRow(GET, "ALLOW", 400); // past both cutoffs: an allowed read, so counted once, as one
    seedRow(GET, "DENY", 400);
    seedRow(POST, "ALLOW", 400);
    seedRow(GET, null, 400); // no decision: a governance row, even though it is a GET
    seedRow("CREATE_SPECIFICATION", null, 366);
    seedRow(GET, "ALLOW", 80);
    seedRow(GET, "DENY", 100);
    seedRow(POST, "ALLOW", 364);
    seedRow(HEAD, "ALLOW", 10);
  }

  @Test
  @DisplayName(
      "ID-AC-052, ID-AC-056: a dry run deletes nothing and sets the eligible count of each class, disjoint")
  void aDryRunDeletesNothingAndCountsEachClassDisjoint() {
    seedExpiredRowsOfBothClasses();
    List<Map<String, Object>> before = snapshot(jdbc);
    double purgedBefore =
        counter(meters, PURGED, "class", ALLOWED_READ)
            + counter(meters, PURGED, "class", GOVERNANCE);
    double failuresBefore = counter(meters, FAILURES);

    job.run(Instant.now());

    assertThat(snapshot(jdbc)).as("every row is still there, unchanged").isEqualTo(before);
    assertThat(gauge(meters, ELIGIBLE, "class", ALLOWED_READ))
        .as("allowed-read rows past 90 days: two at 100 days and the allowed read at 400 days")
        .isEqualTo(3.0);
    assertThat(gauge(meters, ELIGIBLE, "class", GOVERNANCE))
        .as(
            "rows past 365 days that are not allowed reads: DENY, the state change, the GET with no"
                + " decision and CREATE_SPECIFICATION; the allowed read at 400 days is not counted again")
        .isEqualTo(4.0);
    assertThat(
            counter(meters, PURGED, "class", ALLOWED_READ)
                + counter(meters, PURGED, "class", GOVERNANCE)
                - purgedBefore)
        .as("a dry run deletes nothing, so it counts nothing as purged")
        .isZero();
    assertThat(counter(meters, FAILURES) - failuresBefore).isZero();
    assertThat(meters.find(TABLE_BYTES).gauge()).as("PostgreSQL only").isNull();
  }

  @Test
  @DisplayName(
      "ID-AC-052: an allowed read older than the governance period counts once, under allowed_read, and not under governance")
  void anOldAllowedReadCountsOnceUnderAllowedRead() {
    seedRow(GET, "ALLOW", 400);

    job.run(Instant.now());

    assertThat(gauge(meters, ELIGIBLE, "class", ALLOWED_READ)).isEqualTo(1.0);
    assertThat(gauge(meters, ELIGIBLE, "class", GOVERNANCE))
        .as("the gauge of the class is set, to zero")
        .isEqualTo(0.0);
  }

  @Test
  @DisplayName(
      "ID-AC-052: a GET with no decision past the governance period counts under governance, not under allowed_read")
  void aRowWithNoDecisionCountsUnderGovernance() {
    seedRow(GET, null, 400);
    seedRow(HEAD, null, 400);

    job.run(Instant.now());

    assertThat(gauge(meters, ELIGIBLE, "class", GOVERNANCE))
        .as(
            "the governance count is the rows past 365 days less the allowed reads, so a null decision stays in it")
        .isEqualTo(2.0);
    assertThat(gauge(meters, ELIGIBLE, "class", ALLOWED_READ)).isEqualTo(0.0);
  }

  @Test
  @DisplayName("ID-AC-052: a dry run logs both counts in the run line, with dryRun=true")
  void aDryRunLogsBothCountsWithDryRunTrue() {
    seedExpiredRowsOfBothClasses();

    job.run(Instant.now());

    assertThat(rawPurgeLines(logs)).as("one line per class, in the documented form").hasSize(2);
    List<PurgeLine> lines = purgeLines(logs);
    assertThat(lineOf(lines, ALLOWED_READ).dryRun()).isTrue();
    assertThat(lineOf(lines, GOVERNANCE).dryRun()).isTrue();
    // The documented line has one count, deleted=<n>, so a dry run reports the count it would
    // delete there. The documents do not say this in words: see the tester's report.
    assertThat(lineOf(lines, ALLOWED_READ).deleted()).isEqualTo(3);
    assertThat(lineOf(lines, GOVERNANCE).deleted()).isEqualTo(4);
  }

  @Test
  @DisplayName("ID-AC-052: a dry run issues no delete statement and releases the lock it took")
  void aDryRunIssuesNoDeleteStatementAndReleasesItsLock() {
    seedExpiredRowsOfBothClasses();
    AuditPurgeTrigger.install(jdbc);

    job.run(Instant.now());

    assertThat(AuditPurgeTrigger.statements()).as("delete statements on id_ms_audit").isZero();
    assertThat(AuditRetentionBatch.PROCESS_LOCK.isLocked()).isFalse();
  }

  @Test
  @DisplayName("ID-AC-056: a dry run is a run that completed, so it sets the last-success gauge")
  void aDryRunSetsTheLastSuccessGauge() {
    seedExpiredRowsOfBothClasses();
    long startedAt = Instant.now().getEpochSecond();

    job.run(Instant.now());

    assertThat(gauge(meters, LAST_SUCCESS))
        .as("epoch seconds at which the dry run completed")
        .isNotNull()
        .isBetween((double) startedAt, (double) Instant.now().getEpochSecond() + 1);
  }

  @Test
  @DisplayName("ID-AC-056: the eligible gauge holds the counts of the last dry run")
  void theGaugeHoldsTheCountsOfTheLastDryRun() {
    String readToRemove = seed(repository, jdbc, GET, "ALLOW", days(100));
    seed(repository, jdbc, HEAD, "OBSERVE_ALLOW", days(100));
    String stateToRemove = seed(repository, jdbc, POST, "ALLOW", days(401));
    seed(repository, jdbc, POST, "ALLOW", days(400));
    job.run(Instant.now());
    assertThat(gauge(meters, ELIGIBLE, "class", ALLOWED_READ)).isEqualTo(2.0);
    assertThat(gauge(meters, ELIGIBLE, "class", GOVERNANCE)).isEqualTo(2.0);

    jdbc.update("delete from id_ms_audit where audit_id = ?", readToRemove);
    jdbc.update("delete from id_ms_audit where audit_id = ?", stateToRemove);
    job.run(Instant.now());

    assertThat(gauge(meters, ELIGIBLE, "class", ALLOWED_READ))
        .as("the second dry run replaces the first count")
        .isEqualTo(1.0);
    assertThat(gauge(meters, ELIGIBLE, "class", GOVERNANCE)).isEqualTo(1.0);
  }
}

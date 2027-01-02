package com.intentplatform.intentdefinitionms.persistence;

import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ALLOWED_READ;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.FAILURES;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.GOVERNANCE;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.LAST_SUCCESS;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.PURGED;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.TABLE_BYTES;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.counter;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.days;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.gauge;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ids;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.lineOf;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.purgeLines;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.rawPurgeLines;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.runAcceptingAFailure;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.seed;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.snapshot;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.intentplatform.intentdefinitionms.IntentDefinitionApplication;
import com.intentplatform.intentdefinitionms.functional.support.AuditPurgeTrigger;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;
import com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.PurgeLine;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

/**
 * A real run of the audit retention purge (OpenSpec change {@code id-ms-audit-retention}, tasks
 * 3.2, 3.3, 3.5 and the counters of 3.7; capability {@code id-ms-audit-retention}, requirements
 * "Audit rows are classed by decision and request method", "A run deletes expired rows by class in
 * batches", "At most one purge batch runs at a time across replicas" and "The purge and the audit
 * writes are observable"; ID-AC-047 to ID-AC-051 and ID-AC-056).
 *
 * <p>The application runs with the purge enabled and dry run off, the example periods of 90 and 365
 * days, {@code batch-size} 4 and {@code max-batches} 2, a schedule that never fires, and a database
 * of its own, so that a purge deletes no row of another test class. A test drives the run itself
 * with {@code AuditRetentionJob.run(Instant)}; the cutoffs come from that instant and nothing else.
 * Rows are seeded through Hibernate and moved back in time with a SQL shift (see {@link
 * AuditRetentionTestSupport#seed}), so they hold what production writes.
 *
 * <p>Each negative case has a positive control in the same test: a run that must delete nothing is
 * followed by a run of the same data that deletes it, so a purge that never deletes cannot pass. H2
 * in PostgreSQL mode, with the in-process lock that stands in for the advisory lock.
 */
@SpringBootTest(
    classes = IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-audit-retention-run;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.audit.retention.enabled=true",
      "intent.audit.retention.dry-run=false",
      "intent.audit.retention.allowed-read-days=90",
      "intent.audit.retention.governance-days=365",
      "intent.audit.retention.batch-size=4",
      "intent.audit.retention.max-batches=2",
      "intent.audit.retention.cron=0 0 0 31 2 *"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditRetentionRunTest {

  private static final String GET = "GET /intentManagement/v5/intentSpecification/ispec-1";
  private static final String HEAD = "HEAD /intentManagement/v5/intentSpecification";
  private static final String POST = "POST /intentManagement/v5/intentSpecification/unmatched";
  private static final String PUT = "PUT /intentManagement/v5/intentSpecification/draft/d-1";
  private static final String PATCH = "PATCH /intentManagement/v5/intentSpecification/draft/d-1";
  private static final String DELETE = "DELETE /intentManagement/v5/intentSpecification/ispec-1";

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

  private String seedRow(String operation, String decision, long ageDays) {
    return seed(repository, jdbc, operation, decision, days(ageDays));
  }

  // ---- ID-AC-047, ID-AC-048: the classes and the cutoffs ---------------------------------------

  /** One seeded row and whether the run must delete it. */
  private record Seeded(String label, String id, boolean deleted) {}

  private List<Seeded> seedTheClassMatrix() {
    List<Seeded> rows = new ArrayList<>();
    // Allowed-read rows: a GET or HEAD whose decision is ALLOW or OBSERVE_ALLOW, 90 days.
    rows.add(row("GET ALLOW 89 days", GET, "ALLOW", 89, false));
    rows.add(row("GET ALLOW 91 days", GET, "ALLOW", 91, true));
    rows.add(row("GET OBSERVE_ALLOW 89 days", GET, "OBSERVE_ALLOW", 89, false));
    rows.add(row("GET OBSERVE_ALLOW 91 days", GET, "OBSERVE_ALLOW", 91, true));
    rows.add(row("HEAD ALLOW 89 days", HEAD, "ALLOW", 89, false));
    rows.add(row("HEAD ALLOW 91 days", HEAD, "ALLOW", 91, true));
    rows.add(row("HEAD OBSERVE_ALLOW 89 days", HEAD, "OBSERVE_ALLOW", 89, false));
    rows.add(row("HEAD OBSERVE_ALLOW 91 days", HEAD, "OBSERVE_ALLOW", 91, true));
    rows.add(row("GET ALLOW 366 days, past both cutoffs", GET, "ALLOW", 366, true));
    // Governance rows kept at 100 days: every other decision, no decision, every state change.
    rows.add(row("GET DENY 100 days", GET, "DENY", 100, false));
    rows.add(row("GET HIDE 100 days", GET, "HIDE", 100, false));
    rows.add(row("GET OBSERVE_DENY 100 days", GET, "OBSERVE_DENY", 100, false));
    rows.add(row("GET OBSERVE_HIDE 100 days", GET, "OBSERVE_HIDE", 100, false));
    rows.add(row("GET with no decision 100 days", GET, null, 100, false));
    rows.add(row("HEAD DENY 100 days", HEAD, "DENY", 100, false));
    rows.add(row("POST ALLOW 100 days", POST, "ALLOW", 100, false));
    rows.add(row("PUT ALLOW 100 days", PUT, "ALLOW", 100, false));
    rows.add(row("PATCH ALLOW 100 days", PATCH, "ALLOW", 100, false));
    rows.add(row("DELETE ALLOW 100 days", DELETE, "ALLOW", 100, false));
    rows.add(row("PUT OBSERVE_ALLOW 100 days", PUT, "OBSERVE_ALLOW", 100, false));
    rows.add(row("DELETE with no decision 100 days", DELETE, null, 100, false));
    rows.add(
        row("CREATE_SPECIFICATION no decision 100 days", "CREATE_SPECIFICATION", null, 100, false));
    rows.add(
        row(
            "RETIRE_ACTIVE_SPECIFICATION ALLOW 100 days",
            "RETIRE_ACTIVE_SPECIFICATION",
            "ALLOW",
            100,
            false));
    // An operation that is not a method and a space is not an allowed read, whatever its prefix.
    rows.add(row("GET_SPECIFICATION ALLOW 100 days", "GET_SPECIFICATION", "ALLOW", 100, false));
    rows.add(row("GETAWAY ALLOW 100 days", "GETAWAY /x", "ALLOW", 100, false));
    // Governance rows kept just inside the long period.
    rows.add(row("GET DENY 364 days", GET, "DENY", 364, false));
    rows.add(row("GET with no decision 364 days", GET, null, 364, false));
    rows.add(row("POST ALLOW 364 days", POST, "ALLOW", 364, false));
    // Governance rows deleted just outside the long period.
    rows.add(row("GET DENY 366 days", GET, "DENY", 366, true));
    rows.add(row("GET OBSERVE_HIDE 366 days", GET, "OBSERVE_HIDE", 366, true));
    rows.add(row("GET with no decision 366 days", GET, null, 366, true));
    rows.add(row("POST ALLOW 366 days", POST, "ALLOW", 366, true));
    rows.add(row("PUT with no decision 366 days", PUT, null, 366, true));
    rows.add(row("DELETE ALLOW 366 days", DELETE, "ALLOW", 366, true));
    rows.add(
        row("CREATE_SPECIFICATION no decision 366 days", "CREATE_SPECIFICATION", null, 366, true));
    return rows;
  }

  private Seeded row(
      String label, String operation, String decision, long ageDays, boolean deleted) {
    return new Seeded(label, seedRow(operation, decision, ageDays), deleted);
  }

  @Test
  @DisplayName(
      "ID-AC-047, ID-AC-048: each class goes at its own cutoff, and every other row is left as it was")
  void eachClassIsDeletedAtItsOwnCutoffAndEveryOtherRowIsUnchanged() {
    List<Seeded> seeded = seedTheClassMatrix();
    List<Map<String, Object>> before = snapshot(jdbc);
    double allowedReadBefore = counter(meters, PURGED, "class", ALLOWED_READ);
    double governanceBefore = counter(meters, PURGED, "class", GOVERNANCE);

    job.run(Instant.now());

    List<String> remaining = ids(jdbc);
    List<String> deletedLabels =
        seeded.stream().filter(s -> !remaining.contains(s.id())).map(Seeded::label).toList();
    List<String> expectedDeletedLabels =
        seeded.stream().filter(Seeded::deleted).map(Seeded::label).toList();
    assertThat(deletedLabels)
        .as("the rows the run deleted (expected: allowed-read rows past 90 days, any row past 365)")
        .containsExactlyInAnyOrderElementsOf(expectedDeletedLabels);
    assertThat(remaining).hasSize(seeded.size() - expectedDeletedLabels.size());

    // A run never updates a row it keeps: every kept row is the same in every column.
    List<Map<String, Object>> kept =
        before.stream().filter(r -> remaining.contains((String) r.get("audit_id"))).toList();
    assertThat(snapshot(jdbc)).as("the rows the run kept, column by column").isEqualTo(kept);

    assertThat(counter(meters, PURGED, "class", ALLOWED_READ) - allowedReadBefore)
        .as("allowed-read rows deleted: the four at 91 days and the one at 366")
        .isEqualTo(5.0);
    assertThat(counter(meters, PURGED, "class", GOVERNANCE) - governanceBefore)
        .as("governance rows deleted: seven at 366 days")
        .isEqualTo(7.0);
  }

  @Test
  @DisplayName(
      "ID-AC-048: a run takes its cutoffs from the instant it starts at, not from the clock")
  void theCutoffsComeFromTheInstantOfTheRun() {
    String shortOfBothAtNow = seedRow(GET, "ALLOW", 70);
    String governanceShortOfTheCutoff = seedRow(POST, "ALLOW", 340);
    String youngEvenLater = seedRow(GET, "ALLOW", 40);
    Instant now = Instant.now();

    job.run(now);

    assertThat(ids(jdbc))
        .as("at the real time none of the three is past its period")
        .containsExactlyInAnyOrder(shortOfBothAtNow, governanceShortOfTheCutoff, youngEvenLater);

    job.run(now.plus(Duration.ofDays(30)));

    assertThat(ids(jdbc))
        .as("thirty days later the 70-day read and the 340-day state change are past their periods")
        .containsExactly(youngEvenLater);
  }

  // ---- ID-AC-049: batches, order, limit, continuation ------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-049: a run deletes the oldest expired rows first, batch-size x max-batches per step, and the next run continues")
  void aRunIsBoundedDeletesTheOldestFirstAndTheNextRunContinues() {
    // Eleven expired allowed reads, aged 100 to 110 days, and two that are not expired.
    List<String> expiredReads = new ArrayList<>();
    for (int age = 100; age <= 110; age++) {
      expiredReads.add(seedRow(GET, "ALLOW", age));
    }
    String youngRead = seedRow(GET, "ALLOW", 10);
    String readAt89 = seedRow(GET, "ALLOW", 89);
    // Nine expired governance rows, aged 400 to 408 days, and two that are not expired.
    List<String> expiredState = new ArrayList<>();
    for (int age = 400; age <= 408; age++) {
      expiredState.add(seedRow(POST, "ALLOW", age));
    }
    String stateAt100 = seedRow(POST, "ALLOW", 100);
    String stateAt364 = seedRow(POST, "ALLOW", 364);
    List<String> notExpired = List.of(youngRead, readAt89, stateAt100, stateAt364);
    AuditPurgeTrigger.install(jdbc);

    // Run 1: two full batches of four per step, so eight rows of each class, the oldest eight.
    job.run(Instant.now());

    assertThat(ids(jdbc))
        .as(
            "run 1 leaves the three youngest expired reads, the youngest expired state change, and the rest")
        .containsExactlyInAnyOrderElementsOf(
            union(
                notExpired,
                expiredReads.subList(0, 3), // aged 100, 101, 102
                expiredState.subList(0, 1))); // aged 400
    assertThat(AuditPurgeTrigger.statements())
        .as("two batches in each of the two steps, no third batch")
        .isEqualTo(4);
    List<PurgeLine> run1 = purgeLines(logs);
    assertThat(rawPurgeLines(logs)).as("one line per class, in the documented form").hasSize(2);
    assertThat(lineOf(run1, ALLOWED_READ)).isEqualTo(new PurgeLine(ALLOWED_READ, 8, 2, false));
    assertThat(lineOf(run1, GOVERNANCE)).isEqualTo(new PurgeLine(GOVERNANCE, 8, 2, false));
    assertThat(AuditRetentionBatch.PROCESS_LOCK.isLocked())
        .as("the lock is released after the batches")
        .isFalse();

    // Run 2: three expired reads and one expired state change are left; a batch that deletes
    // fewer rows than batch-size ends its step, so one batch each.
    AuditPurgeTrigger.install(jdbc);
    logs.close();
    logs = new GroupLogCapture();
    job.run(Instant.now());

    assertThat(ids(jdbc))
        .as("run 2 finishes the backlog")
        .containsExactlyInAnyOrderElementsOf(notExpired);
    assertThat(AuditPurgeTrigger.statements())
        .as("a short batch ends its step: one batch in each step")
        .isEqualTo(2);
    List<PurgeLine> run2 = purgeLines(logs);
    assertThat(lineOf(run2, ALLOWED_READ)).isEqualTo(new PurgeLine(ALLOWED_READ, 3, 1, false));
    assertThat(lineOf(run2, GOVERNANCE)).isEqualTo(new PurgeLine(GOVERNANCE, 1, 1, false));

    // Run 3: nothing is left to delete.
    logs.close();
    logs = new GroupLogCapture();
    job.run(Instant.now());

    assertThat(ids(jdbc))
        .as("run 3 deletes nothing")
        .containsExactlyInAnyOrderElementsOf(notExpired);
    List<PurgeLine> run3 = purgeLines(logs);
    assertThat(lineOf(run3, ALLOWED_READ).deleted()).isZero();
    assertThat(lineOf(run3, GOVERNANCE).deleted()).isZero();
    assertThat(lineOf(run3, ALLOWED_READ).dryRun()).isFalse();
  }

  @Test
  @DisplayName(
      "ID-AC-049: rows aged exactly as the batch order says go oldest first, whatever the order they were written in")
  void theOldestRowsGoFirstWhateverTheWriteOrder() {
    // Written youngest first, so a delete in table order would remove the wrong rows.
    List<String> byAgeYoungestFirst = new ArrayList<>();
    for (int age = 101; age <= 109; age++) {
      byAgeYoungestFirst.add(seedRow(HEAD, "OBSERVE_ALLOW", age));
    }

    job.run(Instant.now());

    assertThat(ids(jdbc))
        .as("nine expired reads, a cap of eight: only the youngest, aged 101 days, is left")
        .containsExactly(byAgeYoungestFirst.get(0));
  }

  // ---- ID-AC-056: the counters and the gauge ---------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-056: the purged counter rises by the rows deleted in each class and the last-success gauge moves forward")
  void theCounterRisesByClassAndTheLastSuccessGaugeMovesForward() throws InterruptedException {
    for (int i = 0; i < 3; i++) {
      seedRow(GET, "ALLOW", 100 + i);
    }
    for (int i = 0; i < 2; i++) {
      seedRow(POST, "ALLOW", 400 + i);
    }
    String stays = seedRow(GET, "ALLOW", 5);
    double allowedReadBefore = counter(meters, PURGED, "class", ALLOWED_READ);
    double governanceBefore = counter(meters, PURGED, "class", GOVERNANCE);
    double failuresBefore = counter(meters, FAILURES);
    long startedAt = Instant.now().getEpochSecond();

    job.run(Instant.now());

    long finishedAt = Instant.now().getEpochSecond();
    assertThat(ids(jdbc)).containsExactly(stays);
    assertThat(counter(meters, PURGED, "class", ALLOWED_READ) - allowedReadBefore).isEqualTo(3.0);
    assertThat(counter(meters, PURGED, "class", GOVERNANCE) - governanceBefore).isEqualTo(2.0);
    assertThat(counter(meters, FAILURES) - failuresBefore)
        .as("a run that completes counts no failure")
        .isZero();
    Double firstRun = gauge(meters, LAST_SUCCESS);
    assertThat(firstRun)
        .as("the epoch second at which the run completed")
        .isNotNull()
        .isBetween((double) startedAt, (double) finishedAt + 1);

    // A later run that finds nothing still completes, so the gauge moves forward.
    Thread.sleep(1_100);
    job.run(Instant.now());

    assertThat(gauge(meters, LAST_SUCCESS))
        .as("a run that deletes nothing is still a run that completed")
        .isGreaterThanOrEqualTo(firstRun + 1);
    assertThat(counter(meters, PURGED, "class", ALLOWED_READ) - allowedReadBefore)
        .as("the empty run adds nothing to the counter")
        .isEqualTo(3.0);
  }

  @Test
  @DisplayName(
      "ID-AC-056: the table-size gauge is exposed on PostgreSQL only, so it is absent on H2")
  void theTableSizeGaugeIsAbsentOnH2() {
    seedRow(GET, "ALLOW", 100);

    job.run(Instant.now());

    assertThat(ids(jdbc))
        .as("the run did its work, so the absence below is not a skipped run")
        .isEmpty();
    assertThat(meters.find(TABLE_BYTES).gauge())
        .as("id_ms_audit_table_bytes reads pg_total_relation_size, which H2 has not")
        .isNull();
  }

  // ---- ID-AC-050: a failing batch ---------------------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-050: a failing second batch rolls back alone, ends the run, counts one failure, and the next run deletes as usual")
  void aFailingSecondBatchRollsBackAloneAndTheNextRunRecovers() throws InterruptedException {
    // A run that completes first, so the last-success gauge has a value to keep.
    job.run(Instant.now());
    Double lastSuccess = gauge(meters, LAST_SUCCESS);
    assertThat(lastSuccess).as("a completed run sets the gauge").isNotNull();
    Thread.sleep(1_100);

    // Ten expired reads (aged 100 to 109 days) and two expired state changes, and two that stay.
    List<String> expiredReads = new ArrayList<>();
    for (int age = 100; age <= 109; age++) {
      expiredReads.add(seedRow(GET, "ALLOW", age));
    }
    String expiredStateA = seedRow(POST, "ALLOW", 400);
    String expiredStateB = seedRow(POST, "ALLOW", 401);
    String youngRead = seedRow(GET, "ALLOW", 50);
    String stateAt100 = seedRow(POST, "ALLOW", 100);
    AuditPurgeTrigger.install(jdbc);
    AuditPurgeTrigger.failOnStatement(2);
    double failuresBefore = counter(meters, FAILURES);
    double allowedReadBefore = counter(meters, PURGED, "class", ALLOWED_READ);
    double governanceBefore = counter(meters, PURGED, "class", GOVERNANCE);

    runAcceptingAFailure(() -> job.run(Instant.now()));

    assertThat(ids(jdbc))
        .as(
            "the first batch (the four oldest reads) was committed on its own; the second was rolled back"
                + " with nothing of it kept; the run ended, so the governance step never ran")
        .containsExactlyInAnyOrderElementsOf(
            union(
                expiredReads.subList(0, 6), // aged 100 to 105
                List.of(expiredStateA, expiredStateB, youngRead, stateAt100)));
    assertThat(AuditPurgeTrigger.statements())
        .as("the failed batch is not retried and no later batch is tried")
        .isEqualTo(2);
    assertThat(counter(meters, FAILURES) - failuresBefore)
        .as("one failed run, one failure")
        .isEqualTo(1.0);
    assertThat(counter(meters, PURGED, "class", ALLOWED_READ) - allowedReadBefore)
        .as("only the committed batch is counted as deleted")
        .isEqualTo(4.0);
    assertThat(counter(meters, PURGED, "class", GOVERNANCE) - governanceBefore).isZero();
    assertThat(gauge(meters, LAST_SUCCESS))
        .as("a run that fails has not completed, so the last success stays where it was")
        .isEqualTo(lastSuccess);
    assertThat(AuditRetentionBatch.PROCESS_LOCK.isLocked())
        .as("a failed batch releases the lock")
        .isFalse();

    // The next run finds the table as the failed run left it and deletes as usual.
    AuditPurgeTrigger.uninstall(jdbc);
    logs.close();
    logs = new GroupLogCapture();
    job.run(Instant.now());

    assertThat(ids(jdbc)).containsExactlyInAnyOrder(youngRead, stateAt100);
    List<PurgeLine> next = purgeLines(logs);
    assertThat(lineOf(next, ALLOWED_READ)).isEqualTo(new PurgeLine(ALLOWED_READ, 6, 2, false));
    assertThat(lineOf(next, GOVERNANCE)).isEqualTo(new PurgeLine(GOVERNANCE, 2, 1, false));
    assertThat(counter(meters, FAILURES) - failuresBefore)
        .as("a run that succeeds adds no failure")
        .isEqualTo(1.0);
    assertThat(gauge(meters, LAST_SUCCESS)).isGreaterThanOrEqualTo(lastSuccess + 1);
  }

  @Test
  @DisplayName("ID-AC-050: a failing first batch deletes nothing and a later run deletes the rows")
  void aFailingFirstBatchDeletesNothing() {
    List<String> expired = new ArrayList<>();
    for (int age = 100; age <= 104; age++) {
      expired.add(seedRow(GET, "ALLOW", age));
    }
    AuditPurgeTrigger.install(jdbc);
    AuditPurgeTrigger.failOnStatement(1);
    double failuresBefore = counter(meters, FAILURES);

    runAcceptingAFailure(() -> job.run(Instant.now()));

    assertThat(ids(jdbc))
        .as("the only batch of the run was rolled back")
        .containsExactlyInAnyOrderElementsOf(expired);
    assertThat(counter(meters, FAILURES) - failuresBefore).isEqualTo(1.0);
    assertThat(AuditPurgeTrigger.statements()).isEqualTo(1);

    AuditPurgeTrigger.uninstall(jdbc);
    job.run(Instant.now());

    assertThat(ids(jdbc)).as("the next run deletes them").isEmpty();
  }

  // ---- ID-AC-051: the lock ---------------------------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-051: a run that finds the lock held ends without deleting or counting a failure")
  void aRunThatFindsTheLockHeldDeletesNothingAndCountsNoFailure() throws Exception {
    List<String> expired = new ArrayList<>();
    for (int age = 100; age <= 104; age++) {
      expired.add(seedRow(GET, "ALLOW", age));
    }
    expired.add(seedRow(POST, "ALLOW", 400));
    expired.add(seedRow(POST, "ALLOW", 401));
    AuditPurgeTrigger.install(jdbc);
    double failuresBefore = counter(meters, FAILURES);
    double allowedReadBefore = counter(meters, PURGED, "class", ALLOWED_READ);
    double governanceBefore = counter(meters, PURGED, "class", GOVERNANCE);

    try (LockHolder holder = LockHolder.holdOnAnotherThread()) {
      assertTimeoutPreemptively(
          Duration.ofSeconds(20),
          () -> job.run(Instant.now()),
          "the run tries the lock without waiting, so it ends at once");

      assertThat(ids(jdbc)).as("nothing was deleted").containsExactlyInAnyOrderElementsOf(expired);
      assertThat(AuditPurgeTrigger.statements()).as("no delete was even attempted").isZero();
      assertThat(counter(meters, FAILURES) - failuresBefore)
          .as("a held lock is not a failure")
          .isZero();
      assertThat(counter(meters, PURGED, "class", ALLOWED_READ) - allowedReadBefore).isZero();
      assertThat(counter(meters, PURGED, "class", GOVERNANCE) - governanceBefore).isZero();
      assertThat(AuditRetentionBatch.PROCESS_LOCK.isHeldByCurrentThread())
          .as("the run did not take over the lock the other thread holds")
          .isFalse();
    }

    // Positive control: with the lock free the same run deletes every row.
    job.run(Instant.now());

    assertThat(ids(jdbc)).as("the lock is free, so the run deletes").isEmpty();
    assertThat(counter(meters, PURGED, "class", ALLOWED_READ) - allowedReadBefore).isEqualTo(5.0);
    assertThat(counter(meters, PURGED, "class", GOVERNANCE) - governanceBefore).isEqualTo(2.0);
    assertThat(counter(meters, FAILURES) - failuresBefore).isZero();
    assertThat(AuditRetentionBatch.PROCESS_LOCK.isLocked())
        .as("a batch releases the lock when its transaction completes")
        .isFalse();
  }

  // ---- helpers ---------------------------------------------------------------------------------

  @SafeVarargs
  private static List<String> union(List<String>... parts) {
    return java.util.Arrays.stream(parts).flatMap(List::stream).collect(Collectors.toList());
  }

  /** Holds the in-process stand-in lock from a thread of its own, until closed. */
  private static final class LockHolder implements AutoCloseable {

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final CountDownLatch release = new CountDownLatch(1);

    static LockHolder holdOnAnotherThread() throws InterruptedException {
      LockHolder holder = new LockHolder();
      CountDownLatch held = new CountDownLatch(1);
      holder.executor.submit(
          () -> {
            AuditRetentionBatch.PROCESS_LOCK.lock();
            try {
              held.countDown();
              holder.release.await();
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            } finally {
              AuditRetentionBatch.PROCESS_LOCK.unlock();
            }
          });
      if (!held.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("the lock holder did not take the lock");
      }
      return holder;
    }

    @Override
    public void close() throws InterruptedException {
      release.countDown();
      executor.shutdown();
      executor.awaitTermination(10, TimeUnit.SECONDS);
    }
  }
}

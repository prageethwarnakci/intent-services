package com.intentplatform.intentdefinitionms.persistence;

import com.intentplatform.intentdefinitionms.IntentDefinitionApplication;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * What the audit retention tests share (OpenSpec change {@code id-ms-audit-retention}, task group
 * 3): the setting values, the meter names, a way to seed audit rows through the path production
 * writes them by, a reader for the meters and the purge log line.
 *
 * <p>Nothing here names a class of the purge, so the support compiles before the purge exists.
 */
final class AuditRetentionTestSupport {

  /**
   * A valid cron expression that never matches (31 February), so that the schedule of a context
   * that enables the purge never fires during a test and a run happens only when the test drives
   * it.
   */
  static final String NEVER_FIRES = "0 0 0 31 2 *";

  static final String PREFIX = "intent.audit.retention.";

  static final String PURGED = "id_ms_audit_purged_rows_count";
  static final String ELIGIBLE = "id_ms_audit_purge_eligible_rows";
  static final String FAILURES = "id_ms_audit_purge_failure_count";
  static final String LAST_SUCCESS = "id_ms_audit_purge_last_success_seconds";
  static final String TABLE_BYTES = "id_ms_audit_table_bytes";
  static final String WRITE_FAILURES = "id_ms_audit_write_failure_count";

  static final String ALLOWED_READ = "allowed_read";
  static final String GOVERNANCE = "governance";

  /** The two example periods of the specification, which are placeholders and used in tests. */
  static final String EXAMPLE_ALLOWED_READ_DAYS = PREFIX + "allowed-read-days=90";

  static final String EXAMPLE_GOVERNANCE_DAYS = PREFIX + "governance-days=365";

  private static final Pattern PURGE_LINE =
      Pattern.compile(
          "^audit purge class=(\\S+) deleted=(\\d+) batches=(\\d+) dryRun=(true|false)"
              + " elapsedMs=(\\d+)$");

  private AuditRetentionTestSupport() {}

  /** A private in-memory H2 database in PostgreSQL mode, which no other test class uses. */
  static String h2Url(String name) {
    return "jdbc:h2:mem:" + name + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1";
  }

  /**
   * Writes one audit row the way production does, through Hibernate (so the stored timestamp is
   * what the entity's {@code @PrePersist} and Hibernate's binding of an {@code Instant} give), and
   * then moves its timestamp back by {@code age} inside the database. The move is a SQL shift of
   * the stored value, so the row keeps exactly the representation production writes, whatever the
   * zone of the JVM and of the database session.
   *
   * @param decision {@code null} for a row with no group decision
   * @return the audit id of the row
   */
  static String seed(
      IdMsAuditRepository repository,
      JdbcTemplate jdbc,
      String operation,
      String decision,
      Duration age) {
    IdMsAuditRecord record =
        new IdMsAuditRecord(
            operation,
            "seed-resource",
            null,
            null,
            null,
            null,
            "retention-seed",
            "seed-caller",
            "SUCCESS",
            null);
    if (decision != null) {
      record.recordGroupDecision(
          "g1", List.of("busops"), List.of("busops"), null, decision, "group", "seed-policy");
    }
    repository.saveAndFlush(record);
    jdbc.update(
        "update id_ms_audit set audit_timestamp = dateadd('SECOND', "
            + (-age.toSeconds())
            + ", audit_timestamp) where audit_id = ?",
        record.getAuditId());
    return record.getAuditId();
  }

  static Duration days(long days) {
    return Duration.ofDays(days);
  }

  /** The ids of the rows in the table. */
  static List<String> ids(JdbcTemplate jdbc) {
    return jdbc.queryForList("select audit_id from id_ms_audit order by audit_id", String.class);
  }

  /** Every column of every row, for a check that a run changed no row it kept. */
  static List<Map<String, Object>> snapshot(JdbcTemplate jdbc) {
    return jdbc.queryForList("select * from id_ms_audit order by audit_id");
  }

  /** The value of a counter, or 0 when the service has not registered it. */
  static double counter(MeterRegistry registry, String name, String... tags) {
    Counter counter = registry.find(name).tags(tags).counter();
    return counter == null ? 0.0 : counter.count();
  }

  /** The value of a gauge, or {@code null} when the service has not registered it. */
  static Double gauge(MeterRegistry registry, String name, String... tags) {
    Gauge gauge = registry.find(name).tags(tags).gauge();
    return gauge == null ? null : gauge.value();
  }

  /** One purge log line of a class. */
  record PurgeLine(String purgeClass, int deleted, int batches, boolean dryRun) {}

  /** Every message the service logged that starts with {@code audit purge}, as written. */
  static List<String> rawPurgeLines(GroupLogCapture logs) {
    return logs.lines().stream().filter(line -> line.startsWith("audit purge")).toList();
  }

  /** The purge log lines of the form {@code audit purge class=... deleted=... dryRun=...}. */
  static List<PurgeLine> purgeLines(GroupLogCapture logs) {
    return rawPurgeLines(logs).stream()
        .map(PURGE_LINE::matcher)
        .filter(Matcher::matches)
        .map(
            m ->
                new PurgeLine(
                    m.group(1),
                    Integer.parseInt(m.group(2)),
                    Integer.parseInt(m.group(3)),
                    Boolean.parseBoolean(m.group(4))))
        .toList();
  }

  /** The purge log lines written by the thread with this name, for two runs in one log. */
  static List<PurgeLine> purgeLinesOfThread(GroupLogCapture logs, String threadName) {
    return logs.events().stream()
        .filter(event -> threadName.equals(event.getThreadName()))
        .map(event -> PURGE_LINE.matcher(event.getFormattedMessage()))
        .filter(Matcher::matches)
        .map(
            m ->
                new PurgeLine(
                    m.group(1),
                    Integer.parseInt(m.group(2)),
                    Integer.parseInt(m.group(3)),
                    Boolean.parseBoolean(m.group(4))))
        .toList();
  }

  /**
   * A whole ID MS application started by a test, on a port of its own, with the given {@code
   * key=value} properties. Close it in a {@code finally} or with try-with-resources. It is how a
   * test shows two replicas over one database, or an application started under another JVM zone.
   */
  static ConfigurableApplicationContext start(String... properties) {
    SpringApplication application = new SpringApplication(IntentDefinitionApplication.class);
    application.setBannerMode(Banner.Mode.OFF);
    List<String> arguments = new ArrayList<>();
    arguments.add("--server.port=0");
    for (String property : properties) {
      arguments.add("--" + property);
    }
    return application.run(arguments.toArray(String[]::new));
  }

  /** The line of one class, which must be the only one of that class. */
  static PurgeLine lineOf(List<PurgeLine> lines, String purgeClass) {
    List<PurgeLine> ofClass =
        lines.stream().filter(l -> l.purgeClass().equals(purgeClass)).toList();
    if (ofClass.size() != 1) {
      throw new AssertionError(
          "expected exactly one purge line for class " + purgeClass + " but found " + lines);
    }
    return ofClass.get(0);
  }

  /**
   * Runs a purge call that may end by throwing after a failed batch. The specification says a
   * failed batch ends the run and is counted; it does not say whether the call returns or rethrows,
   * so the tests accept both.
   */
  static void runAcceptingAFailure(Runnable run) {
    try {
      run.run();
    } catch (RuntimeException failedBatch) {
      // Accepted: the run was ended by a failed batch.
    }
  }
}

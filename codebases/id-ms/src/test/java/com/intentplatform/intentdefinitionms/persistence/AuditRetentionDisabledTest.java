package com.intentplatform.intentdefinitionms.persistence;

import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ALLOWED_READ;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.FAILURES;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.GOVERNANCE;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.PURGED;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.counter;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.days;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.seed;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.snapshot;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.IntentDefinitionApplication;
import com.intentplatform.intentdefinitionms.functional.support.AuditPurgeTrigger;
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
 * The purge is off by default (OpenSpec change {@code id-ms-audit-retention}, task 3.4; capability
 * {@code id-ms-audit-retention}, requirement "Retention settings are validated at start-up",
 * scenario "Defaults"; ID-AC-052).
 *
 * <p>The application runs with {@code enabled} left at its default and with everything else that
 * could make a purge delete: both periods set and dry run off. Rows far past both periods are in
 * the table, and a run finds the purge disabled and leaves them. The same data is deleted by a run
 * of {@code AuditRetentionRunTest}, whose only difference is {@code enabled=true}, which is the
 * positive control of this class; a disabled-only test would pass for a purge that never deletes.
 */
@SpringBootTest(
    classes = IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-audit-retention-disabled;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.audit.retention.dry-run=false",
      "intent.audit.retention.allowed-read-days=90",
      "intent.audit.retention.governance-days=365",
      "intent.audit.retention.cron=0 0 0 31 2 *"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditRetentionDisabledTest {

  @Autowired private AuditRetentionJob job;
  @Autowired private IdMsAuditRepository repository;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private MeterRegistry meters;

  @BeforeEach
  void startFromAnEmptyTable() {
    AuditPurgeTrigger.uninstall(jdbc);
    jdbc.update("delete from id_ms_audit");
  }

  @AfterEach
  void leaveNothingBehind() {
    AuditPurgeTrigger.uninstall(jdbc);
  }

  private void seedExpiredRows() {
    seed(repository, jdbc, "GET /intentManagement/v5/intentSpecification", "ALLOW", days(500));
    seed(
        repository,
        jdbc,
        "HEAD /intentManagement/v5/intentSpecification",
        "OBSERVE_ALLOW",
        days(95));
    seed(repository, jdbc, "CREATE_SPECIFICATION", null, days(800));
    seed(repository, jdbc, "GET /intentManagement/v5/intentSpecification", "DENY", days(400));
  }

  @Test
  @DisplayName("ID-AC-052: with no setting the purge is disabled, and a run deletes nothing")
  void aRunDeletesNothingWhileThePurgeIsDisabled() {
    seedExpiredRows();
    List<Map<String, Object>> before = snapshot(jdbc);
    AuditPurgeTrigger.install(jdbc);

    job.run(Instant.now());

    assertThat(snapshot(jdbc)).as("every row is still there, unchanged").isEqualTo(before);
    assertThat(AuditPurgeTrigger.statements()).as("no delete statement was issued").isZero();
    assertThat(counter(meters, PURGED, "class", ALLOWED_READ)).isZero();
    assertThat(counter(meters, PURGED, "class", GOVERNANCE)).isZero();
    assertThat(counter(meters, FAILURES)).isZero();
  }

  @Test
  @DisplayName(
      "ID-AC-052: the scheduled entry point deletes nothing either while the purge is disabled")
  void theScheduledEntryPointDeletesNothingWhileThePurgeIsDisabled() {
    seedExpiredRows();
    List<Map<String, Object>> before = snapshot(jdbc);

    job.run();

    assertThat(snapshot(jdbc)).isEqualTo(before);
  }
}

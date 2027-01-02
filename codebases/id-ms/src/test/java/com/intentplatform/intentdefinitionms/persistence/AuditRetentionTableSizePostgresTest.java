package com.intentplatform.intentdefinitionms.persistence;

import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ALLOWED_READ;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.GOVERNANCE;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.PURGED;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.TABLE_BYTES;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.counter;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.gauge;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ids;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.IntentDefinitionApplication;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The table size is read on the schedule whether or not the purge is enabled (OpenSpec change
 * feat-1775-audit-values-retention-alerts, group 2; ID-AC-056), on the database that has the
 * function for it. The purge is left disabled, with dry run off and both periods set, so a purge
 * that ran would delete the expired rows. The schedule fires every second. The class is skipped,
 * not passed, on a machine without Docker.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
    classes = IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "intent.audit.retention.dry-run=false",
      "intent.audit.retention.allowed-read-days=90",
      "intent.audit.retention.governance-days=365",
      "intent.audit.retention.cron=* * * * * *"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditRetentionTableSizePostgresTest {

  @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.4");

  @Autowired private AuditRetentionJob job;
  @Autowired private IdMsAuditRepository repository;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private MeterRegistry meters;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    registry.add("spring.flyway.locations", () -> "classpath:db/migration,classpath:db/{vendor}");
    registry.add("spring.flyway.postgresql.transactional-lock", () -> "false");
  }

  /** Writes a row through the entity and moves its timestamp back in PostgreSQL. */
  private void seedExpired(String operation, int ageDays) {
    IdMsAuditRecord record =
        new IdMsAuditRecord(
            operation,
            "seed-resource",
            null,
            null,
            null,
            null,
            "seed",
            "seed-caller",
            "SUCCESS",
            null);
    record.recordGroupDecision(
        "g1", List.of("busops"), List.of("busops"), null, "ALLOW", "group", "seed-policy");
    repository.saveAndFlush(record);
    jdbc.update(
        "update id_ms_audit set audit_timestamp = audit_timestamp - make_interval(days => ?)"
            + " where audit_id = ?",
        ageDays,
        record.getAuditId());
  }

  @Test
  @DisplayName(
      "ID-AC-056: the scheduled run reads the table size while the purge is disabled, and deletes nothing")
  void theTableSizeIsReadWhileThePurgeIsDisabled() throws InterruptedException {
    seedExpired("GET /x", 500);
    seedExpired("POST /x", 800);
    int rows = ids(jdbc).size();
    long deadline = System.nanoTime() + 30_000_000_000L;
    while (gauge(meters, TABLE_BYTES) == null && System.nanoTime() < deadline) {
      Thread.sleep(200);
    }

    assertThat(gauge(meters, TABLE_BYTES))
        .as("the schedule fired and read the size")
        .isNotNull()
        .isPositive();
    job.run(Instant.now());
    assertThat(ids(jdbc)).as("a disabled purge still deletes nothing").hasSize(rows);
    assertThat(counter(meters, PURGED, "class", ALLOWED_READ)).isZero();
    assertThat(counter(meters, PURGED, "class", GOVERNANCE)).isZero();
  }
}

package com.intentplatform.intentdefinitionms.persistence;

import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ALLOWED_READ;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.GOVERNANCE;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.days;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ids;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.lineOf;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.purgeLines;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.seed;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.IntentDefinitionApplication;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;
import com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.PurgeLine;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

/**
 * A run at the smallest batch limits (OpenSpec change {@code id-ms-audit-retention}, tasks 3.1 and
 * 3.3; capability {@code id-ms-audit-retention}, requirement "A run deletes expired rows by class
 * in batches", scenario "Smallest batch limits" of the settings; ID-AC-049 and ID-AC-055). With
 * {@code batch-size} 1 and {@code max-batches} 1 a run deletes exactly one row of each class, the
 * oldest, and the next run the next: the limits are neither off by one in the loop nor ignored. The
 * application has a database of its own and a schedule that never fires.
 */
@SpringBootTest(
    classes = IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-audit-retention-smallest;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.audit.retention.enabled=true",
      "intent.audit.retention.dry-run=false",
      "intent.audit.retention.allowed-read-days=30",
      "intent.audit.retention.governance-days=30",
      "intent.audit.retention.batch-size=1",
      "intent.audit.retention.max-batches=1",
      "intent.audit.retention.cron=0 0 0 31 2 *"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditRetentionSmallestLimitsTest {

  private static final String GET = "GET /intentManagement/v5/intentSpecification/ispec-1";
  private static final String POST = "POST /intentManagement/v5/intentSpecification/unmatched";

  @Autowired private AuditRetentionJob job;
  @Autowired private IdMsAuditRepository repository;
  @Autowired private JdbcTemplate jdbc;

  private GroupLogCapture logs;

  @BeforeEach
  void startFromAnEmptyTable() {
    jdbc.update("delete from id_ms_audit");
    logs = new GroupLogCapture();
  }

  @AfterEach
  void releaseTheLog() {
    logs.close();
  }

  @Test
  @DisplayName(
      "ID-AC-049, ID-AC-055: with batch-size 1 and max-batches 1 a run deletes the oldest row of each class, and the next run the next")
  void aRunDeletesOneRowOfEachClassPerRun() {
    // Periods of 30 days both. Three allowed reads and three state changes past them.
    String read31 = seed(repository, jdbc, GET, "ALLOW", days(31));
    String read33 = seed(repository, jdbc, GET, "ALLOW", days(33));
    String read32 = seed(repository, jdbc, GET, "ALLOW", days(32));
    String state31 = seed(repository, jdbc, POST, "ALLOW", days(31));
    String state33 = seed(repository, jdbc, POST, "ALLOW", days(33));
    String state32 = seed(repository, jdbc, POST, "ALLOW", days(32));
    String youngRead = seed(repository, jdbc, GET, "ALLOW", days(29));
    String youngState = seed(repository, jdbc, POST, "ALLOW", days(29));

    job.run(Instant.now());

    assertThat(ids(jdbc))
        .as("run 1 deletes the oldest read and the oldest state change, aged 33 days")
        .containsExactlyInAnyOrder(read31, read32, state31, state32, youngRead, youngState);
    PurgeLine readLine = lineOf(purgeLines(logs), ALLOWED_READ);
    PurgeLine stateLine = lineOf(purgeLines(logs), GOVERNANCE);
    assertThat(readLine).isEqualTo(new PurgeLine(ALLOWED_READ, 1, 1, false));
    assertThat(stateLine).isEqualTo(new PurgeLine(GOVERNANCE, 1, 1, false));

    job.run(Instant.now());

    assertThat(ids(jdbc))
        .as("run 2 deletes the ones aged 32 days")
        .containsExactlyInAnyOrder(read31, state31, youngRead, youngState);

    job.run(Instant.now());

    assertThat(ids(jdbc))
        .as("run 3 deletes the ones aged 31 days, and the two inside the period stay")
        .containsExactlyInAnyOrder(youngRead, youngState);

    job.run(Instant.now());

    assertThat(ids(jdbc))
        .as("run 4 has nothing to delete")
        .containsExactlyInAnyOrder(youngRead, youngState);
  }
}

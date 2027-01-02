package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icinternaloutbox;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class InternalEventOutboxRecordRepositoryTest {

  @Autowired private InternalEventOutboxRecordRepository repository;

  @Autowired private JdbcTemplate jdbcTemplate;

  @Test
  void flywayCreatesTheInternalEventOutboxTable() {
    Integer tableCount =
        jdbcTemplate.queryForObject(
            "select count(*) from INFORMATION_SCHEMA.TABLES where upper(TABLE_NAME) = 'INTERNAL_EVENT_OUTBOX'",
            Integer.class);

    assertThat(tableCount).isEqualTo(1);
  }

  @Test
  void repositoryPersistsPendingEventByDefault() {
    InternalEventOutboxRecord record =
        repository.save(
            new InternalEventOutboxRecord(
                "IntentValidatedEvent",
                "INT-HOSP-2026-001",
                "corr-intent-create-001",
                "{\"intentId\":\"INT-HOSP-2026-001\"}"));

    assertThat(record.getPublishStatus()).isEqualTo(InternalEventOutboxStatus.PENDING);
    assertThat(record.getAttemptCount()).isZero();
    assertThat(record.getPublishedAt()).isNull();
  }

  @Test
  void findByPublishStatusReturnsOnlyMatchingEvents() {
    InternalEventOutboxRecord pending =
        repository.save(
            new InternalEventOutboxRecord("IntentValidatedEvent", "INT-001", "corr-1", "{}"));
    InternalEventOutboxRecord published =
        repository.save(
            new InternalEventOutboxRecord("IntentValidatedEvent", "INT-002", "corr-2", "{}"));
    published.markPublished(Instant.now());
    repository.save(published);

    assertThat(repository.findByPublishStatus(InternalEventOutboxStatus.PENDING))
        .extracting(InternalEventOutboxRecord::getRecordId)
        .containsExactly(pending.getRecordId());
  }

  @Test
  void markFailedIncrementsAttemptCountAndRecordsError() {
    InternalEventOutboxRecord saved =
        repository.save(
            new InternalEventOutboxRecord("IntentValidatedEvent", "INT-003", "corr-3", "{}"));

    saved.markFailed("Kafka broker unavailable");
    repository.save(saved);

    InternalEventOutboxRecord reloaded = repository.findById(saved.getRecordId()).orElseThrow();
    assertThat(reloaded.getPublishStatus()).isEqualTo(InternalEventOutboxStatus.FAILED);
    assertThat(reloaded.getAttemptCount()).isEqualTo(1);
    assertThat(reloaded.getLastError()).isEqualTo("Kafka broker unavailable");
  }
}

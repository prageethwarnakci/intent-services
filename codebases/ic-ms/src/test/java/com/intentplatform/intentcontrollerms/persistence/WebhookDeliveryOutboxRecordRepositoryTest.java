package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icwebhookoutbox;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WebhookDeliveryOutboxRecordRepositoryTest {

  @Autowired private WebhookDeliveryOutboxRecordRepository repository;

  @Test
  void repositoryPersistsPendingDeliveryByDefault() {
    WebhookDeliveryOutboxRecord record =
        new WebhookDeliveryOutboxRecord(
            "sub-intent-001",
            "evt-intent-status-001",
            "IntentStatusChangeEvent",
            "https://consumer.example.com/listener/intent/events",
            "corr-intent-status-001",
            "{\"eventType\":\"IntentStatusChangeEvent\"}");

    WebhookDeliveryOutboxRecord saved = repository.save(record);

    assertThat(saved.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.PENDING);
    assertThat(saved.getAttemptCount()).isZero();

    WebhookDeliveryOutboxRecord loaded =
        repository.findByEventId("evt-intent-status-001").orElseThrow();

    assertThat(loaded.getCorrelationId()).isEqualTo("corr-intent-status-001");
  }

  @Test
  void repositoryRejectsDuplicateEventId() {
    repository.save(
        new WebhookDeliveryOutboxRecord(
            "sub-1",
            "evt-dup-001",
            "IntentCreateEvent",
            "https://consumer.example.com/a",
            "corr-1",
            "{}"));

    assertThatThrownBy(
            () ->
                repository.saveAndFlush(
                    new WebhookDeliveryOutboxRecord(
                        "sub-1",
                        "evt-dup-001",
                        "IntentCreateEvent",
                        "https://consumer.example.com/b",
                        "corr-2",
                        "{}")))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void findByDeliveryStatusAndNextAttemptAtLessThanEqualReturnsDueRetries() {
    WebhookDeliveryOutboxRecord due =
        repository.save(
            new WebhookDeliveryOutboxRecord(
                "sub-1",
                "evt-due-001",
                "IntentCreateEvent",
                "https://consumer.example.com/a",
                "corr-1",
                "{}"));
    due.markAttempt(Instant.now(), "connection refused");
    due.setNextAttemptAt(Instant.now().minus(1, ChronoUnit.MINUTES));
    repository.save(due);

    WebhookDeliveryOutboxRecord notYetDue =
        repository.save(
            new WebhookDeliveryOutboxRecord(
                "sub-1",
                "evt-notdue-001",
                "IntentCreateEvent",
                "https://consumer.example.com/a",
                "corr-2",
                "{}"));
    notYetDue.markAttempt(Instant.now(), "connection refused");
    notYetDue.setNextAttemptAt(Instant.now().plus(1, ChronoUnit.HOURS));
    repository.save(notYetDue);

    assertThat(
            repository.findByDeliveryStatusAndNextAttemptAtLessThanEqual(
                WebhookDeliveryStatus.FAILED, Instant.now()))
        .extracting(WebhookDeliveryOutboxRecord::getEventId)
        .containsExactly("evt-due-001");
  }

  @Test
  void markDeliveredClearsLastErrorAndSetsDeliveredAt() {
    WebhookDeliveryOutboxRecord record =
        repository.save(
            new WebhookDeliveryOutboxRecord(
                "sub-1",
                "evt-delivered-001",
                "IntentCreateEvent",
                "https://consumer.example.com/a",
                "corr-1",
                "{}"));
    record.markAttempt(Instant.now(), "temporary failure");

    record.markDelivered(Instant.now());
    repository.save(record);

    WebhookDeliveryOutboxRecord reloaded =
        repository.findByEventId("evt-delivered-001").orElseThrow();
    assertThat(reloaded.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.DELIVERED);
    assertThat(reloaded.getDeliveredAt()).isNotNull();
    assertThat(reloaded.getLastError()).isNull();
  }
}

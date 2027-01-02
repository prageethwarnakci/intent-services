package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iceventsubscription;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class EventSubscriptionRecordRepositoryTest {

  @Autowired private EventSubscriptionRecordRepository repository;

  @Test
  void repositoryPersistsSubscriptionAndAppliesEtagDefault() {
    EventSubscriptionRecord record =
        new EventSubscriptionRecord(
            "sub-intent-001",
            "https://consumer.example.com/listener/intent/events",
            "eventType=IntentStatusChangeEvent",
            EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB);

    EventSubscriptionRecord saved = repository.save(record);

    assertThat(saved.getEtag()).isEqualTo("subscription-sub-intent-001-v1");
    assertThat(saved.getCreatedAt()).isNotNull();
    assertThat(saved.getDeletedAt()).isNull();

    EventSubscriptionRecord loaded =
        repository.findBySubscriptionId("sub-intent-001").orElseThrow();

    assertThat(loaded.getCallbackUrl())
        .isEqualTo("https://consumer.example.com/listener/intent/events");
    assertThat(loaded.getRouteFamily()).isEqualTo(EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB);
  }

  @Test
  void repositoryRejectsDuplicateSubscriptionId() {
    repository.save(
        new EventSubscriptionRecord(
            "sub-dup-001",
            "https://consumer.example.com/a",
            null,
            EventSubscriptionRouteFamily.STRICT_HUB));

    assertThatThrownBy(
            () ->
                repository.saveAndFlush(
                    new EventSubscriptionRecord(
                        "sub-dup-001",
                        "https://consumer.example.com/b",
                        null,
                        EventSubscriptionRouteFamily.STRICT_HUB)))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void markDeletedSoftDeletesSubscription() {
    EventSubscriptionRecord saved =
        repository.save(
            new EventSubscriptionRecord(
                "sub-delete-001",
                "https://consumer.example.com/c",
                null,
                EventSubscriptionRouteFamily.STRICT_HUB));

    saved.markDeleted(Instant.now());
    repository.save(saved);

    assertThat(repository.findBySubscriptionId("sub-delete-001").orElseThrow().getDeletedAt())
        .isNotNull();
  }
}

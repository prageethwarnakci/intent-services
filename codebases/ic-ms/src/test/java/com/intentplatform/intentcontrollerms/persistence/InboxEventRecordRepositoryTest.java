package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icinboxevent;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class InboxEventRecordRepositoryTest {

  @Autowired private InboxEventRecordRepository repository;

  @Test
  void repositoryRecordsProcessedEventForIdempotencyCheck() {
    assertThat(repository.existsByEventId("evt-assurance-001")).isFalse();

    repository.save(
        new InboxEventRecord(
            "evt-assurance-001", "IntentAssuranceEvent", "{\"lifecycleStatus\":\"Active\"}"));

    assertThat(repository.existsByEventId("evt-assurance-001")).isTrue();
  }

  @Test
  void savingADuplicateEventIdFailsFastInsteadOfSilentlyOverwriting() {
    // Task 2 fix: InboxEventRecord implements Persistable<String> with isNew() always true, so
    // repository.save() routes through persist(), not merge(). A second save with the same
    // eventId now genuinely fails the primary-key constraint instead of silently upserting the
    // payload -- this is what lets IntentProjectionService fail fast on a concurrent redelivery
    // of the same event rather than double-applying its side effects.
    repository.save(
        new InboxEventRecord("evt-dup-001", "IntentRejectedEvent", "{\"reason\":\"invalid\"}"));

    assertThatThrownBy(
            () ->
                repository.saveAndFlush(
                    new InboxEventRecord(
                        "evt-dup-001", "IntentRejectedEvent", "{\"reason\":\"replayed\"}")))
        .isInstanceOf(DataIntegrityViolationException.class);

    assertThat(repository.findById("evt-dup-001").orElseThrow().getPayloadBody())
        .isEqualTo("{\"reason\":\"invalid\"}");
  }
}

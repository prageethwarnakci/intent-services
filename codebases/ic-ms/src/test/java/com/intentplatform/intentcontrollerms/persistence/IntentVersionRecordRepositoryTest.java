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
      "spring.datasource.url=jdbc:h2:mem:icintentversion;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentVersionRecordRepositoryTest {

  @Autowired private IntentRecordRepository intentRecordRepository;

  @Autowired private IntentVersionRecordRepository repository;

  @Test
  void repositoryPersistsVersionAndFindsByIntentIdAndVersion() {
    intentRecordRepository.save(
        new IntentRecord(
            "INT-VER-001",
            IntentLifecycleStatus.ACKNOWLEDGED,
            false,
            "Accepted",
            "ispec-1",
            "{\"name\":\"Versioned intent\"}"));

    IntentVersionRecord v1 =
        repository.save(
            new IntentVersionRecord(
                "INT-VER-001",
                "v1",
                IntentVersionLifecycleStatus.ACKNOWLEDGED,
                "ispec-1",
                "{\"version\":\"v1\"}"));

    assertThat(v1.getRecordId()).isNotBlank();
    assertThat(v1.getCreatedAt()).isNotNull();

    IntentVersionRecord loaded =
        repository.findByIntentIdAndVersion("INT-VER-001", "v1").orElseThrow();

    assertThat(loaded.getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.ACKNOWLEDGED);
    assertThat(loaded.getActivatedAt()).isNull();

    loaded.transitionTo(IntentVersionLifecycleStatus.ACTIVE, Instant.now());
    repository.save(loaded);

    assertThat(
            repository.findByIntentIdAndVersion("INT-VER-001", "v1").orElseThrow().getActivatedAt())
        .isNotNull();
  }

  @Test
  void repositoryRejectsDuplicateVersionForSameIntent() {
    intentRecordRepository.save(
        new IntentRecord(
            "INT-VER-002",
            IntentLifecycleStatus.ACKNOWLEDGED,
            false,
            "Accepted",
            "ispec-1",
            "{\"name\":\"Duplicate version intent\"}"));
    repository.save(
        new IntentVersionRecord(
            "INT-VER-002",
            "v1",
            IntentVersionLifecycleStatus.ACKNOWLEDGED,
            "ispec-1",
            "{\"version\":\"v1\"}"));

    assertThatThrownBy(
            () ->
                repository.saveAndFlush(
                    new IntentVersionRecord(
                        "INT-VER-002",
                        "v1",
                        IntentVersionLifecycleStatus.ACKNOWLEDGED,
                        "ispec-1",
                        "{\"version\":\"v1-duplicate\"}")))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void findByIntentIdOrderByCreatedAtDescReturnsNewestFirst() throws InterruptedException {
    intentRecordRepository.save(
        new IntentRecord(
            "INT-VER-003",
            IntentLifecycleStatus.ACKNOWLEDGED,
            false,
            "Accepted",
            "ispec-1",
            "{\"name\":\"Ordered versions intent\"}"));
    repository.save(
        new IntentVersionRecord(
            "INT-VER-003",
            "v1",
            IntentVersionLifecycleStatus.STANDBY,
            "ispec-1",
            "{\"version\":\"v1\"}"));
    Thread.sleep(5);
    repository.save(
        new IntentVersionRecord(
            "INT-VER-003",
            "v2",
            IntentVersionLifecycleStatus.ACTIVE,
            "ispec-1",
            "{\"version\":\"v2\"}"));

    assertThat(repository.findByIntentIdOrderByCreatedAtDesc("INT-VER-003"))
        .extracting(IntentVersionRecord::getVersion)
        .containsExactly("v2", "v1");
  }

  @Test
  void transitionToTerminatedSetsTerminatedAt() {
    intentRecordRepository.save(
        new IntentRecord(
            "INT-VER-004",
            IntentLifecycleStatus.ACKNOWLEDGED,
            false,
            "Accepted",
            "ispec-1",
            "{\"name\":\"Terminated version intent\"}"));
    IntentVersionRecord version =
        repository.save(
            new IntentVersionRecord(
                "INT-VER-004",
                "v1",
                IntentVersionLifecycleStatus.REJECTED,
                "ispec-1",
                "{\"version\":\"v1\"}"));

    version.transitionTo(IntentVersionLifecycleStatus.TERMINATED, Instant.now());

    assertThat(version.getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.TERMINATED);
    assertThat(version.getTerminatedAt()).isNotNull();
  }

  @Test
  void transitionToRetiredSetsRetiredAt() {
    intentRecordRepository.save(
        new IntentRecord(
            "INT-VER-005",
            IntentLifecycleStatus.ACKNOWLEDGED,
            false,
            "Accepted",
            "ispec-1",
            "{\"name\":\"Retired version intent\"}"));
    IntentVersionRecord version =
        repository.save(
            new IntentVersionRecord(
                "INT-VER-005",
                "v1",
                IntentVersionLifecycleStatus.TERMINATED,
                "ispec-1",
                "{\"version\":\"v1\"}"));

    version.transitionTo(IntentVersionLifecycleStatus.RETIRED, Instant.now());

    assertThat(version.getVersionLifecycleStatus()).isEqualTo(IntentVersionLifecycleStatus.RETIRED);
    assertThat(version.getRetiredAt()).isNotNull();
  }

  @Test
  void transitionToStandbyDoesNotSetAnyTimestamp() {
    intentRecordRepository.save(
        new IntentRecord(
            "INT-VER-006",
            IntentLifecycleStatus.ACKNOWLEDGED,
            false,
            "Accepted",
            "ispec-1",
            "{\"name\":\"Standby version intent\"}"));
    IntentVersionRecord version =
        repository.save(
            new IntentVersionRecord(
                "INT-VER-006",
                "v1",
                IntentVersionLifecycleStatus.ACTIVE,
                "ispec-1",
                "{\"version\":\"v1\"}"));

    version.transitionTo(IntentVersionLifecycleStatus.STANDBY, Instant.now());

    assertThat(version.getVersionLifecycleStatus()).isEqualTo(IntentVersionLifecycleStatus.STANDBY);
    assertThat(version.getActivatedAt()).isNull();
    assertThat(version.getTerminatedAt()).isNull();
    assertThat(version.getRetiredAt()).isNull();
  }
}

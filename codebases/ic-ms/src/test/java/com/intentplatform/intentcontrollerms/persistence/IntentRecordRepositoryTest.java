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
      "spring.datasource.url=jdbc:h2:mem:icintent;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentRecordRepositoryTest {

  @Autowired private IntentRecordRepository repository;

  @Autowired private JdbcTemplate jdbcTemplate;

  @Test
  void flywayCreatesTheIntentTable() {
    Integer tableCount =
        jdbcTemplate.queryForObject(
            "select count(*) from INFORMATION_SCHEMA.TABLES where upper(TABLE_NAME) = 'INTENT'",
            Integer.class);

    assertThat(tableCount).isEqualTo(1);
  }

  @Test
  void repositoryPersistsIntentAndAppliesEtagAndTimestampDefaults() {
    IntentRecord record =
        new IntentRecord(
            "INT-HOSP-2026-001",
            IntentLifecycleStatus.ACKNOWLEDGED,
            false,
            "Intent request accepted for semantic validation and fulfilment.",
            "ispec-hss-001",
            "{\"name\":\"Sydney Hospital Surgical Connection Intent\"}");

    IntentRecord saved = repository.save(record);

    assertThat(saved.getEtag()).isEqualTo("intent-INT-HOSP-2026-001-v1");
    assertThat(saved.getCreatedAt()).isNotNull();
    assertThat(saved.getUpdatedAt()).isNotNull();
    assertThat(saved.getStatusChangeDate()).isNotNull();

    IntentRecord loaded = repository.findById("INT-HOSP-2026-001").orElseThrow();

    assertThat(loaded.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.ACKNOWLEDGED);
    assertThat(loaded.isBundle()).isFalse();
    assertThat(loaded.getIntentSpecificationId()).isEqualTo("ispec-hss-001");
    assertThat(loaded.getTerminatedAt()).isNull();
  }

  @Test
  void repositoryReturnsEmptyForUnknownIntentId() {
    assertThat(repository.findById("INT-DOES-NOT-EXIST")).isEmpty();
  }

  @Test
  void findByLifecycleStatusReturnsOnlyMatchingIntents() {
    repository.save(
        new IntentRecord(
            "INT-ACTIVE-001",
            IntentLifecycleStatus.ACTIVE,
            false,
            "Active",
            "ispec-1",
            "{\"name\":\"Active Intent\"}"));
    repository.save(
        new IntentRecord(
            "INT-DRAFT-001",
            IntentLifecycleStatus.DRAFT,
            false,
            null,
            null,
            "{\"name\":\"Draft Intent\"}"));

    assertThat(repository.findByLifecycleStatus(IntentLifecycleStatus.ACTIVE))
        .extracting(IntentRecord::getId)
        .containsExactly("INT-ACTIVE-001");
  }

  @Test
  void generateNextEtagIncrementsFromCurrentEtagAcrossMultipleCalls() {
    IntentRecord record =
        repository.save(
            new IntentRecord(
                "INT-ETAG-001",
                IntentLifecycleStatus.ACKNOWLEDGED,
                false,
                null,
                null,
                "{\"name\":\"Etag intent\"}"));
    assertThat(record.getEtag()).isEqualTo("intent-INT-ETAG-001-v1");

    record.generateNextEtag();
    assertThat(record.getEtag()).isEqualTo("intent-INT-ETAG-001-v2");

    record.generateNextEtag();
    assertThat(record.getEtag()).isEqualTo("intent-INT-ETAG-001-v3");
  }

  @Test
  void generateNextEtagFallsBackToVersionOneForAMalformedEtag() {
    IntentRecord record =
        repository.save(
            new IntentRecord(
                "INT-ETAG-002",
                IntentLifecycleStatus.ACKNOWLEDGED,
                false,
                null,
                null,
                "{\"name\":\"Etag intent\"}"));
    record.setEtag("not-a-versioned-etag");

    record.generateNextEtag();

    assertThat(record.getEtag()).isEqualTo("intent-INT-ETAG-002-v1");
  }

  @Test
  void projectLifecycleUpdatesStatusReasonAndStatusChangeDate() {
    IntentRecord record =
        repository.save(
            new IntentRecord(
                "INT-PROJECT-001",
                IntentLifecycleStatus.ACKNOWLEDGED,
                false,
                null,
                null,
                "{\"name\":\"Projected intent\"}"));
    Instant changeDate = Instant.now();

    record.projectLifecycle(IntentLifecycleStatus.ACTIVE, "Assurance confirmed active", changeDate);

    assertThat(record.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.ACTIVE);
    assertThat(record.getStatusReason()).isEqualTo("Assurance confirmed active");
    assertThat(record.getStatusChangeDate()).isEqualTo(changeDate);
  }

  @Test
  void settersUpdateProjectedVersionResourceBodyAndTerminatedAt() {
    IntentRecord record =
        repository.save(
            new IntentRecord(
                "INT-SETTERS-001",
                IntentLifecycleStatus.ACKNOWLEDGED,
                false,
                null,
                null,
                "{\"name\":\"Setters intent\"}"));
    Instant terminatedAt = Instant.now();

    record.setProjectedVersion("v2");
    record.setResourceBody("{\"name\":\"Updated\"}");
    record.setTerminatedAt(terminatedAt);

    assertThat(record.getProjectedVersion()).isEqualTo("v2");
    assertThat(record.getResourceBody()).isEqualTo("{\"name\":\"Updated\"}");
    assertThat(record.getTerminatedAt()).isEqualTo(terminatedAt);
  }
}

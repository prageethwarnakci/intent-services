package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest(
    classes = com.intentplatform.intentdefinitionms.IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentSpecificationRecordRepositoryTest {

  @Autowired private IntentSpecificationRecordRepository repository;

  @Autowired private JdbcTemplate jdbcTemplate;

  @Autowired private ObjectMapper objectMapper;

  @Test
  void flywayCreatesTheIntentSpecificationTable() {
    Integer tableCount =
        jdbcTemplate.queryForObject(
            "select count(*) from INFORMATION_SCHEMA.TABLES where upper(TABLE_NAME) = 'INTENT_SPECIFICATION'",
            Integer.class);

    assertThat(tableCount).isNotNull();
    assertThat(tableCount).isEqualTo(1);
  }

  @Test
  void repositoryPersistsDraftMetadataAndAppliesDefaults() {
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "spec-001",
            "hospital-surgical-slice-spec",
            "draft-001",
            NaasFixtures.orFreshVersion(null),
            SpecificationLifecycleStatus.DRAFT,
            null,
            null,
            "{\"specKey\":\"hospital-surgical-slice-spec\"}",
            null,
            null,
            NaasFixtures.naasIdFor("hospital-surgical-slice-spec"),
            BigInteger.ONE);

    IntentSpecificationRecord saved = repository.save(record);

    assertThat(saved.getDraftId()).isEqualTo("draft-001");
    assertThat(saved.getCreatedAt()).isNotNull();
    assertThat(saved.getUpdatedAt()).isNotNull();
    assertThat(saved.getLineageId()).isEqualTo("spec-001");
    assertThat(saved.getEtag()).isEqualTo("draft-001");

    IntentSpecificationRecord loaded = repository.findByDraftId("draft-001").orElseThrow();

    assertThat(loaded.getSpecId()).isEqualTo("spec-001");
    assertThat(loaded.getSpecKey()).isEqualTo("hospital-surgical-slice-spec");
    assertThat(loaded.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.DRAFT);
    assertThat(loaded.getResourceBody())
        .isEqualTo("{\"specKey\":\"hospital-surgical-slice-spec\"}");
    assertThat(loaded.getActivatedAt()).isNull();
    assertThat(loaded.getRetiredAt()).isNull();
  }

  @Test
  void repositoryPersistsGovernedFieldsInExplicitColumns() {
    ObjectNode body = objectMapper.createObjectNode();
    body.put("specKey", "governed-fields-spec");
    body.put("name", "Governed Fields Spec");
    body.put("description", "Definition-time specification");
    body.put("isBundle", false);
    body.set(
        "validFor", objectMapper.createObjectNode().put("startDateTime", "2026-07-14T00:00:00Z"));
    body.set(
        "relatedParty",
        objectMapper.createArrayNode().add(objectMapper.createObjectNode().put("id", "party-1")));
    body.set(
        "specCharacteristic",
        objectMapper.createArrayNode().add(objectMapper.createObjectNode().put("id", "context")));
    body.set(
        "expressionSpecification",
        objectMapper.createObjectNode().put("iri", "https://ime.example.com/expr"));
    body.set(
        "targetEntitySchema",
        objectMapper.createObjectNode().put("@schemaLocation", "https://ime.example.com/schema"));
    body.set("intentBehaviour", objectMapper.createObjectNode().put("category", "REALTIME"));
    body.put("intentLayer", "SERVICE");

    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "spec-002",
            "governed-fields-spec",
            "draft-002",
            NaasFixtures.orFreshVersion(null),
            SpecificationLifecycleStatus.DRAFT,
            null,
            null,
            body.toString(),
            null,
            null,
            NaasFixtures.naasIdFor("governed-fields-spec"),
            BigInteger.ONE);
    record.syncGovernedFieldsFrom(body);

    IntentSpecificationRecord saved = repository.save(record);
    IntentSpecificationRecord loaded = repository.findByDraftId("draft-002").orElseThrow();

    assertThat(saved.isBundle()).isFalse();
    assertThat(loaded.getName()).isEqualTo("Governed Fields Spec");
    assertThat(loaded.getDescription()).isEqualTo("Definition-time specification");
    assertThat(loaded.isBundle()).isFalse();
    assertThat(loaded.getValidForJson()).contains("startDateTime");
    assertThat(loaded.getRelatedPartyJson()).contains("party-1");
    assertThat(loaded.getSpecCharacteristicJson()).contains("context");
    assertThat(loaded.getExpressionSpecificationJson()).contains("https://ime.example.com/expr");
    assertThat(loaded.getTargetEntitySchemaJson()).contains("https://ime.example.com/schema");
    assertThat(loaded.getIntentBehaviourJson()).contains("REALTIME");
    assertThat(loaded.getIntentLayer()).isEqualTo("SERVICE");
  }

  // Gap 6 decision 11: GlobalExceptionHandler must map only the version/lineage unique constraint
  // to 409 VERSION_CONFLICT and everything else to 500. These tests pin what the real driver and
  // Hibernate actually report, so the discrimination is built on observed exception shapes: the
  // constraint identifier is available (case-insensitively, embedded in a longer string on H2) in
  // Hibernate's ConstraintViolationException.getConstraintName() and in the driver message.

  @Test
  void duplicateSpecIdAndVersionReportsTheSpecVersionUniqueConstraint() {
    IntentSpecificationRecord first = versionedRecord("draft-constraint-shape-1");
    IntentSpecificationRecord second = versionedRecord("draft-constraint-shape-2");
    repository.saveAndFlush(first);

    try {
      assertThatThrownBy(() -> repository.saveAndFlush(second))
          .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
          .satisfies(
              exception -> {
                org.hibernate.exception.ConstraintViolationException hibernate =
                    findCause(
                        exception, org.hibernate.exception.ConstraintViolationException.class);
                assertThat(hibernate).isNotNull();
                assertThat(hibernate.getKind())
                    .isEqualTo(
                        org.hibernate.exception.ConstraintViolationException.ConstraintKind.UNIQUE);
                assertThat(hibernate.getConstraintName())
                    .containsIgnoringCase("uk_intent_specification_spec_version");
              });
    } finally {
      repository.deleteById("draft-constraint-shape-1");
    }
  }

  @Test
  void duplicateDraftIdReportsThePrimaryKeyConstraintNotTheVersionConstraint() {
    jdbcTemplate.update(
        "insert into intent_specification (spec_id, spec_key, draft_id, version, lifecycle_status,"
            + " lineage_id, etag, resource_body, created_at, updated_at, naas_id,"
            + " naas_major_version, naas_lifecycle_status)"
            + " values ('ispec-pk-shape', 'pk-shape', 'draft-pk-shape', 'v1.0.0', 'DRAFT',"
            + " 'ispec-pk-shape', 'etag', '{}', current_timestamp, current_timestamp,"
            + " '2b1e7a50-6c0d-4d0e-9a4c-0e6f3a9c1b11', 1, 'In Study')");

    try {
      assertThatThrownBy(
              () ->
                  jdbcTemplate.update(
                      "insert into intent_specification (spec_id, spec_key, draft_id, version,"
                          + " lifecycle_status, lineage_id, etag, resource_body, created_at,"
                          + " updated_at, naas_id, naas_major_version, naas_lifecycle_status)"
                          + " values ('ispec-pk-shape-2', 'pk-shape', 'draft-pk-shape',"
                          + " 'v1.0.0', 'DRAFT', 'ispec-pk-shape-2', 'etag', '{}',"
                          + " current_timestamp, current_timestamp,"
                          + " '2b1e7a50-6c0d-4d0e-9a4c-0e6f3a9c1b11', 1, 'In Study')"))
          .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
          .satisfies(
              exception -> {
                String chain = causeChainMessages(exception);
                assertThat(chain).containsIgnoringCase("pk_intent_specification");
                assertThat(chain)
                    .doesNotContainIgnoringCase("uk_intent_specification_spec_version");
              });
    } finally {
      jdbcTemplate.update("delete from intent_specification where draft_id = 'draft-pk-shape'");
    }
  }

  @Test
  void notNullViolationCarriesNeitherVersionConstraintNorAConstraintName() {
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "insert into intent_specification (spec_id, spec_key, draft_id, version,"
                        + " lifecycle_status, lineage_id, etag, resource_body, created_at,"
                        + " updated_at) values ('ispec-nn-shape', 'nn-shape', 'draft-nn-shape',"
                        + " null, 'DRAFT', 'ispec-nn-shape', null, '{}', current_timestamp,"
                        + " current_timestamp)"))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
        .satisfies(
            exception ->
                assertThat(causeChainMessages(exception))
                    .doesNotContainIgnoringCase("uk_intent_specification_spec_version"));
  }

  private static IntentSpecificationRecord versionedRecord(String draftId) {
    return new IntentSpecificationRecord(
        "ispec-constraint-shape",
        "constraint-shape",
        draftId,
        "1.1",
        SpecificationLifecycleStatus.ACTIVE,
        "ispec-constraint-shape",
        "etag-" + draftId,
        "{}",
        java.time.Instant.now(),
        null,
        NaasFixtures.naasIdFor("constraint-shape"),
        BigInteger.ONE);
  }

  private static <T extends Throwable> T findCause(Throwable throwable, Class<T> type) {
    for (Throwable t = throwable; t != null; t = t.getCause()) {
      if (type.isInstance(t)) {
        return type.cast(t);
      }
    }
    return null;
  }

  private static String causeChainMessages(Throwable throwable) {
    StringBuilder chain = new StringBuilder();
    for (Throwable t = throwable; t != null; t = t.getCause()) {
      chain.append(t.getMessage()).append('\n');
    }
    return chain.toString();
  }
}

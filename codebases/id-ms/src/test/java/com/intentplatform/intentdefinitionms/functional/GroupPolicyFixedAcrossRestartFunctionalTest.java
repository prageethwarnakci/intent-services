package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.ROLLBACK_REMOVED_KEY;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationStatus;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.GroupSecondInstance;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The policy is fixed for the life of an instance and follows the file at each start (OpenSpec
 * change {@code id-ms-group-authorization-phase-2-observe}, task 2.16, the decision side of
 * ID-AC-030; ADR-021 6.2 "Rollout" and the rollback of section 13.3). Whole applications are
 * started by the test on the same database, with one mounted file that the test rewrites: the
 * earlier file ({@code rollback-earlier}: {@code g1} reaches {@code hospital-slice} and {@code
 * campus-wifi}) and the later one ({@code rollback-later}: {@code g1} no longer reaches {@code
 * campus-wifi}), both in mode {@code enforce}.
 *
 * <p>A running instance keeps its decisions and its hash when the file changes under it. An
 * instance started after the change hides the removed key from the group, stores and migrates
 * nothing because of it, and writes audit records with the new hash; an instance started with the
 * earlier file again restores the earlier reach. The rollback side (the policy hash metric and the
 * start-up log) is covered by the phase 1 tests.
 */
class GroupPolicyFixedAcrossRestartFunctionalTest {

  private static final String BASE = "/intentManagement/v5/intentSpecification";
  private static final String CALLER = "restart-caller";
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path directory;

  private Path mountedFile;

  @BeforeEach
  void mountTheEarlierFile() throws IOException {
    mountedFile = Files.write(directory.resolve("rules.yaml"), Fixture.ROLLBACK_EARLIER.bytes());
  }

  private static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  private static String devops() {
    return GroupTestTokens.withRoles(List.of("devops"), CALLER);
  }

  private static JsonNode jsonOf(String text) {
    try {
      return JSON.readTree(text);
    } catch (IOException e) {
      throw new IllegalStateException("Not JSON: " + text, e);
    }
  }

  /**
   * An active specification of the key that the later file removes, put there by a group with no
   * entry.
   */
  private static String seedActiveSpecification(GroupSecondInstance instance) {
    String profile =
        "\"specCharacteristic\": [{\"id\": \"context\", \"name\": \"context\"}],"
            + " \"expressionSpecification\": {\"expressionLanguage\": \"JSON-LD\","
            + " \"iri\": \"https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json\"},"
            + " \"targetEntitySchema\": {\"@schemaLocation\": \"https://ime.example.com/schema.json\","
            + " \"schemaHash\": \"sha256:abcdef\"}";
    String name = "restart-" + UUID.randomUUID().toString().substring(0, 8);
    GroupSecondInstance.Answer created =
        instance.send(
            "POST",
            BASE,
            devops(),
            UNCONFIGURED_GROUP,
            null,
            NaasFixtures.completeCreate(
                instance.bean(org.springframework.jdbc.core.JdbcTemplate.class),
                "{\"specKey\": \"" + ROLLBACK_REMOVED_KEY + "\", \"name\": \"" + name + "\"}"));
    assertThat(created.status()).as(created.body()).isEqualTo(201);
    JsonNode draft = jsonOf(created.body());
    GroupSecondInstance.Answer activated =
        instance.send(
            "PUT",
            BASE + "/draft/" + draft.path("draftId").asText(),
            devops(),
            UNCONFIGURED_GROUP,
            created.header("ETag"),
            "{\"specKey\": \""
                + ROLLBACK_REMOVED_KEY
                + "\", \"name\": \""
                + name
                + "\", \"lifecycleStatus\": \"ACTIVE\", "
                + profile
                + "}");
    assertThat(activated.status()).as(activated.body()).isEqualTo(200);
    return jsonOf(activated.body()).path("id").asText();
  }

  private static IdMsAuditRecord auditRowOf(GroupSecondInstance instance, String correlationId) {
    IdMsAuditRepository audit = instance.bean(IdMsAuditRepository.class);
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(20))
        .untilAsserted(
            () ->
                assertThat(
                        audit.findAll().stream()
                            .filter(row -> correlationId.equals(row.getCorrelationId()))
                            .toList())
                    .as("audit rows of %s", correlationId)
                    .isNotEmpty());
    List<IdMsAuditRecord> rows =
        audit.findAll().stream()
            .filter(row -> correlationId.equals(row.getCorrelationId()))
            .toList();
    assertThat(rows).as("one audit row per request").hasSize(1);
    return rows.get(0);
  }

  private static IntentSpecificationRecord rowOf(GroupSecondInstance instance, String specId) {
    return instance
        .bean(IntentSpecificationRecordRepository.class)
        .findFirstBySpecIdAndLifecycleStatusOrderByActivatedAtDesc(
            specId,
            com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus.ACTIVE)
        .orElseThrow();
  }

  // ---- a running instance keeps its policy -----------------------------------------------------

  @Test
  @DisplayName(
      "Restart: a running instance keeps its decisions and its hash when the mounted file changes")
  void aRunningInstanceKeepsItsDecisionsAndItsHash() throws Exception {
    try (GroupSecondInstance instance = GroupSecondInstance.start(mountedFile)) {
      String specId = seedActiveSpecification(instance);
      String path = BASE + "/" + specId;
      GroupSecondInstance.Answer before = instance.get(path, busops(), GROUP_ONE);
      assertThat(before.status()).as("g1 reaches campus-wifi in the earlier file").isEqualTo(200);

      Files.write(mountedFile, Fixture.ROLLBACK_LATER.bytes());
      Thread.sleep(1_500); // long enough for a polling reload to have fired, if there were one

      GroupSecondInstance.Answer after = instance.get(path, busops(), GROUP_ONE);
      assertThat(after.status())
          .as("the running instance still decides with the earlier file: %s", after.body())
          .isEqualTo(200);
      assertThat(after.body()).isEqualTo(before.body());
      assertThat(instance.bean(GroupAuthorizationStatus.class).policyVersion())
          .isEqualTo(Fixture.ROLLBACK_EARLIER.sha256());
      assertThat(auditRowOf(instance, before.correlationId()).getPolicyVersion())
          .isEqualTo(Fixture.ROLLBACK_EARLIER.sha256());
      assertThat(auditRowOf(instance, after.correlationId()).getPolicyVersion())
          .as("the hash of the file the instance started with, not of the changed file")
          .isEqualTo(Fixture.ROLLBACK_EARLIER.sha256());
      assertThat(auditRowOf(instance, after.correlationId()).getDecision()).isEqualTo("ALLOW");
    }
  }

  // ---- a new instance follows the file, and a rollback restores the earlier reach --------------

  @Test
  @DisplayName(
      "Restart: a new instance hides the removed key, stores and migrates nothing, and a rollback restores it")
  void aNewInstanceFollowsTheFileAndARollbackRestoresTheEarlierReach() throws Exception {
    String specId;
    String path;
    long records;
    long migrations;
    String body;
    try (GroupSecondInstance earlier = GroupSecondInstance.start(mountedFile)) {
      specId = seedActiveSpecification(earlier);
      path = BASE + "/" + specId;
      GroupSecondInstance.Answer served = earlier.get(path, busops(), GROUP_ONE);
      assertThat(served.status()).as(served.body()).isEqualTo(200);
      body = served.body();
      records = earlier.bean(IntentSpecificationRecordRepository.class).count();
      migrations = migrationsOf(earlier);
    }

    Files.write(mountedFile, Fixture.ROLLBACK_LATER.bytes());
    try (GroupSecondInstance later = GroupSecondInstance.start(mountedFile)) {
      GroupSecondInstance.Answer hidden = later.get(path, busops(), GROUP_ONE);

      // Nothing is stored or migrated because the file changed: checked first, so that it is
      // proved whatever the answer is.
      assertThat(later.bean(IntentSpecificationRecordRepository.class).count())
          .as("nothing is stored")
          .isEqualTo(records);
      assertThat(rowOf(later, specId).getResourceBody())
          .as("the row is untouched")
          .contains("restart-");
      assertThat(migrationsOf(later)).as("nothing is migrated").isEqualTo(migrations);
      assertThat(later.bean(GroupAuthorizationStatus.class).policyVersion())
          .isEqualTo(Fixture.ROLLBACK_LATER.sha256());
      assertThat(hidden.status())
          .as("the key was removed from g1: its next retrieve is a 404: %s", hidden.body())
          .isEqualTo(404);
      assertThat(jsonOf(hidden.body()).path("reason").asText())
          .isEqualTo("INTENT_SPECIFICATION_NOT_FOUND");
      IdMsAuditRecord row = auditRowOf(later, hidden.correlationId());
      assertThat(row.getPolicyVersion())
          .as("the audit record carries the new hash")
          .isEqualTo(Fixture.ROLLBACK_LATER.sha256())
          .isNotEqualTo(Fixture.ROLLBACK_EARLIER.sha256());
      assertThat(row.getDecision()).isEqualTo("HIDE");
      assertThat(row.getReasonCode()).isEqualTo("NOT_BOUND");
    }

    Files.write(mountedFile, Fixture.ROLLBACK_EARLIER.bytes());
    try (GroupSecondInstance rolledBack = GroupSecondInstance.start(mountedFile)) {
      GroupSecondInstance.Answer restored = rolledBack.get(path, busops(), GROUP_ONE);

      assertThat(restored.status()).as(restored.body()).isEqualTo(200);
      assertThat(restored.body()).isEqualTo(body);
      assertThat(auditRowOf(rolledBack, restored.correlationId()).getPolicyVersion())
          .isEqualTo(Fixture.ROLLBACK_EARLIER.sha256());
    }
  }

  private static long migrationsOf(GroupSecondInstance instance) {
    Long count =
        instance
            .bean(JdbcTemplate.class)
            .queryForObject("select count(*) from flyway_schema_history", Long.class);
    return count == null ? -1 : count;
  }
}

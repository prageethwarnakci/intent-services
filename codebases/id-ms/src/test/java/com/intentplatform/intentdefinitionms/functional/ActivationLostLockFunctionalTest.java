package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.functional.support.ActivationLockPauseSupport;
import com.intentplatform.intentdefinitionms.functional.support.ActivationLockPauseSupport.Coordinator;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.HeldActivationScope;
import com.intentplatform.intentdefinitionms.functional.support.HeldActivationScope.Outcome;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * ID-AC-024: an activation that loses a row lock. The activation-scope lock of another activation
 * of the same specification is held for real, so the competing request waits until the lock timeout
 * and is answered {@code 409 CONCURRENT_MODIFICATION}. The failure record has the operation of the
 * activation's route ({@code REPLACE_DRAFT_SPECIFICATION} for a {@code PUT}, {@code
 * PATCH_DRAFT_SPECIFICATION} for a {@code PATCH}), the draft keeps its state and {@code ETag}, no
 * success record is written, and the outage counters do not move. A {@code PUT} activation and a
 * {@code PATCH} activation that carries its {@code If-Match} are the cases that {@code
 * ConcurrentModificationFunctionalTest} does not have (it has a {@code PUT} and {@code PATCH} that
 * do not activate, and a {@code PATCH} activation without {@code If-Match}).
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties =
        "spring.datasource.url=jdbc:h2:mem:intent-activation-lost-lock;MODE=PostgreSQL;"
            + "DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=300")
@Import(ActivationLockPauseSupport.Config.class)
class ActivationLostLockFunctionalTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private Coordinator coordinator;
  @Autowired private IdMsAuditRepository auditRepository;
  @Autowired private MeterRegistry meterRegistry;

  private record Scenario(String key, CreatedDraft winner, CreatedDraft contested) {}

  private Scenario scenario() {
    String key = "al-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    String token = FunctionalTestJwtSupport.devopsToken();
    return new Scenario(key, createDraft(token, key), createDraft(token, key));
  }

  private double counter(String name) {
    Counter counter = meterRegistry.find(name).counter();
    return counter == null ? 0d : counter.count();
  }

  private ResponseEntity<String> exchange(
      HttpMethod method, String path, String ifMatch, String correlationId, String body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.setContentType(
        method == HttpMethod.PATCH
            ? MediaType.valueOf("application/merge-patch+json")
            : MediaType.APPLICATION_JSON);
    if (ifMatch != null) {
      headers.set(HttpHeaders.IF_MATCH, ifMatch);
    }
    if (correlationId != null) {
      headers.set("X-Correlation-Id", correlationId);
    }
    return restTemplate.exchange(url(path), method, new HttpEntity<>(body, headers), String.class);
  }

  private static String activationBody(String specKey) {
    return """
        {
          "specKey": "%s",
          "name": "Functional Test Spec",
          "lifecycleStatus": "ACTIVE",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {
            "expressionLanguage": "JSON-LD",
            "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
          },
          "targetEntitySchema": {
            "@schemaLocation": "https://ime.example.com/schema.json",
            "schemaHash": "sha256:abcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcd"
          }
        }
        """
        .formatted(specKey);
  }

  private void assertLostActivation(
      Scenario s, Outcome outcome, String correlationId, String operation, String stateBefore) {
    ResponseEntity<String> loser = outcome.loser();
    assertThat(loser.getStatusCode().value()).as(loser.getBody()).isEqualTo(409);
    JsonNode body = readTree(loser.getBody());
    assertThat(body.path("code").asText()).isEqualTo("CONCURRENT_MODIFICATION");
    assertThat(body.path("reason").asText()).isEqualTo("CONCURRENT_MODIFICATION");
    assertThat(loser.getHeaders().getFirst("X-Correlation-Id")).isEqualTo(correlationId);
    assertThat(loser.getHeaders().containsHeader(HttpHeaders.RETRY_AFTER)).isFalse();
    assertThat(outcome.loserMillis()).isGreaterThanOrEqualTo(250);
    List<IdMsAuditRecord> rows =
        auditRepository.findAll().stream()
            .filter(row -> correlationId.equals(row.getCorrelationId()))
            .toList();
    assertThat(rows)
        .as("the audit records of the loser")
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getResult()).isEqualTo("FAILURE");
              assertThat(row.getReasonCode()).isEqualTo("CONCURRENT_MODIFICATION");
              assertThat(row.getOperation()).isEqualTo(operation);
              assertThat(row.getResourceId()).isEqualTo(s.contested().draftId());
            });
    assertThat(stateOf(s.contested().draftId()))
        .as("the contested draft is as it was")
        .isEqualTo(stateBefore);
  }

  private String stateOf(String draftId) {
    return naasFixtureJdbc.queryForObject(
        "select lifecycle_status || '|' || etag || '|' || resource_body"
            + " from intent_specification where draft_id = ?",
        String.class,
        draftId);
  }

  @Test
  void aPutActivationThatLosesTheLockIs409UnderTheOperationOfThePutRoute() throws Exception {
    Scenario s = scenario();
    String correlationId = "corr-put-activation-" + UUID.randomUUID();
    String before = stateOf(s.contested().draftId());
    double errorsBefore = counter("id_ms_db_error_count");
    double opensBefore = counter("id_ms_db_circuit_breaker_open_count");

    Outcome outcome =
        HeldActivationScope.contest(
            coordinator,
            () ->
                exchange(
                    HttpMethod.PUT,
                    BASE + "/draft/" + s.winner().draftId(),
                    s.winner().etag(),
                    null,
                    activationBody(s.key())),
            () ->
                exchange(
                    HttpMethod.PUT,
                    BASE + "/draft/" + s.contested().draftId(),
                    s.contested().etag(),
                    correlationId,
                    activationBody(s.key())));

    assertLostActivation(s, outcome, correlationId, "REPLACE_DRAFT_SPECIFICATION", before);
    assertThat(counter("id_ms_db_error_count")).isEqualTo(errorsBefore);
    assertThat(counter("id_ms_db_circuit_breaker_open_count")).isEqualTo(opensBefore);
    assertThat(
            auditRepository.findAll().stream()
                .filter(row -> s.contested().draftId().equals(row.getResourceId()))
                .filter(row -> "SUCCESS".equals(row.getResult())))
        .as("no success record for the contested draft")
        .noneMatch(row -> row.getOperation().startsWith("REPLACE_DRAFT"));
  }

  @Test
  void aPatchActivationWithIfMatchThatLosesTheLockIs409UnderTheOperationOfThePatchRoute()
      throws Exception {
    Scenario s = scenario();
    String correlationId = "corr-patch-activation-" + UUID.randomUUID();
    String before = stateOf(s.contested().draftId());

    Outcome outcome =
        HeldActivationScope.contest(
            coordinator,
            () ->
                exchange(
                    HttpMethod.PUT,
                    BASE + "/draft/" + s.winner().draftId(),
                    s.winner().etag(),
                    null,
                    activationBody(s.key())),
            () ->
                exchange(
                    HttpMethod.PATCH,
                    BASE + "/draft/" + s.contested().draftId(),
                    s.contested().etag(),
                    correlationId,
                    "{\"lifecycleStatus\": \"ACTIVE\"}"));

    assertLostActivation(s, outcome, correlationId, "PATCH_DRAFT_SPECIFICATION", before);
  }
}

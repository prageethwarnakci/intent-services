package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * ID-AC-044: a {@code specKey} of 256 characters (after the trim) whose slug is short is accepted
 * and stored whole with an {@code ETag}; one of 257 characters is {@code 422 SPEC_KEY_TOO_LONG}
 * with a message that names the 256-character limit, also when its slug is over 110 characters, and
 * nothing is stored; a key with no letter or digit has the slug {@code spec}. The slug-length half
 * of the criterion (111 refused, 110 accepted, the whole life of the draft) is covered by {@code
 * DraftIdEtagLimitsRefusalFunctionalTest} and {@code DraftIdEtagLimitsLifecycleFunctionalTest}.
 */
class SpecKeyLengthLimitsFunctionalTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private IdMsAuditRepository auditRepository;

  /**
   * A key of exactly {@code length} characters whose slug is the short unique prefix and a tail.
   */
  private static String keyOfLength(int length) {
    String unique = "sk-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    return unique + "-".repeat(length - unique.length() - 1) + "b";
  }

  private ResponseEntity<String> create(String specKey, String correlationId) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.set("X-Correlation-Id", correlationId);
    return restTemplate.exchange(
        url(BASE),
        HttpMethod.POST,
        new HttpEntity<>("{\"specKey\": \"" + specKey + "\", \"name\": \"Limits\"}", headers),
        String.class);
  }

  private long rowsOf(String specKey) {
    return naasFixtureJdbc.queryForObject(
        "select count(*) from intent_specification where spec_key = ?", Long.class, specKey);
  }

  private long tracksOf(String specKey) {
    return naasFixtureJdbc.queryForObject(
        "select count(*) from naas_major_track where spec_key = ?", Long.class, specKey);
  }

  private void assertRefusedAsTooLong(String specKey, String correlationId, String limit) {
    ResponseEntity<String> response = create(specKey, correlationId);

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(422);
    JsonNode body = readTree(response.getBody());
    assertThat(body.path("code").asText()).isEqualTo("VALIDATION_FAILED");
    assertThat(body.path("reason").asText()).isEqualTo("SPEC_KEY_TOO_LONG");
    assertThat(body.path("message").asText()).contains(limit);
    assertThat(rowsOf(specKey)).as("nothing is stored").isZero();
    assertThat(tracksOf(specKey)).as("no track is stored").isZero();
    assertThat(
            auditRepository.findAll().stream()
                .filter(row -> correlationId.equals(row.getCorrelationId())))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getResult()).isEqualTo("FAILURE");
              assertThat(row.getReasonCode()).isEqualTo("SPEC_KEY_TOO_LONG");
            });
  }

  @Test
  void aKeyOf256CharactersWithAShortSlugIsAcceptedAndStoredWhole() {
    String key = keyOfLength(256);
    assertThat(key).hasSize(256);

    ResponseEntity<String> response = create(key, "corr-" + UUID.randomUUID());

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
    assertThat(response.getHeaders().getETag()).isNotBlank();
    JsonNode body = readTree(response.getBody());
    assertThat(body.path("specKey").asText()).isEqualTo(key);
    assertThat(body.path("draftId").asText().length())
        .as("the draft id holds the short slug")
        .isLessThan(60);
    assertThat(
            naasFixtureJdbc.queryForObject(
                "select spec_key from intent_specification where draft_id = ?",
                String.class,
                body.path("draftId").asText()))
        .as("the stored value is not truncated")
        .isEqualTo(key);
  }

  @Test
  void aKeyOf257CharactersWithAShortSlugIsRefusedWithAMessageNamingTheLimitOf256() {
    String key = keyOfLength(257);
    assertThat(key).hasSize(257);

    assertRefusedAsTooLong(key, "corr-" + UUID.randomUUID(), "256");
  }

  @Test
  void aKeyOf257CharactersWhoseSlugIsOver110NamesTheLimitOf256() {
    String key = "w".repeat(257);

    assertRefusedAsTooLong(key, "corr-" + UUID.randomUUID(), "256");
  }

  @Test
  void aKeyOfMoreThan256CharactersBeforeTheTrimButNotAfterIsAccepted() {
    String key = keyOfLength(256);

    ResponseEntity<String> response = create(" \\t" + key + "  ", "corr-" + UUID.randomUUID());

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
    assertThat(readTree(response.getBody()).path("specKey").asText()).isEqualTo(key);
  }

  @Test
  void aKeyWithNoLetterOrDigitHasTheSlugSpec() {
    List<String> keys = List.of("---", "!!.__ ", "\\u00e9\\u00e8");
    for (String key : keys) {
      ResponseEntity<String> response = create(key, "corr-" + UUID.randomUUID());

      assertThat(response.getStatusCode().value())
          .as(key + ": " + response.getBody())
          .isEqualTo(201);
      assertThat(readTree(response.getBody()).path("draftId").asText())
          .as("the slug of %s", key)
          .startsWith("id-draft-spec-")
          .hasSize("spec".length() + 18);
    }
  }
}

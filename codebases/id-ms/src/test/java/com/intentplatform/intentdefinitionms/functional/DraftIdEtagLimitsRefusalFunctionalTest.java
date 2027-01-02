package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.SlugLengthSpecKeys;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRepository;
import com.intentplatform.intentdefinitionms.persistence.WebhookDeliveryOutboxRepository;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Functional coverage for the limit that a draft create puts on the {@code specKey} slug: 110
 * characters, because the draft id is the slug plus 18 characters and the {@code draft_id} column
 * holds 128. A longer slug is refused with {@code 422 VALIDATION_FAILED}, reason {@code
 * SPEC_KEY_TOO_LONG}, before anything is written, and is never reported as a {@code 409}. The limit
 * is on the slug, not on the {@code specKey}. What a draft with an accepted slug can do is in
 * {@link DraftIdEtagLimitsLifecycleFunctionalTest}.
 */
class DraftIdEtagLimitsRefusalFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  /** The slug of the shortest {@code specKey} that is refused. */
  private static final int SHORTEST_REFUSED_SLUG = 111;

  /** The {@code spec_key} column holds 256 characters, so this is the longest {@code specKey}. */
  private static final int LONGEST_SPEC_KEY = 256;

  @Autowired private IntentSpecificationRecordRepository repository;
  @Autowired private IdMsAuditRepository auditRepository;
  @Autowired private WebhookDeliveryOutboxRepository outboxRepository;
  @Autowired private IntentSpecificationSubscriptionRepository subscriptionRepository;

  @Test
  void aCreateWhoseSlugIs111CharactersIsRefusedWith422AndTheReason() {
    assertCreateIsRefusedAsTooLong(SlugLengthSpecKeys.ofSlugLength('n', SHORTEST_REFUSED_SLUG));
  }

  @Test
  void aCreateWhoseSlugIs112CharactersIsRefusedWith422AndTheReason() {
    assertCreateIsRefusedAsTooLong(SlugLengthSpecKeys.ofSlugLength('p', SHORTEST_REFUSED_SLUG + 1));
  }

  @Test
  void aCreateWithTheLongestSpecKeyAndASlugOfTheSameLengthIsRefusedWith422AndTheReason() {
    assertCreateIsRefusedAsTooLong(SlugLengthSpecKeys.ofSlugLength('q', LONGEST_SPEC_KEY));
  }

  // Positive guard: the limit is on the slug. Trailing punctuation does not reach the slug (the
  // hyphen it becomes is trimmed), so this 150-character key has a slug of 60 characters.
  @Test
  void aLongSpecKeyWithPunctuationAfterAShortSlugIsAccepted() {
    String letters = SlugLengthSpecKeys.ofSlugLength('r', 60);

    assertAcceptedWithTheSlug(letters + "!".repeat(90), letters);
  }

  // Positive guard: 30 letters, 90 punctuation characters and 30 letters give a 150-character key
  // whose slug is the two runs of letters and the one hyphen that replaces the punctuation: 61.
  @Test
  void aLongSpecKeyWithPunctuationBetweenTwoShortRunsOfLettersIsAccepted() {
    String letters = SlugLengthSpecKeys.ofSlugLength('s', 30);

    assertAcceptedWithTheSlug(letters + "!".repeat(90) + letters, letters + "-" + letters);
  }

  /**
   * Sends the create and asserts the refusal: {@code 422 VALIDATION_FAILED}, reason {@code
   * SPEC_KEY_TOO_LONG}, a message that names the limit, never a {@code 409}, no specification row,
   * no outbox row for a subscription that matches every event, and one FAILURE audit row with the
   * reason.
   */
  private void assertCreateIsRefusedAsTooLong(String specKey) {
    IntentSpecificationSubscriptionRecord matchAll =
        subscriptionRepository.save(
            new IntentSpecificationSubscriptionRecord(
                "sub-slug-limit-" + UUID.randomUUID(),
                "https://consumer.example.com/listener/slug-limit",
                "",
                "subscription-slug-limit-v1",
                "{\"id\":\"slug-limit\"}"));
    String correlationId = "corr-slug-limit-" + UUID.randomUUID();
    try {
      ResponseEntity<String> response = create(specKey, correlationId);

      assertThat(response.getStatusCode())
          .as("a slug that does not fit is not a version conflict")
          .isNotEqualTo(HttpStatus.CONFLICT);
      // Spring Framework 7 names the 422 constant UNPROCESSABLE_CONTENT (see
      // CreateDraftSpecificationFunctionalTest).
      assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
      JsonNode body = readTree(response.getBody());
      assertThat(body.path("code").asText()).isEqualTo("VALIDATION_FAILED");
      assertThat(body.path("reason").asText()).isEqualTo("SPEC_KEY_TOO_LONG");
      assertThat(body.path("status").asInt()).isEqualTo(422);
      assertThat(body.path("message").asText()).contains("110");

      assertThat(repository.findBySpecKeyOrderByCreatedAtAsc(specKey))
          .as("no specification row for the refused key")
          .isEmpty();
      assertThat(
              outboxRepository.findAll().stream()
                  .filter(row -> matchAll.getSubscriptionId().equals(row.getSubscriptionId())))
          .as("no outbox row for the refused create")
          .isEmpty();
      assertThat(
              auditRepository.findAll().stream()
                  .filter(row -> correlationId.equals(row.getCorrelationId())))
          .as("the audit rows of the refused create")
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.getOperation()).isEqualTo("CREATE_SPECIFICATION");
                assertThat(row.getResult()).isEqualTo("FAILURE");
                assertThat(row.getReasonCode()).isEqualTo("SPEC_KEY_TOO_LONG");
              });
    } finally {
      subscriptionRepository.delete(matchAll);
    }
  }

  private void assertAcceptedWithTheSlug(String specKey, String slug) {
    assertThat(specKey).as("the key is longer than any slug the limit allows").hasSize(150);

    ResponseEntity<String> response = create(specKey, "corr-slug-limit-" + UUID.randomUUID());

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    JsonNode body = readTree(response.getBody());
    assertThat(body.path("specKey").asText()).isEqualTo(specKey);
    assertThat(body.path("draftId").asText())
        .startsWith("id-draft-" + slug + "-")
        .hasSize(slug.length() + 18);
    assertThat(response.getHeaders().getETag()).isNotBlank();
    assertThat(repository.findBySpecKeyOrderByCreatedAtAsc(specKey)).hasSize(1);
  }

  private ResponseEntity<String> create(String specKey, String correlationId) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.set("X-Correlation-Id", correlationId);
    HttpEntity<String> request =
        new HttpEntity<>(
            "{\"specKey\": \"" + specKey + "\", \"name\": \"Draft Id Etag Limits\"}", headers);
    return restTemplate.exchange(url(SPEC_BASE), HttpMethod.POST, request, String.class);
  }
}

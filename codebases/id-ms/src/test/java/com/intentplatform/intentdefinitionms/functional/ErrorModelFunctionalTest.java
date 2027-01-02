package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Real-HTTP coverage for the gap 6 error-model decisions (id_ms_specification.md sections 3.13,
 * 4.5, 4.6, 11.4): which failure maps to 400 vs 422 vs 409 vs 500, the pagination bounds, and the
 * body/header shape of the 401/403/413 responses produced outside the controller advice.
 */
class ErrorModelFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final String MERGE_PATCH = "application/merge-patch+json";

  @Autowired private IntentSpecificationRecordRepository repository;
  @Autowired private CacheManager cacheManager;
  @Autowired private IdMsAuditRepository auditRepository;

  // ID-AC-017 reads the oldest rows and no-cache still reads the database, so rows and cached lists
  // that earlier classes leave in the shared context (e.g. RetrieveByVersion's seeded specs) must
  // go.
  @BeforeEach
  void startFromAnEmptyStoreAndCaches() {
    repository.deleteAll();
    cacheManager.getCacheNames().forEach(name -> cacheManager.getCache(name).clear());
  }

  // The @SpringBootTest context and its H2 database are shared by every functional test class in a
  // Maven run, so rows left behind here (notably the 22 default-page drafts) would push other
  // classes' fixtures beyond the first page of the unfiltered list, e.g. in
  // ListSpecificationsFunctionalTest. Every fixture in this class uses an "errmodel-" specKey.
  @AfterEach
  void deleteErrorModelFixtures() {
    repository.deleteAll(
        repository.findAll().stream()
            .filter(r -> r.getSpecKey() != null && r.getSpecKey().startsWith("errmodel-"))
            .toList());
  }

  // ---------------------------------------------------------------------------------------------
  // Decision 1: activating a non-DRAFT record is INVALID_LIFECYCLE_TRANSITION, not
  // RESOURCE_IMMUTABLE
  // ---------------------------------------------------------------------------------------------

  @Test
  void putActivationOfAnAlreadyActiveRecordIsInvalidLifecycleTransition() {
    ActiveFixture active = createAndActivate("errmodel-put-activate-active");

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + active.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            active.etag(),
            MediaType.APPLICATION_JSON,
            activationPayload("errmodel-put-activate-active"));

    assertErrorBody(
        response,
        409,
        "INVALID_LIFECYCLE_TRANSITION",
        "INTENT_SPECIFICATION_ACTIVATION_NOT_ALLOWED");
  }

  @Test
  void patchActivationOfAnAlreadyActiveRecordIsInvalidLifecycleTransition() {
    ActiveFixture active = createAndActivate("errmodel-patch-activate-active");

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + active.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            active.etag(),
            MediaType.parseMediaType(MERGE_PATCH),
            "{\"lifecycleStatus\":\"ACTIVE\"}");

    assertErrorBody(
        response,
        409,
        "INVALID_LIFECYCLE_TRANSITION",
        "INTENT_SPECIFICATION_ACTIVATION_NOT_ALLOWED");
  }

  @Test
  void patchActivationOfARetiredRecordIsInvalidLifecycleTransition() {
    ActiveFixture active = createAndActivate("errmodel-patch-activate-retired");
    retire(active);
    String retiredEtag = currentEtag(active.draftId());

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + active.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            retiredEtag,
            MediaType.parseMediaType(MERGE_PATCH),
            "{\"lifecycleStatus\":\"ACTIVE\"}");

    assertErrorBody(
        response,
        409,
        "INVALID_LIFECYCLE_TRANSITION",
        "INTENT_SPECIFICATION_ACTIVATION_NOT_ALLOWED");
  }

  @Test
  void ordinaryFieldEditOfAnActiveRecordStaysResourceImmutable() {
    ActiveFixture active = createAndActivate("errmodel-edit-active");

    ResponseEntity<String> patch =
        exchange(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + active.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            active.etag(),
            MediaType.parseMediaType(MERGE_PATCH),
            "{\"name\":\"Renamed after activation\"}");
    assertErrorBody(patch, 409, "RESOURCE_IMMUTABLE", "ACTIVE_OR_RETIRED_SPECIFICATION_IMMUTABLE");

    ResponseEntity<String> put =
        exchange(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + active.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            active.etag(),
            MediaType.APPLICATION_JSON,
            "{\"specKey\":\"errmodel-edit-active\",\"name\":\"Replaced after activation\"}");
    assertErrorBody(put, 409, "RESOURCE_IMMUTABLE", "ACTIVE_OR_RETIRED_SPECIFICATION_IMMUTABLE");
  }

  @Test
  void ordinaryFieldEditOfARetiredRecordStaysResourceImmutable() {
    ActiveFixture active = createAndActivate("errmodel-edit-retired");
    retire(active);

    ResponseEntity<String> patch =
        exchange(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + active.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            currentEtag(active.draftId()),
            MediaType.parseMediaType(MERGE_PATCH),
            "{\"name\":\"Renamed after retirement\"}");

    assertErrorBody(patch, 409, "RESOURCE_IMMUTABLE", "ACTIVE_OR_RETIRED_SPECIFICATION_IMMUTABLE");
  }

  // ---------------------------------------------------------------------------------------------
  // Decision 3: 401 / 403 body shape, headers and WWW-Authenticate
  // ---------------------------------------------------------------------------------------------

  @Test
  void missingBearerTokenIs401WithWwwAuthenticateAndGovernedBody() {
    HttpHeaders headers = new HttpHeaders();
    headers.set("X-Correlation-Id", "errmodel-401-missing");

    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE), HttpMethod.GET, new HttpEntity<Void>(headers), String.class);

    assertErrorBody(response, 401, "UNAUTHORIZED", "AUTHENTICATION_REQUIRED");
    assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
    assertNoAuditRecordFor("errmodel-401-missing");
  }

  @Test
  void invalidBearerTokenIs401WithWwwAuthenticateAndGovernedBody() {
    HttpEntity<Void> request = bearerWithCorrelationId("this-is-not-a-jwt", "errmodel-401-invalid");

    ResponseEntity<String> response =
        restTemplate.exchange(url(SPEC_BASE), HttpMethod.GET, request, String.class);

    assertErrorBody(response, 401, "UNAUTHORIZED", "AUTHENTICATION_REQUIRED");
    assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
    assertNoAuditRecordFor("errmodel-401-invalid");
  }

  @Test
  void expiredBearerTokenIs401WithWwwAuthenticateAndGovernedBody() {
    String expired =
        FunctionalTestJwtSupport.token(
            List.of("devops"),
            "https://example-oex.test",
            "intent-definition-ms",
            Instant.now().minusSeconds(600));

    HttpEntity<Void> request = bearerWithCorrelationId(expired, "errmodel-401-expired");

    ResponseEntity<String> response =
        restTemplate.exchange(url(SPEC_BASE), HttpMethod.GET, request, String.class);

    assertErrorBody(response, 401, "UNAUTHORIZED", "AUTHENTICATION_REQUIRED");
    assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
    assertNoAuditRecordFor("errmodel-401-expired");
  }

  private static HttpEntity<Void> bearerWithCorrelationId(String token, String correlationId) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    headers.set("X-Correlation-Id", correlationId);
    return new HttpEntity<>(headers);
  }

  /**
   * A request answered 401 writes no audit record (ID-AC-063), so none holds its correlation id.
   */
  private void assertNoAuditRecordFor(String correlationId) {
    assertThat(
            auditRepository.findAll().stream()
                .filter(row -> correlationId.equals(row.getCorrelationId()))
                .toList())
        .as("audit rows of a request answered 401")
        .isEmpty();
  }

  @Test
  void authenticatedCallerGetsNoWwwAuthenticateChallenge() {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE),
            HttpMethod.GET,
            withAuth(FunctionalTestJwtSupport.busopsToken()),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getHeaders().containsHeader(HttpHeaders.WWW_AUTHENTICATE)).isFalse();
  }

  @Test
  void invalidBearerTokenBodyDoesNotExposeTheJwtFailureReason() {
    ResponseEntity<String> malformed =
        restTemplate.exchange(
            url(SPEC_BASE), HttpMethod.GET, withAuth("this-is-not-a-jwt"), String.class);
    ResponseEntity<String> expired =
        restTemplate.exchange(
            url(SPEC_BASE),
            HttpMethod.GET,
            withAuth(
                FunctionalTestJwtSupport.token(
                    List.of("devops"),
                    "https://example-oex.test",
                    "intent-definition-ms",
                    Instant.now().minusSeconds(600))),
            String.class);

    for (ResponseEntity<String> response : List.of(malformed, expired)) {
      assertThat(response.getBody())
          .doesNotContainIgnoringCase("jwt")
          .doesNotContainIgnoringCase("invalid_token")
          .doesNotContainIgnoringCase("expired")
          .doesNotContainIgnoringCase("malformed")
          .doesNotContainIgnoringCase("signature");
      assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE))
          .doesNotContain("error")
          .doesNotContain("description");
    }
  }

  @Test
  void forbiddenResponsesCarryNoWwwAuthenticateChallenge() {
    ResponseEntity<String> routeRole =
        restTemplate.exchange(
            url(SPEC_BASE),
            HttpMethod.GET,
            withAuth(FunctionalTestJwtSupport.negativeToken()),
            String.class);

    assertErrorBody(routeRole, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    assertThat(routeRole.getHeaders().containsHeader(HttpHeaders.WWW_AUTHENTICATE)).isFalse();
  }

  @Test
  void routeRoleFailureIs403WithGovernedBody() {
    // A caller holding none of busops/devops/hubops is rejected by the route-level rule.
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE),
            HttpMethod.GET,
            withAuth(FunctionalTestJwtSupport.negativeToken()),
            String.class);

    assertErrorBody(response, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
  }

  @Test
  void devopsOnlyRouteRejectsBusopsWithGovernedBody() {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/ispec-errmodel-any"),
            HttpMethod.DELETE,
            withAuthAndIfMatch(FunctionalTestJwtSupport.busopsToken(), "\"any\""),
            String.class);

    assertErrorBody(response, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
  }

  @Test
  void lifecycleStatusFieldRuleRejectsBusopsWith403GovernedBody() {
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), "errmodel-field-rule");

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + draft.draftId(),
            FunctionalTestJwtSupport.busopsToken(),
            draft.etag(),
            MediaType.parseMediaType(MERGE_PATCH),
            "{\"lifecycleStatus\":\"DRAFT\"}");

    assertErrorBody(response, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
  }

  // ---------------------------------------------------------------------------------------------
  // Decision 4: request size limit (1 MiB default) and ordering ahead of authentication
  // ---------------------------------------------------------------------------------------------

  @Test
  void oversizedAuthenticatedRequestIs413WithGovernedBody() {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE),
            HttpMethod.POST,
            withAuth(FunctionalTestJwtSupport.devopsToken(), paddedCreateBody(1_048_577)),
            String.class);

    assertErrorBody(response, 413, "PAYLOAD_TOO_LARGE", "REQUEST_SIZE_LIMIT_EXCEEDED");
    assertThat(response.getHeaders().containsHeader(HttpHeaders.WWW_AUTHENTICATE)).isFalse();
  }

  @Test
  void oversizedUnauthenticatedRequestIs413NotUnauthorized() {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);

    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE),
            HttpMethod.POST,
            new HttpEntity<>(paddedCreateBody(1_048_577), headers),
            String.class);

    assertErrorBody(response, 413, "PAYLOAD_TOO_LARGE", "REQUEST_SIZE_LIMIT_EXCEEDED");
    assertThat(response.getHeaders().containsHeader(HttpHeaders.WWW_AUTHENTICATE)).isFalse();
  }

  @Test
  void requestExactlyAtTheOneMebibyteDefaultIsNotRejectedForSize() {
    String body = paddedCreateBody(1_048_576);
    assertThat(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSize(1_048_576);

    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE),
            HttpMethod.POST,
            withAuth(FunctionalTestJwtSupport.devopsToken(), body),
            String.class);

    // The padding may still fail field rules downstream; the point is the size filter let it by.
    assertThat(response.getStatusCode().value()).isNotEqualTo(413);
    assertThat(response.getStatusCode().value()).isNotEqualTo(401);
  }

  // ---------------------------------------------------------------------------------------------
  // Decisions 5 + 6: pagination defaults, bounds (422 out-of-range, 400 non-numeric, not clamped),
  // headers, ordering
  // ---------------------------------------------------------------------------------------------

  @Test
  void listWithoutPaginationParametersUsesOffsetZeroLimitTwentyAndReportsCounts() {
    for (int i = 0; i < 22; i++) {
      createDraft(FunctionalTestJwtSupport.devopsToken(), "errmodel-page-default-" + i);
    }

    ResponseEntity<String> response = list("");

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    int total = Integer.parseInt(response.getHeaders().getFirst("X-Total-Count"));
    assertThat(total).isGreaterThanOrEqualTo(22);
    JsonNode body = readTree(response.getBody());
    assertThat(body.isArray()).isTrue();
    assertThat(body).hasSize(20);
    assertThat(response.getHeaders().getFirst("X-Result-Count")).isEqualTo("20");
    assertThat(response.getHeaders().containsHeader(HttpHeaders.LINK)).isFalse();
  }

  @Test
  void listResultCountReflectsTheReturnedPageNotTheTotal() {
    createDraft(FunctionalTestJwtSupport.devopsToken(), "errmodel-page-count-a");
    createDraft(FunctionalTestJwtSupport.devopsToken(), "errmodel-page-count-b");

    ResponseEntity<String> response = list("?offset=0&limit=1");

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getHeaders().getFirst("X-Result-Count")).isEqualTo("1");
    assertThat(Integer.parseInt(response.getHeaders().getFirst("X-Total-Count")))
        .isGreaterThanOrEqualTo(2);
    assertThat(readTree(response.getBody())).hasSize(1);
    assertThat(response.getHeaders().containsHeader(HttpHeaders.LINK)).isFalse();
  }

  @Test
  void listIsOrderedByCreationTimeAscending() throws InterruptedException {
    List<String> keys = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      String key = "errmodel-page-order-" + i;
      createDraft(FunctionalTestJwtSupport.devopsToken(), key);
      keys.add(key);
      Thread.sleep(15);
    }

    ResponseEntity<String> response = list("?offset=0&limit=1000&fields=specKey,creationDate");

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    JsonNode body = readTree(response.getBody());
    List<String> seenKeys = new ArrayList<>();
    String previous = null;
    for (JsonNode item : body) {
      String created = item.path("creationDate").asText();
      if (previous != null) {
        assertThat(Instant.parse(created)).isAfterOrEqualTo(Instant.parse(previous));
      }
      previous = created;
      if (keys.contains(item.path("specKey").asText())) {
        seenKeys.add(item.path("specKey").asText());
      }
    }
    assertThat(seenKeys).containsExactlyElementsOf(keys);
  }

  /**
   * ID-AC-017: {@code offset} defaults to 0. The default-page test above never checks where the
   * page starts, so a default of 1 would pass it. With at least three known records the first
   * parameterless element must be the oldest one (the same as {@code offset=0&limit=1}) and never
   * the element that {@code offset=1&limit=1} serves.
   */
  @Test
  void idAc017ListWithoutParametersStartsAtOffsetZeroLikeAnExplicitOffsetZero()
      throws InterruptedException {
    createDraft(FunctionalTestJwtSupport.devopsToken(), "errmodel-page-offset-a");
    Thread.sleep(15);
    createDraft(FunctionalTestJwtSupport.devopsToken(), "errmodel-page-offset-b");
    Thread.sleep(15);
    createDraft(FunctionalTestJwtSupport.devopsToken(), "errmodel-page-offset-c");

    ResponseEntity<String> parameterless = list("");
    ResponseEntity<String> explicit = list("?offset=0&limit=20");
    ResponseEntity<String> firstOnly = list("?offset=0&limit=1");
    ResponseEntity<String> secondOnly = list("?offset=1&limit=1");

    for (ResponseEntity<String> response :
        List.of(parameterless, explicit, firstOnly, secondOnly)) {
      assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }
    JsonNode parameterlessBody = readTree(parameterless.getBody());
    JsonNode explicitBody = readTree(explicit.getBody());
    assertThat(explicitBody.size()).isGreaterThanOrEqualTo(3);
    assertThat(specKeys(parameterlessBody)).containsExactlyElementsOf(specKeys(explicitBody));
    assertThat(parameterless.getHeaders().getFirst("X-Total-Count"))
        .isEqualTo(explicit.getHeaders().getFirst("X-Total-Count"));
    assertThat(parameterless.getHeaders().getFirst("X-Result-Count"))
        .isEqualTo(explicit.getHeaders().getFirst("X-Result-Count"));

    String oldest = specKeys(readTree(firstOnly.getBody())).get(0);
    String secondOldest = specKeys(readTree(secondOnly.getBody())).get(0);
    assertThat(oldest).isNotEqualTo(secondOldest);
    assertThat(specKeys(parameterlessBody).get(0)).isEqualTo(oldest);
    assertThat(specKeys(parameterlessBody).get(1)).isEqualTo(secondOldest);
  }

  @Test
  void listAtTheDocumentedWindowBoundaryIsAccepted() {
    assertThat(list("?offset=0&limit=5000").getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(list("?offset=4999&limit=1").getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(list("?offset=0&limit=1").getStatusCode()).isEqualTo(HttpStatus.OK);
  }

  @Test
  void listOutOfRangeOffsetOrLimitIs422NotClamped() {
    for (String query :
        List.of(
            "?offset=-1&limit=10",
            "?offset=0&limit=0",
            "?offset=0&limit=-5",
            "?offset=0&limit=5001",
            "?offset=5000&limit=1",
            "?offset=4980&limit=21",
            "?offset=2147483647&limit=20")) {
      ResponseEntity<String> response = list(query);
      assertThat(response.getStatusCode().value()).as(query).isEqualTo(422);
      assertThat(response.getBody()).as(query).contains("\"code\":\"VALIDATION_FAILED\"");
      assertThat(response.getBody()).as(query).contains("\"status\":422");
      assertThat(response.getHeaders().containsHeader("X-Total-Count")).as(query).isFalse();
    }
  }

  @Test
  void listNonNumericOffsetOrLimitIs400() {
    for (String query : List.of("?offset=abc", "?limit=abc", "?offset=1.5", "?limit=ten")) {
      ResponseEntity<String> response = list(query);
      assertThat(response.getStatusCode().value()).as(query).isEqualTo(400);
      assertThat(response.getBody()).as(query).contains("\"code\":\"BAD_REQUEST\"");
    }
  }

  @Test
  void listUnknownLifecycleStatusFilterIs400() {
    ResponseEntity<String> response = list("?lifecycleStatus=NOT_A_STATE");

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(response.getBody()).contains("\"code\":\"BAD_REQUEST\"");
  }

  // ---------------------------------------------------------------------------------------------
  // Decision 7: missing mandatory field is 422; unparseable body stays 400
  // ---------------------------------------------------------------------------------------------

  @Test
  void createWithoutSpecKeyIs422ValidationFailed() {
    ResponseEntity<String> response =
        post(FunctionalTestJwtSupport.devopsToken(), "{\"name\":\"No specKey\"}");

    assertErrorBody(response, 422, "VALIDATION_FAILED", "VALIDATION_FAILED");
  }

  @Test
  void createWithBlankSpecKeyIs422ValidationFailed() {
    ResponseEntity<String> response =
        post(FunctionalTestJwtSupport.devopsToken(), "{\"specKey\":\"   \",\"name\":\"Blank\"}");

    assertErrorBody(response, 422, "VALIDATION_FAILED", "VALIDATION_FAILED");
  }

  @Test
  void putWithoutNameIs422ValidationFailed() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "errmodel-put-no-name");

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + draft.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            draft.etag(),
            MediaType.APPLICATION_JSON,
            "{\"specKey\":\"errmodel-put-no-name\"}");

    assertErrorBody(response, 422, "VALIDATION_FAILED", "VALIDATION_FAILED");
  }

  @Test
  void putActivationMissingActiveProfileFieldsIs422ValidationFailed() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "errmodel-put-activate-incomplete");

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + draft.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            draft.etag(),
            MediaType.APPLICATION_JSON,
            "{\"specKey\":\"errmodel-put-activate-incomplete\",\"name\":\"Incomplete\","
                + "\"lifecycleStatus\":\"ACTIVE\"}");

    assertErrorBody(response, 422, "VALIDATION_FAILED", "VALIDATION_FAILED");
    assertThat(currentStatus(draft.draftId())).isEqualTo("DRAFT");
  }

  @Test
  void patchActivationMissingActiveProfileFieldsIs422ValidationFailed() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "errmodel-patch-activate-incomplete");

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + draft.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            draft.etag(),
            MediaType.parseMediaType(MERGE_PATCH),
            "{\"lifecycleStatus\":\"ACTIVE\"}");

    assertErrorBody(response, 422, "VALIDATION_FAILED", "VALIDATION_FAILED");
    assertThat(currentStatus(draft.draftId())).isEqualTo("DRAFT");
  }

  // ---------------------------------------------------------------------------------------------
  // ID-AC-021: the ACTIVE profile is enforced at activation. PUT validates the request body alone
  // and the immutable-specKey check runs first.
  // ---------------------------------------------------------------------------------------------

  @Test
  void idAc021PutActivationWithoutSpecKeyIs422SpecKeyRequiredAndTheDraftStaysDraft() {
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), "errmodel-put-no-key");

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + draft.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            draft.etag(),
            MediaType.APPLICATION_JSON,
            """
            {
              "name": "Everything but specKey",
              "lifecycleStatus": "ACTIVE",
              "specCharacteristic": [{"id": "context", "name": "context"}],
              "expressionSpecification": {
                "expressionLanguage": "JSON-LD",
                "iri": "https://example.com/expr"
              },
              "targetEntitySchema": {"@schemaLocation": "https://example.com/schema.json"}
            }
            """);

    assertErrorBody(response, 422, "VALIDATION_FAILED", "VALIDATION_FAILED");
    assertThat(readTree(response.getBody()).path("message").asText())
        .contains("specKey is required.");
    assertThat(currentStatus(draft.draftId())).isEqualTo("DRAFT");
    assertThat(currentEtag(draft.draftId())).isEqualTo(draft.etag());
  }

  @ParameterizedTest(name = "ID-AC-021: plain PUT with specKey \"{0}\" is 400 and changes nothing")
  @ValueSource(strings = {"errmodel-some-other-key", "", "   "})
  void idAc021PlainPutWithADifferingOrBlankSpecKeyIs400AndTheDraftIsUnchanged(String specKey) {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "errmodel-put-key-plain");

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + draft.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            draft.etag(),
            MediaType.APPLICATION_JSON,
            "{\"specKey\":\"" + specKey + "\",\"name\":\"Renamed by a rejected PUT\"}");

    assertErrorBody(response, 400, "BAD_REQUEST", "BAD_REQUEST");
    assertThat(readTree(response.getBody()).path("message").asText())
        .contains("specKey cannot be changed for an existing draft");
    assertDraftUntouched(draft, "errmodel-put-key-plain");
  }

  /**
   * The body also fails the ACTIVE profile (no expressionSpecification and so on), so a 422 here
   * would mean profile validation ran before the immutable-specKey check.
   */
  @ParameterizedTest(
      name = "ID-AC-021: PUT activation with specKey \"{0}\" is 400, before profile validation")
  @ValueSource(strings = {"errmodel-some-other-key", "", "   "})
  void idAc021PutActivationWithADifferingOrBlankSpecKeyIs400BeforeProfileValidation(
      String specKey) {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "errmodel-put-key-activation");

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + draft.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            draft.etag(),
            MediaType.APPLICATION_JSON,
            "{\"specKey\":\""
                + specKey
                + "\",\"name\":\"Renamed by a rejected activation\","
                + "\"lifecycleStatus\":\"ACTIVE\"}");

    assertErrorBody(response, 400, "BAD_REQUEST", "BAD_REQUEST");
    assertThat(readTree(response.getBody()).path("message").asText())
        .contains("specKey cannot be changed for an existing draft");
    assertDraftUntouched(draft, "errmodel-put-key-activation");
  }

  /**
   * A fully governed stored draft does not help a PUT activation: the ACTIVE profile is checked
   * against the request body alone, not the stored body overlaid with the request (which is what
   * PATCH activation does).
   */
  @Test
  void idAc021PutActivationValidatesTheRequestBodyAloneNotTheStoredBody() {
    CreatedDraft draft = createGovernedDraft("errmodel-put-request-alone");

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + draft.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            draft.etag(),
            MediaType.APPLICATION_JSON,
            "{\"specKey\":\"errmodel-put-request-alone\",\"name\":\"Name only\","
                + "\"lifecycleStatus\":\"ACTIVE\"}");

    assertErrorBody(response, 422, "VALIDATION_FAILED", "VALIDATION_FAILED");
    assertThat(readTree(response.getBody()).path("message").asText())
        .contains("expressionSpecification is required for the ACTIVE profile.")
        .doesNotContain("specCharacteristic")
        .doesNotContain("targetEntitySchema");
    assertThat(currentStatus(draft.draftId())).isEqualTo("DRAFT");
    assertThat(currentEtag(draft.draftId())).isEqualTo(draft.etag());
  }

  @Test
  void idAc021PatchActivationOfAGovernedDraftWithoutSpecCharacteristicActivates() {
    ResponseEntity<String> created =
        post(
            FunctionalTestJwtSupport.devopsToken(),
            governedPayload("errmodel-no-spec-characteristic")
                .replace(
                    "\"specCharacteristic\": [{\"id\": \"context\", \"name\": \"context\"}],", ""));
    assertThat(created.getStatusCode().value()).isEqualTo(201);
    assertThat(readTree(created.getBody()).has("specCharacteristic")).isFalse();
    String draftId = readTree(created.getBody()).path("draftId").asText();

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + draftId,
            FunctionalTestJwtSupport.devopsToken(),
            created.getHeaders().getETag(),
            MediaType.parseMediaType(MERGE_PATCH),
            "{\"lifecycleStatus\":\"ACTIVE\"}");

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(currentStatus(draftId)).isEqualTo("ACTIVE");
  }

  @Test
  void idAc021PutActivationWithAnEmptySpecCharacteristicArrayIs422AndTheDraftStaysDraft() {
    CreatedDraft draft = createGovernedDraft("errmodel-empty-spec-characteristic");

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + draft.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            draft.etag(),
            MediaType.APPLICATION_JSON,
            activationPayload("errmodel-empty-spec-characteristic")
                .replace("[{\"id\": \"context\", \"name\": \"context\"}]", "[]"));

    assertErrorBody(response, 422, "VALIDATION_FAILED", "VALIDATION_FAILED");
    assertThat(readTree(response.getBody()).path("message").asText())
        .contains("specCharacteristic must be a non-empty array.");
    assertThat(currentStatus(draft.draftId())).isEqualTo("DRAFT");
  }

  @Test
  void malformedJsonAndEmptyBodyOnCreateStayBadRequest() {
    ResponseEntity<String> malformed =
        post(FunctionalTestJwtSupport.devopsToken(), "{\"specKey\": ");
    assertErrorBody(malformed, 400, "BAD_REQUEST", "BAD_REQUEST");

    ResponseEntity<String> empty = post(FunctionalTestJwtSupport.devopsToken(), "");
    assertErrorBody(empty, 400, "BAD_REQUEST", "BAD_REQUEST");
  }

  // ---------------------------------------------------------------------------------------------
  // Decision 8: server-managed fields stay 400
  // ---------------------------------------------------------------------------------------------

  @Test
  void serverManagedFieldsOnCreateStayBadRequest() {
    // The version is not a server-managed field on create: the author sends it (see
    // CreateMajorTrackFunctionalTest).
    for (String field : List.of("\"id\":\"ispec-x\"", "\"draftId\":\"d-x\"")) {
      ResponseEntity<String> response =
          post(
              FunctionalTestJwtSupport.devopsToken(),
              "{\"specKey\":\"errmodel-managed-create\",\"name\":\"Managed\"," + field + "}");
      assertThat(response.getStatusCode().value()).as(field).isEqualTo(400);
      assertThat(response.getBody()).as(field).contains("\"code\":\"BAD_REQUEST\"");
    }
  }

  @Test
  void serverManagedFieldsOnPutAndPatchStayBadRequest() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "errmodel-managed-update");

    ResponseEntity<String> put =
        exchange(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + draft.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            draft.etag(),
            MediaType.APPLICATION_JSON,
            "{\"specKey\":\"errmodel-managed-update\",\"name\":\"Managed\",\"href\":\"/x\"}");
    assertErrorBody(put, 400, "BAD_REQUEST", "BAD_REQUEST");

    ResponseEntity<String> patch =
        exchange(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + draft.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            draft.etag(),
            MediaType.parseMediaType(MERGE_PATCH),
            "{\"href\":\"/x\"}");
    assertErrorBody(patch, 400, "BAD_REQUEST", "BAD_REQUEST");
  }

  // ---------------------------------------------------------------------------------------------
  // PATCH activation with fields other than lifecycleStatus is a 409 lifecycle conflict
  // ---------------------------------------------------------------------------------------------

  @Test
  void patchActivationWithExtraFieldsIs409AndLeavesTheDraftUntouched() {
    CreatedDraft draft = createGovernedDraft("errmodel-patch-activate-extra");

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + draft.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            draft.etag(),
            MediaType.parseMediaType(MERGE_PATCH),
            "{\"lifecycleStatus\":\"ACTIVE\",\"name\":\"Renamed while activating\"}");

    assertErrorBody(
        response,
        409,
        "INVALID_LIFECYCLE_TRANSITION",
        "INTENT_SPECIFICATION_ACTIVATION_NOT_ALLOWED");
    assertThat(currentStatus(draft.draftId())).isEqualTo("DRAFT");
  }

  @Test
  void patchActivationWithOnlyLifecycleStatusStillActivatesAGovernedDraft() {
    CreatedDraft draft = createGovernedDraft("errmodel-patch-activate-only");

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + draft.draftId(),
            FunctionalTestJwtSupport.devopsToken(),
            draft.etag(),
            MediaType.parseMediaType(MERGE_PATCH),
            "{\"lifecycleStatus\":\"ACTIVE\"}");

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(currentStatus(draft.draftId())).isEqualTo("ACTIVE");
  }

  // ---------------------------------------------------------------------------------------------
  // helpers
  // ---------------------------------------------------------------------------------------------

  /** Asserts status, common error body fields and the governed error headers. */
  private void assertErrorBody(
      ResponseEntity<String> response, int status, String code, String reason) {
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(status);
    assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE))
        .startsWith("application/json");
    assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_LANGUAGE)).isEqualTo("en-AU");
    assertThat(response.getHeaders().getFirst("X-Platform-Extension")).isEqualTo("true");
    assertThat(response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
    JsonNode body = readTree(response.getBody());
    assertThat(body.path("code").asText()).isEqualTo(code);
    if (reason != null) {
      assertThat(body.path("reason").asText()).isEqualTo(reason);
    } else {
      assertThat(body.path("reason").asText()).isNotBlank();
    }
    assertThat(body.path("message").asText()).isNotBlank();
    assertThat(body.path("status").asInt()).isEqualTo(status);
    assertThat(body.path("referenceError").asText())
        .isEqualTo("https://ime.example.com.au/errors/" + code);
    assertThat(body.path("@type").asText()).isEqualTo("Error");
  }

  private static List<String> specKeys(JsonNode list) {
    List<String> keys = new ArrayList<>();
    for (JsonNode item : list) {
      keys.add(item.path("specKey").asText());
    }
    return keys;
  }

  /** The draft is still DRAFT with its create-time etag, name and specKey. */
  private void assertDraftUntouched(CreatedDraft draft, String specKey) {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()),
            HttpMethod.GET,
            withAuth(FunctionalTestJwtSupport.devopsToken()),
            String.class);
    JsonNode body = readTree(response.getBody());
    assertThat(body.path("lifecycleStatus").asText()).isEqualTo("DRAFT");
    assertThat(body.path("specKey").asText()).isEqualTo(specKey);
    assertThat(body.path("name").asText()).isEqualTo("Functional Test Spec");
    assertThat(response.getHeaders().getETag()).isEqualTo(draft.etag());
  }

  /**
   * Sends {@code Cache-Control: no-cache} so these tests prove the list rules (ID-AC-017), not
   * cache freshness: a draft create does no cache work (§3.12 Refresh) and lists lag otherwise.
   */
  private ResponseEntity<String> list(String query) {
    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.busopsToken());
    HttpHeaders headers = new HttpHeaders();
    headers.putAll(request.getHeaders());
    headers.set(HttpHeaders.CACHE_CONTROL, "no-cache");
    return restTemplate.exchange(
        url(SPEC_BASE + query), HttpMethod.GET, new HttpEntity<>(headers), String.class);
  }

  private ResponseEntity<String> post(String token, String body) {
    return restTemplate.exchange(
        url(SPEC_BASE), HttpMethod.POST, withAuth(token, body), String.class);
  }

  private ResponseEntity<String> exchange(
      HttpMethod method,
      String path,
      String token,
      String ifMatch,
      MediaType contentType,
      String body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    headers.setContentType(contentType);
    if (ifMatch != null) {
      headers.set(HttpHeaders.IF_MATCH, ifMatch);
    }
    return restTemplate.exchange(url(path), method, new HttpEntity<>(body, headers), String.class);
  }

  /** An activated record addressed by both its draft-route id and its resolved id. */
  private record ActiveFixture(String draftId, String specId, String etag) {}

  private ActiveFixture createAndActivate(String specKey) {
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    ActivatedSpecification active =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(), draft.draftId(), draft.etag(), specKey);
    return new ActiveFixture(draft.draftId(), active.specId(), active.etag());
  }

  private void retire(ActiveFixture active) {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + active.specId()),
            HttpMethod.DELETE,
            withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), active.etag()),
            String.class);
    if (response.getStatusCode().value() != 204) {
      throw new IllegalStateException("Fixture setup failed retiring: " + response.getStatusCode());
    }
  }

  private String currentEtag(String draftId) {
    return restTemplate
        .exchange(
            url(SPEC_BASE + "/draft/" + draftId),
            HttpMethod.GET,
            withAuth(FunctionalTestJwtSupport.devopsToken()),
            String.class)
        .getHeaders()
        .getETag();
  }

  private String currentStatus(String draftId) {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draftId),
            HttpMethod.GET,
            withAuth(FunctionalTestJwtSupport.devopsToken()),
            String.class);
    return readTree(response.getBody()).path("lifecycleStatus").asText();
  }

  private CreatedDraft createGovernedDraft(String specKey) {
    ResponseEntity<String> response =
        post(FunctionalTestJwtSupport.devopsToken(), governedPayload(specKey));
    if (response.getStatusCode().value() != 201) {
      throw new IllegalStateException(
          "Fixture setup failed creating governed draft: " + response.getStatusCode());
    }
    JsonNode body = readTree(response.getBody());
    return new CreatedDraft(
        body.path("draftId").asText(), body.path("id").asText(), response.getHeaders().getETag());
  }

  private static String governedPayload(String specKey) {
    return """
        {
          "specKey": "%s",
          "name": "Error Model Governed Draft",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {
            "expressionLanguage": "JSON-LD",
            "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
          },
          "targetEntitySchema": {
            "@schemaLocation": "https://ime.example.com/schema.json",
            "schemaHash": "sha256:abcdef"
          }
        }
        """
        .formatted(specKey);
  }

  private static String activationPayload(String specKey) {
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
            "schemaHash": "sha256:abcdef"
          }
        }
        """
        .formatted(specKey);
  }

  /** A create body whose UTF-8 size is exactly {@code totalBytes}, padded inside {@code name}. */
  private static String paddedCreateBody(int totalBytes) {
    String prefix =
        "{\"specKey\":\"errmodel-size-limit\",\"naasId\":\""
            + NaasFixtures.naasIdFor("errmodel-size-limit")
            + "\",\"version\":\"v1.0.0\",\"name\":\"";
    String suffix = "\"}";
    int padding = totalBytes - prefix.length() - suffix.length();
    return prefix + "x".repeat(padding) + suffix;
  }
}

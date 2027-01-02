package com.intentplatform.intentcontrollerms.functional;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.functional.support.FunctionalWireMockSupport;
import com.intentplatform.intentcontrollerms.persistence.IntentRecordRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;

/**
 * Functional coverage for {@code /intentManagement/v5/intent} (create, retrieve, list, update,
 * terminate) per {@code specs/ic-ms-functional-test-coverage/spec.md}'s "Create Intent", "Retrieve
 * by id and list", "Update (PUT/PATCH)", and "Termination (DELETE by id)" requirements. Drives
 * every request over real HTTP against the actual embedded server ({@link
 * SpringBootTest.WebEnvironment#RANDOM_PORT}) via {@link TestRestTemplate}, not MockMvc's
 * in-process dispatcher -- {@link com.intentplatform.intentcontrollerms.web.IntentControllerTest}
 * already covers the same routes' request/response mapping edge cases in-process; this class proves
 * they actually work over the wire.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icintentfunctional;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentFunctionalTest extends FunctionalWireMockSupport {

  private static final String INTENT_BASE = "/intentManagement/v5/intent";
  private static final String SPEC_ID = "ispec-hss-001";
  private static final String EXPRESSION_IRI =
      "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0";

  private static final String DRAFT_REQUEST =
      """
      {
        "name": "Sydney Hospital Surgical Connection Intent",
        "humanExpression": "I need a surgical connection in Sydney Hospital.",
        "submit": false,
        "@type": "Intent",
        "@baseType": "Entity"
      }
      """;

  private static final String ADMISSION_REQUEST =
      """
      {
        "name": "Sydney Hospital Surgical Connection Intent",
        "submit": true,
        "intentSpecification": {
          "id": "ispec-hss-001",
          "specKey": "hospital-surgical-slice-spec"
        },
        "expression": {
          "@type": "JsonLdExpression",
          "iri": "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0",
          "expressionValue": { "context": {} }
        }
      }
      """;

  @Autowired private TestRestTemplate restTemplate;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private IntentRecordRepository intentRepository;
  @Autowired private MeterRegistry meterRegistry;

  private HttpHeaders jsonHeaders(String token) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.setAccept(java.util.List.of(MediaType.APPLICATION_JSON));
    if (token != null) {
      headers.setBearerAuth(token);
    }
    return headers;
  }

  private ResponseEntity<String> createDraft(String token) {
    return restTemplate.exchange(
        INTENT_BASE,
        HttpMethod.POST,
        new HttpEntity<>(DRAFT_REQUEST, jsonHeaders(token)),
        String.class);
  }

  private String createDraftAndReturnId() throws Exception {
    ResponseEntity<String> response = createDraft(FunctionalTestJwtSupport.devopsToken());
    return objectMapper.readTree(response.getBody()).path("id").asText();
  }

  // --- 2.1 Create ---

  @Test
  void createDraftIntentSucceedsForBusopsAndDevops() {
    ResponseEntity<String> busopsResponse = createDraft(FunctionalTestJwtSupport.busopsToken());
    assertThat(busopsResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(busopsResponse.getHeaders().getLocation()).isNotNull();
    assertThat(busopsResponse.getHeaders().getETag()).isNotNull();

    ResponseEntity<String> devopsResponse = createDraft(FunctionalTestJwtSupport.devopsToken());
    assertThat(devopsResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED);
  }

  @Test
  void createIntentIsRejectedForCallerWithoutGovernanceRole() {
    ResponseEntity<String> response = createDraft(FunctionalTestJwtSupport.noGovernanceRoleToken());
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void createIntentIsRejectedWithNoToken() {
    ResponseEntity<String> response = createDraft(null);
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  void createIntentIsRejectedWithInvalidToken() {
    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE,
            HttpMethod.POST,
            new HttpEntity<>(
                DRAFT_REQUEST,
                jsonHeaders(
                    FunctionalTestJwtSupport.tokenWithWrongIssuer(java.util.List.of("busops")))),
            String.class);
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  void createIntentWithInvalidPayloadReturnsGovernedValidationStatus() {
    String missingSpecId =
        """
        {
          "name": "Sydney Hospital Surgical Connection Intent",
          "submit": true,
          "expression": {
            "@type": "JsonLdExpression",
            "iri": "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0",
            "expressionValue": { "context": {} }
          }
        }
        """;

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE,
            HttpMethod.POST,
            new HttpEntity<>(missingSpecId, jsonHeaders(FunctionalTestJwtSupport.devopsToken())),
            String.class);

    // Framework 7 renamed this enum constant (UNPROCESSABLE_ENTITY -> UNPROCESSABLE_CONTENT);
    // the wire status code (422) and response body are unchanged.
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
  }

  @Test
  void createAndSubmitIntentSucceedsAgainstWireMockStubbedIdMs() throws Exception {
    WIRE_MOCK.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/" + SPEC_ID))
            .willReturn(
                okJson(
                    "{\"id\":\""
                        + SPEC_ID
                        + "\",\"version\":\"1.20\",\"lifecycleStatus\":\"ACTIVE\","
                        + "\"expressionSpecification\":{\"iri\":\""
                        + EXPRESSION_IRI
                        + "\"}}")));

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE,
            HttpMethod.POST,
            new HttpEntity<>(
                ADMISSION_REQUEST, jsonHeaders(FunctionalTestJwtSupport.devopsToken())),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    JsonNode body = objectMapper.readTree(response.getBody());
    assertThat(body.path("lifecycleStatus").asText()).isEqualTo("Acknowledged");
  }

  /** IC-AC-006 / ADR-003: two identical POST /intent requests over HTTP are both admitted. */
  @Test
  void twoIdenticalAdmissionPostsCreateTwoSeparateIntentsOverHttp() throws Exception {
    WIRE_MOCK.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/" + SPEC_ID))
            .willReturn(
                okJson(
                    "{\"id\":\""
                        + SPEC_ID
                        + "\",\"version\":\"1.20\",\"lifecycleStatus\":\"ACTIVE\","
                        + "\"expressionSpecification\":{\"iri\":\""
                        + EXPRESSION_IRI
                        + "\"}}")));
    long before = intentRepository.count();

    ResponseEntity<String> first = postAdmission();
    ResponseEntity<String> second = postAdmission();

    assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String firstId = objectMapper.readTree(first.getBody()).path("id").asText();
    String secondId = objectMapper.readTree(second.getBody()).path("id").asText();
    assertThat(secondId).isNotBlank().isNotEqualTo(firstId);
    assertThat(second.getHeaders().getLocation()).isNotEqualTo(first.getHeaders().getLocation());
    assertThat(intentRepository.findById(firstId)).isPresent();
    assertThat(intentRepository.findById(secondId)).isPresent();
    assertThat(intentRepository.count()).isEqualTo(before + 2);
  }

  private ResponseEntity<String> postAdmission() {
    return restTemplate.exchange(
        INTENT_BASE,
        HttpMethod.POST,
        new HttpEntity<>(ADMISSION_REQUEST, jsonHeaders(FunctionalTestJwtSupport.devopsToken())),
        String.class);
  }

  @Test
  void createAndSubmitIntentIncrementsAdmissionCounter() {
    // CR-011: ic_ms/ic_ms_specification.md:2356 requires tracking admission outcomes; today no
    // MeterRegistry counter is incremented anywhere on the POST /intent submit=true admission path.
    WIRE_MOCK.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/" + SPEC_ID))
            .willReturn(
                okJson(
                    "{\"id\":\""
                        + SPEC_ID
                        + "\",\"version\":\"1.20\",\"lifecycleStatus\":\"ACTIVE\","
                        + "\"expressionSpecification\":{\"iri\":\""
                        + EXPRESSION_IRI
                        + "\"}}")));

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE,
            HttpMethod.POST,
            new HttpEntity<>(
                ADMISSION_REQUEST, jsonHeaders(FunctionalTestJwtSupport.devopsToken())),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    Counter admissionCounter = meterRegistry.find("ic_ms_admission_count").counter();
    assertThat(admissionCounter).isNotNull();
    assertThat(admissionCounter.count()).isGreaterThanOrEqualTo(1.0);
  }

  @Test
  void submissionLooksUpTheSpecificationWithNoCache() {
    // OpenSpec cache-refresh-at-lifecycle 2.2 (RED): admission must read the specification from
    // ID MS's source of truth, so the lookup carries Cache-Control: no-cache (ADR-019).
    WIRE_MOCK.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/" + SPEC_ID))
            .willReturn(
                okJson(
                    "{\"id\":\""
                        + SPEC_ID
                        + "\",\"version\":\"1.20\",\"lifecycleStatus\":\"ACTIVE\","
                        + "\"expressionSpecification\":{\"iri\":\""
                        + EXPRESSION_IRI
                        + "\"}}")));

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE,
            HttpMethod.POST,
            new HttpEntity<>(
                ADMISSION_REQUEST, jsonHeaders(FunctionalTestJwtSupport.devopsToken())),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    WIRE_MOCK.verify(
        getRequestedFor(urlPathEqualTo("/intentManagement/v5/intentSpecification/" + SPEC_ID))
            .withHeader("Cache-Control", equalTo("no-cache")));
  }

  // --- 2.2 Retrieve by id and list ---

  @Test
  void retrieveIntentAfterCreateSucceeds() throws Exception {
    String id = createDraftAndReturnId();

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE + "/" + id,
            HttpMethod.GET,
            new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.devopsToken())),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(objectMapper.readTree(response.getBody()).path("id").asText()).isEqualTo(id);
  }

  @Test
  void retrieveIntentTwiceIncrementsCacheMissThenCacheHitCounters() throws Exception {
    // CR-011: ic_ms/ic_ms_specification.md:2358 requires tracking cache hit rate for GET
    // projections; today GetResponseCache/IntentQueryService record no hit/miss metric.
    String id = createDraftAndReturnId();

    ResponseEntity<String> firstResponse =
        restTemplate.exchange(
            INTENT_BASE + "/" + id,
            HttpMethod.GET,
            new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.devopsToken())),
            String.class);
    assertThat(firstResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

    ResponseEntity<String> secondResponse =
        restTemplate.exchange(
            INTENT_BASE + "/" + id,
            HttpMethod.GET,
            new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.devopsToken())),
            String.class);
    assertThat(secondResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

    Counter cacheMissCounter = meterRegistry.find("ic_ms_cache_miss_count").counter();
    Counter cacheHitCounter = meterRegistry.find("ic_ms_cache_hit_count").counter();
    assertThat(cacheMissCounter).isNotNull();
    assertThat(cacheMissCounter.count()).isGreaterThanOrEqualTo(1.0);
    assertThat(cacheHitCounter).isNotNull();
    assertThat(cacheHitCounter.count()).isGreaterThanOrEqualTo(1.0);
  }

  @Test
  void listIntentsSucceeds() {
    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE,
            HttpMethod.GET,
            new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.busopsToken())),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
  }

  /** IC-AC-017: an unknown lifecycleStatus is a 400 with no Retry-After, not a 503 outage. */
  @Test
  void listIntentsWithAnUnknownLifecycleStatusIsABadRequest() throws Exception {
    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE + "?lifecycleStatus=NOT-A-STATUS",
            HttpMethod.GET,
            new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.busopsToken())),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
    assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    JsonNode body = objectMapper.readTree(response.getBody());
    assertThat(body.path("code").asText()).isEqualTo("BAD_REQUEST");
    assertThat(body.path("reason").asText()).isEqualTo("BAD_REQUEST");
    assertThat(body.path("message").asText())
        .isEqualTo("Unsupported lifecycleStatus filter: NOT-A-STATUS");
    assertThat(body.path("status").asInt()).isEqualTo(400);
  }

  /**
   * IC-AC-018: a non-numeric offset/limit (including a value too large for an integer) is a 400
   * BAD_REQUEST with no Retry-After, never a 500.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "offset=abc",
        "limit=abc",
        "limit=ten",
        "offset=1.5",
        "limit=99999999999",
        "offset=99999999999"
      })
  void listIntentsWithANonNumericPaginationParameterIsABadRequest(String query) throws Exception {
    ResponseEntity<String> response = listWithQuery(query);

    assertThat(response.getStatusCode()).as(query).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
    assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    JsonNode body = objectMapper.readTree(response.getBody());
    assertThat(body.path("code").asText()).isEqualTo("BAD_REQUEST");
    assertThat(body.path("reason").asText()).isEqualTo("BAD_REQUEST");
    assertThat(body.path("status").asInt()).isEqualTo(400);
  }

  /** IC-AC-018: a negative offset or a limit below 1 is a 422 with the governed reason. */
  @Test
  void listIntentsWithAnOutOfRangePaginationParameterIsUnprocessable() throws Exception {
    ResponseEntity<String> negativeOffset = listWithQuery("offset=-1");
    ResponseEntity<String> zeroLimit = listWithQuery("limit=0");

    assertThat(negativeOffset.getStatusCode().value()).isEqualTo(422);
    JsonNode offsetBody = objectMapper.readTree(negativeOffset.getBody());
    assertThat(offsetBody.path("code").asText()).isEqualTo("VALIDATION_FAILED");
    assertThat(offsetBody.path("reason").asText()).isEqualTo("OFFSET_INVALID");
    assertThat(zeroLimit.getStatusCode().value()).isEqualTo(422);
    JsonNode limitBody = objectMapper.readTree(zeroLimit.getBody());
    assertThat(limitBody.path("code").asText()).isEqualTo("VALIDATION_FAILED");
    assertThat(limitBody.path("reason").asText()).isEqualTo("LIMIT_INVALID");
  }

  /** IC-AC-018: in-window, empty and boundary offset + limit values answer 200. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "offset=0&limit=20",
        "offset=",
        "offset=0&limit=5000",
        "offset=4999&limit=1",
        "offset=4001&limit=999"
      })
  void listIntentsWithAValidPaginationParameterSucceeds(String query) {
    ResponseEntity<String> response = listWithQuery(query);

    assertThat(response.getStatusCode()).as(query).isEqualTo(HttpStatus.OK);
  }

  /**
   * IC-AC-018: offset + limit above 5000 is rejected, never clamped, including a large but valid
   * integer on its own (no overflow, no 500).
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "limit=5001",
        "offset=1&limit=5000",
        "offset=5001&limit=1",
        "offset=1&limit=2147483647",
        "limit=2147483647",
        "offset=2147483647&limit=2147483647"
      })
  void listIntentsWithAnOverCapWindowIsUnprocessable(String query) throws Exception {
    ResponseEntity<String> response = listWithQuery(query);

    assertThat(response.getStatusCode().value()).as(query).isEqualTo(422);
    assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
    assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    JsonNode body = objectMapper.readTree(response.getBody());
    assertThat(body.path("code").asText()).isEqualTo("VALIDATION_FAILED");
    assertThat(body.path("reason").asText()).isEqualTo("WINDOW_INVALID");
    assertThat(body.path("message").asText())
        .isEqualTo("offset + limit must not exceed 5000 combined");
    assertThat(body.path("status").asInt()).isEqualTo(422);
  }

  /** IC-AC-018: check order is non-numeric, offset, limit, then window. */
  @Test
  void listIntentsChecksTheWindowAfterTheOffsetAndNumericChecks() throws Exception {
    ResponseEntity<String> negativeOffset = listWithQuery("offset=-1&limit=5001");
    ResponseEntity<String> zeroLimit = listWithQuery("offset=5001&limit=0");
    ResponseEntity<String> nonNumeric = listWithQuery("offset=abc&limit=5001");

    assertThat(negativeOffset.getStatusCode().value()).isEqualTo(422);
    assertThat(objectMapper.readTree(negativeOffset.getBody()).path("reason").asText())
        .isEqualTo("OFFSET_INVALID");
    assertThat(zeroLimit.getStatusCode().value()).isEqualTo(422);
    assertThat(objectMapper.readTree(zeroLimit.getBody()).path("reason").asText())
        .isEqualTo("LIMIT_INVALID");
    assertThat(nonNumeric.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
  }

  /**
   * IC-AC-019: X-Total-Count is the total number of matching records for aligned, full non-aligned
   * and partial non-aligned windows alike.
   */
  @Test
  void listIntentsReportsTheRealTotalCountForEveryWindowShape() throws Exception {
    for (int i = 0; i < 3; i++) {
      createDraftAndReturnId();
    }
    ResponseEntity<String> everything = listWithQuery("offset=0&limit=5000");
    int total = Integer.parseInt(everything.getHeaders().getFirst("X-Total-Count"));
    assertThat(total).isGreaterThanOrEqualTo(3);

    ResponseEntity<String> aligned = listWithQuery("offset=0&limit=2");
    ResponseEntity<String> fullNonAligned = listWithQuery("offset=1&limit=2");
    int partialOffset = total - 2;
    ResponseEntity<String> partial =
        listWithQuery("offset=" + partialOffset + "&limit=" + (total + 3));

    assertThat(aligned.getHeaders().getFirst("X-Total-Count")).isEqualTo(String.valueOf(total));
    assertThat(fullNonAligned.getHeaders().getFirst("X-Total-Count"))
        .isEqualTo(String.valueOf(total));
    assertThat(objectMapper.readTree(partial.getBody()).size()).isEqualTo(2);
    assertThat(partial.getHeaders().getFirst("X-Total-Count")).isEqualTo(String.valueOf(total));

    ResponseEntity<String> partialAgain =
        listWithQuery("offset=" + partialOffset + "&limit=" + (total + 3));
    assertThat(partialAgain.getHeaders().getFirst("X-Total-Count"))
        .isEqualTo(String.valueOf(total));
  }

  private ResponseEntity<String> listWithQuery(String query) {
    return restTemplate.exchange(
        INTENT_BASE + "?" + query,
        HttpMethod.GET,
        new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.busopsToken())),
        String.class);
  }

  @Test
  void retrieveAndListAreRejectedForCallerWithoutGovernanceRole() {
    ResponseEntity<String> getResponse =
        restTemplate.exchange(
            INTENT_BASE + "/INT-WHATEVER",
            HttpMethod.GET,
            new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.noGovernanceRoleToken())),
            String.class);
    assertThat(getResponse.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

    ResponseEntity<String> listResponse =
        restTemplate.exchange(
            INTENT_BASE,
            HttpMethod.GET,
            new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.noGovernanceRoleToken())),
            String.class);
    assertThat(listResponse.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void retrieveIntentReturnsNotFoundForUnknownId() {
    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE + "/INT-DOES-NOT-EXIST",
            HttpMethod.GET,
            new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.devopsToken())),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  // --- 2.3 Update (PUT/PATCH) ---

  @Test
  void updateIntentSucceedsWithCorrectIfMatch() throws Exception {
    String id = createDraftAndReturnId();
    String etag = intentRepository.findById(id).orElseThrow().getEtag();
    HttpHeaders headers = jsonHeaders(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, etag);

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE + "/" + id,
            HttpMethod.PUT,
            new HttpEntity<>(DRAFT_REQUEST, headers),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
  }

  @Test
  void updateIntentIsRejectedForCallerWithoutGovernanceRole() throws Exception {
    String id = createDraftAndReturnId();
    String etag = intentRepository.findById(id).orElseThrow().getEtag();
    HttpHeaders headers = jsonHeaders(FunctionalTestJwtSupport.noGovernanceRoleToken());
    headers.set(HttpHeaders.IF_MATCH, etag);

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE + "/" + id,
            HttpMethod.PUT,
            new HttpEntity<>(DRAFT_REQUEST, headers),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void updateIntentWithoutIfMatchIsRejected() throws Exception {
    String id = createDraftAndReturnId();

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE + "/" + id,
            HttpMethod.PUT,
            new HttpEntity<>(DRAFT_REQUEST, jsonHeaders(FunctionalTestJwtSupport.devopsToken())),
            String.class);

    assertThat(response.getStatusCode().value()).isEqualTo(428);
  }

  @Test
  void updateIntentWithStaleIfMatchIsRejected() throws Exception {
    String id = createDraftAndReturnId();
    HttpHeaders headers = jsonHeaders(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, "intent-" + id + "-v99");

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE + "/" + id,
            HttpMethod.PUT,
            new HttpEntity<>(DRAFT_REQUEST, headers),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
  }

  private HttpHeaders patchHeaders(String token) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.valueOf("application/merge-patch+json"));
    headers.setAccept(java.util.List.of(MediaType.APPLICATION_JSON));
    if (token != null) {
      headers.setBearerAuth(token);
    }
    return headers;
  }

  @Test
  void patchIntentSucceedsWithCorrectIfMatch() throws Exception {
    String id = createDraftAndReturnId();
    String etag = intentRepository.findById(id).orElseThrow().getEtag();
    HttpHeaders headers = patchHeaders(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, etag);

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE + "/" + id,
            HttpMethod.PATCH,
            new HttpEntity<>("{\"name\":\"Patched name\"}", headers),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(objectMapper.readTree(response.getBody()).path("name").asText())
        .isEqualTo("Patched name");
  }

  @Test
  void patchIntentIsRejectedForCallerWithoutGovernanceRole() throws Exception {
    String id = createDraftAndReturnId();
    String etag = intentRepository.findById(id).orElseThrow().getEtag();
    HttpHeaders headers = patchHeaders(FunctionalTestJwtSupport.noGovernanceRoleToken());
    headers.set(HttpHeaders.IF_MATCH, etag);

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE + "/" + id,
            HttpMethod.PATCH,
            new HttpEntity<>("{\"name\":\"Patched name\"}", headers),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void patchIntentWithoutIfMatchIsRejected() throws Exception {
    String id = createDraftAndReturnId();

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE + "/" + id,
            HttpMethod.PATCH,
            new HttpEntity<>(
                "{\"name\":\"Patched name\"}",
                patchHeaders(FunctionalTestJwtSupport.devopsToken())),
            String.class);

    assertThat(response.getStatusCode().value()).isEqualTo(428);
  }

  @Test
  void patchIntentWithStaleIfMatchIsRejected() throws Exception {
    String id = createDraftAndReturnId();
    HttpHeaders headers = patchHeaders(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, "intent-" + id + "-v99");

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE + "/" + id,
            HttpMethod.PATCH,
            new HttpEntity<>("{\"name\":\"Patched name\"}", headers),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
  }

  // --- 2.4 Termination (DELETE by id) ---

  @Test
  void devopsCanTerminateAnIntentWithCorrectIfMatch() throws Exception {
    String id = createDraftAndReturnId();
    String etag = intentRepository.findById(id).orElseThrow().getEtag();
    HttpHeaders headers = jsonHeaders(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, etag);

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE + "/" + id, HttpMethod.DELETE, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    assertThat(objectMapper.readTree(response.getBody()).path("lifecycleStatus").asText())
        .isEqualTo("Terminated");
  }

  @Test
  void busopsCannotTerminateAnIntent() throws Exception {
    String id = createDraftAndReturnId();
    String etag = intentRepository.findById(id).orElseThrow().getEtag();
    HttpHeaders headers = jsonHeaders(FunctionalTestJwtSupport.busopsToken());
    headers.set(HttpHeaders.IF_MATCH, etag);

    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE + "/" + id, HttpMethod.DELETE, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }
}

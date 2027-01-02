package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * ID-AC-101 (unknown route, method and media type) and ID-AC-123 (no custom activation route) over
 * real HTTP. Each refusal holds all six members of the common error body of specification section
 * 4, in the listed types, with the governed headers; a {@code 405}, {@code 406} and {@code 415}
 * have a {@code reason} equal to the {@code code}, and the {@code 404} of an unknown route has the
 * reason {@code ROUTE_NOT_FOUND}. Nothing is changed by a refusal.
 */
class RouteErrorBodiesFunctionalTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";
  private static final String SIX_MEMBERS =
      "[@type, code, message, reason, referenceError, status]";

  private HttpHeaders devops() {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    return headers;
  }

  private ResponseEntity<String> send(
      HttpMethod method, String path, HttpHeaders headers, String body) {
    return restTemplate.exchange(url(path), method, new HttpEntity<>(body, headers), String.class);
  }

  /** All six members, their types, the derived address and the governed headers. */
  private void assertCommonErrorBody(
      ResponseEntity<String> response, int status, String code, String reason) {
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(status);
    JsonNode body = readTree(response.getBody());
    List<String> names = new ArrayList<>();
    body.fieldNames().forEachRemaining(names::add);
    assertThat(names.stream().sorted().toList().toString()).isEqualTo(SIX_MEMBERS);
    assertThat(body.path("code").asText()).isEqualTo(code);
    assertThat(body.path("reason").asText()).isEqualTo(reason);
    assertThat(body.path("message").isTextual()).isTrue();
    assertThat(body.path("message").asText()).isNotBlank();
    assertThat(body.path("status").isInt()).as("status is an integer").isTrue();
    assertThat(body.path("status").asInt()).isEqualTo(status);
    assertThat(body.path("referenceError").isTextual()).isTrue();
    assertThat(body.path("referenceError").asText())
        .isEqualTo("https://ime.example.com.au/errors/" + code);
    assertThat(body.path("@type").asText()).isEqualTo("Error");
    HttpHeaders headers = response.getHeaders();
    assertThat(headers.getContentType()).isNotNull();
    assertThat(headers.getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
    assertThat(headers.getFirst(HttpHeaders.CONTENT_LANGUAGE)).isEqualTo("en-AU");
    assertThat(headers.getFirst("X-Platform-Extension")).isEqualTo("true");
    assertThat(headers.getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
    assertThat(headers.getFirst("X-Correlation-Id")).isNotBlank();
  }

  static Stream<Arguments> unknownRoutes() {
    return Stream.of(
        Arguments.of(HttpMethod.GET, "/intentManagement/v5/totally-unknown-path"),
        Arguments.of(HttpMethod.POST, "/intentManagement/v5/totally-unknown-path"),
        Arguments.of(HttpMethod.GET, "/unknown-root"),
        Arguments.of(HttpMethod.GET, BASE + "/draft/some-draft/unknown-child"),
        Arguments.of(HttpMethod.DELETE, BASE + "/ispec-x/unknown-child/deeper"));
  }

  @ParameterizedTest(name = "{0} {1} is 404 ROUTE_NOT_FOUND with the six-member body")
  @MethodSource("unknownRoutes")
  void anUnknownRouteIs404WithTheReasonRouteNotFound(HttpMethod method, String path) {
    ResponseEntity<String> response = send(method, path, devops(), null);

    assertCommonErrorBody(response, 404, "RESOURCE_NOT_FOUND", "ROUTE_NOT_FOUND");
  }

  static Stream<Arguments> unsupportedMethods() {
    return Stream.of(
        Arguments.of(HttpMethod.PUT, BASE),
        Arguments.of(HttpMethod.PATCH, BASE),
        Arguments.of(HttpMethod.DELETE, BASE),
        Arguments.of(HttpMethod.POST, BASE + "/draft/some-draft"),
        Arguments.of(HttpMethod.POST, BASE + "/ispec-some-id"));
  }

  @ParameterizedTest(name = "{0} {1} is 405 METHOD_NOT_ALLOWED with the six-member body")
  @MethodSource("unsupportedMethods")
  void aMethodTheRouteDoesNotSupportIs405(HttpMethod method, String path) {
    HttpHeaders headers = devops();
    headers.setContentType(MediaType.APPLICATION_JSON);

    ResponseEntity<String> response = send(method, path, headers, "{}");

    assertCommonErrorBody(response, 405, "METHOD_NOT_ALLOWED", "METHOD_NOT_ALLOWED");
  }

  @ParameterizedTest(name = "Accept [{0}] on a list is 406 NOT_ACCEPTABLE with the six-member body")
  @ValueSource(strings = {"application/xml", "text/plain", "image/png"})
  void anAcceptHeaderThatCannotBeMetIs406(String accept) {
    HttpHeaders headers = devops();
    headers.set(HttpHeaders.ACCEPT, accept);

    ResponseEntity<String> response = send(HttpMethod.GET, BASE, headers, null);

    assertCommonErrorBody(response, 406, "NOT_ACCEPTABLE", "NOT_ACCEPTABLE");
  }

  @Test
  void aPatchSentAsApplicationJsonIs415AndChangesNothing() {
    String key = "re-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), key);
    String before = rowState(draft.draftId());
    HttpHeaders headers = devops();
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.set(HttpHeaders.IF_MATCH, draft.etag());

    ResponseEntity<String> response =
        send(HttpMethod.PATCH, BASE + "/draft/" + draft.draftId(), headers, "{\"name\": \"x\"}");

    assertCommonErrorBody(response, 415, "UNSUPPORTED_MEDIA_TYPE", "UNSUPPORTED_MEDIA_TYPE");
    assertThat(rowState(draft.draftId())).isEqualTo(before);
  }

  @ParameterizedTest(name = "a create sent as {0} is 415 UNSUPPORTED_MEDIA_TYPE")
  @ValueSource(strings = {"text/plain", "application/xml", "application/merge-patch+json"})
  void aCreateWithAnotherContentTypeIs415(String contentType) {
    HttpHeaders headers = devops();
    headers.setContentType(MediaType.parseMediaType(contentType));

    ResponseEntity<String> response =
        send(HttpMethod.POST, BASE, headers, "{\"specKey\": \"k\", \"name\": \"n\"}");

    assertCommonErrorBody(response, 415, "UNSUPPORTED_MEDIA_TYPE", "UNSUPPORTED_MEDIA_TYPE");
  }

  /** The matched routes still answer as they should, so the refusals above are not blanket. */
  @Test
  void theSameRoutesAnswerOnTheSupportedMethodAndMediaType() {
    ResponseEntity<String> list = send(HttpMethod.GET, BASE, devops(), null);
    assertThat(list.getStatusCode().value()).isEqualTo(200);
    HttpHeaders json = devops();
    json.setContentType(MediaType.APPLICATION_JSON);
    ResponseEntity<String> create =
        send(
            HttpMethod.POST,
            BASE,
            json,
            "{\"specKey\": \"re-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                + "\", \"name\": \"n\"}");
    assertThat(create.getStatusCode().value()).as(create.getBody()).isEqualTo(201);
  }

  // --- ID-AC-123: no custom activation route -------------------------------------------------

  @ParameterizedTest(
      name = "POST activate on a {0} record is 404 ROUTE_NOT_FOUND and changes nothing")
  @ValueSource(strings = {"DRAFT", "ACTIVE"})
  void thereIsNoActivateRoute(String state) {
    String key = "re-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    String token = FunctionalTestJwtSupport.devopsToken();
    CreatedDraft draft = createDraft(token, key);
    String specId = draft.specId();
    String etag = draft.etag();
    if ("ACTIVE".equals(state)) {
      etag = activateDraft(token, draft.draftId(), draft.etag(), key).etag();
    }
    String before = rowState(draft.draftId());
    HttpHeaders headers = devops();
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.set(HttpHeaders.IF_MATCH, etag);

    ResponseEntity<String> response =
        send(
            HttpMethod.POST,
            BASE + "/" + specId + "/activate",
            headers,
            "{\"lifecycleStatus\": \"ACTIVE\"}");

    assertCommonErrorBody(response, 404, "RESOURCE_NOT_FOUND", "ROUTE_NOT_FOUND");
    assertThat(rowState(draft.draftId())).as("nothing is changed").isEqualTo(before);
    assertThat(
            naasFixtureJdbc.queryForObject(
                "select count(*) from id_ms_audit where operation like '%ACTIVAT%'"
                    + " and resource_id = ? and result = 'SUCCESS'",
                Long.class,
                // The activation record holds the draftId of the draft route (ID-AC-122 (f)).
                draft.draftId()))
        .isEqualTo("ACTIVE".equals(state) ? 1L : 0L);
  }

  @Test
  void theActivateRouteOfTheDraftPathIsAlsoNotARoute() {
    String key = "re-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), key);
    HttpHeaders headers = devops();
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.set(HttpHeaders.IF_MATCH, draft.etag());
    String before = rowState(draft.draftId());

    ResponseEntity<String> response =
        send(HttpMethod.POST, BASE + "/draft/" + draft.draftId() + "/activate", headers, "{}");

    assertCommonErrorBody(response, 404, "RESOURCE_NOT_FOUND", "ROUTE_NOT_FOUND");
    assertThat(rowState(draft.draftId())).as("nothing is changed").isEqualTo(before);
    assertThat(
            naasFixtureJdbc.queryForObject(
                "select count(*) from id_ms_audit where operation like '%ACTIVAT%'"
                    + " and resource_id in (?, ?)",
                Long.class, draft.draftId(), draft.specId()))
        .as("no activation audit record")
        .isZero();
  }

  private String rowState(String draftId) {
    return naasFixtureJdbc.queryForObject(
        "select lifecycle_status || '|' || etag || '|' || resource_body"
            + " from intent_specification where draft_id = ?",
        String.class,
        draftId);
  }
}

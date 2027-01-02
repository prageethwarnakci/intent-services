package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * What the request parser does with a body. ID-AC-103: an unpaired surrogate in an attribute name
 * is {@code 422 VALIDATION_FAILED}, as one in a value is, although the JSON parser is the first to
 * see it. ID-AC-002 (b) and ID-AC-113: content after a complete JSON value is unparseable input,
 * {@code 400 BAD_REQUEST} before the {@code If-Match} checks and before the {@code 409}. Bodies are
 * sent as text, so the client does not parse them and lose what the test sends.
 *
 * <p>This class also guards the wording of the Jackson parse message that the handler relies on to
 * recognise a lone surrogate in an attribute name: a parser upgrade that rewords it fails these
 * tests at once.
 */
class RequestBodyParseRulesFunctionalTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";
  private static final MediaType MERGE_PATCH = MediaType.valueOf("application/merge-patch+json");

  private record Fixture(String key, String draftId, String specId, String etag) {}

  private static String newKey() {
    return "pr-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  private Fixture draft() {
    String key = newKey();
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), key);
    return new Fixture(key, draft.draftId(), draft.specId(), etagInRow(draft.draftId()));
  }

  private Fixture active() {
    String key = newKey();
    String token = FunctionalTestJwtSupport.devopsToken();
    CreatedDraft draft = createDraft(token, key);
    ActivatedSpecification active = activateDraft(token, draft.draftId(), draft.etag(), key);
    return new Fixture(key, draft.draftId(), active.specId(), etagInRow(draft.draftId()));
  }

  private Fixture retired() {
    Fixture active = active();
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(BASE + "/" + active.specId()),
            HttpMethod.DELETE,
            withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), active.etag()),
            String.class);
    assertThat(response.getStatusCode().value()).isEqualTo(204);
    return new Fixture(
        active.key(), active.draftId(), active.specId(), etagInRow(active.draftId()));
  }

  private String etagInRow(String draftId) {
    return naasFixtureJdbc.queryForObject(
        "select etag from intent_specification where draft_id = ?", String.class, draftId);
  }

  private String rowState(String draftId) {
    return naasFixtureJdbc.queryForObject(
        "select lifecycle_status || '|' || etag || '|' || resource_body"
            + " from intent_specification where draft_id = ?",
        String.class,
        draftId);
  }

  private int storedRows(String specKey) {
    return naasFixtureJdbc.queryForObject(
        "select count(*) from intent_specification where spec_key = ?", Integer.class, specKey);
  }

  private ResponseEntity<String> create(String body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.setContentType(MediaType.APPLICATION_JSON);
    return restTemplate.exchange(
        url(BASE), HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
  }

  private ResponseEntity<String> edit(HttpMethod method, Fixture fixture, String body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.setContentType(method == HttpMethod.PATCH ? MERGE_PATCH : MediaType.APPLICATION_JSON);
    headers.set(HttpHeaders.IF_MATCH, fixture.etag());
    return restTemplate.exchange(
        url(BASE + "/draft/" + fixture.draftId()),
        method,
        new HttpEntity<>(body, headers),
        String.class);
  }

  /** A body an edit of the method accepts: a PATCH may not carry the specKey. */
  private static String editBody(HttpMethod method, Fixture fixture, String extraMember) {
    return "{"
        + (method == HttpMethod.PUT ? "\"specKey\": \"" + fixture.key() + "\", " : "")
        + "\"name\": \"N\""
        + extraMember
        + "}";
  }

  private static String createBody(String key, String extraMember) {
    return "{\"specKey\": \""
        + key
        + "\", \"naasId\": \""
        + UUID.randomUUID()
        + "\", \"version\": \"v1.0.0\", \"name\": \"N\""
        + extraMember
        + "}";
  }

  // --- ID-AC-103: an unpaired surrogate in an attribute name -----------------------------------

  @ParameterizedTest(name = "a create with {0} in an attribute name is 422 and nothing is stored")
  @ValueSource(strings = {"\\ud800", "a\\udc00b", "\\ud83d"})
  void aLoneSurrogateInAnAttributeNameOfACreateIsUnprocessable(String name) {
    String key = newKey();

    ResponseEntity<String> response =
        create(createBody(key, ", \"constraint\": {\"n" + name + "\": 1}"));

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(422);
    assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("VALIDATION_FAILED");
    assertThat(readTree(response.getBody()).path("reason").asText()).isEqualTo("VALIDATION_FAILED");
    assertThat(storedRows(key)).isZero();
  }

  @ParameterizedTest(name = "an edit that carries {0} in an attribute name is 422 on a DRAFT")
  @ValueSource(strings = {"\\ud800", "a\\udc00b"})
  void aLoneSurrogateInAnAttributeNameOfAnEditIsUnprocessable(String name) {
    for (HttpMethod method : new HttpMethod[] {HttpMethod.PUT, HttpMethod.PATCH}) {
      Fixture fixture = draft();
      String before = rowState(fixture.draftId());

      ResponseEntity<String> response =
          edit(method, fixture, editBody(method, fixture, ", \"x\": {\"n" + name + "\": 1}"));

      assertThat(response.getStatusCode().value()).as(method + response.getBody()).isEqualTo(422);
      assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("VALIDATION_FAILED");
      assertThat(rowState(fixture.draftId())).isEqualTo(before);
    }
  }

  @Test
  void otherMalformedJsonIsStillBadRequest() {
    String key = newKey();

    ResponseEntity<String> response = create("{\"specKey\": \"" + key + "\", \"name\": ");
    ResponseEntity<String> badEscape = create("{\"specKey\": \"" + key + "\", \"a\\uzzzz\": 1}");

    assertThat(response.getStatusCode().value()).isEqualTo(400);
    assertThat(badEscape.getStatusCode().value()).isEqualTo(400);
    assertThat(readTree(badEscape.getBody()).path("code").asText()).isEqualTo("BAD_REQUEST");
    assertThat(storedRows(key)).isZero();
  }

  // --- ID-AC-002 (b): content after a complete JSON value ---------------------------------------

  @ParameterizedTest(name = "a create body with [{0}] after the value is 400")
  @ValueSource(strings = {" x", " {}", " \"a\"", "{", "}", " 1"})
  void contentAfterTheValueOfACreateIsBadRequest(String trailing) {
    String key = newKey();

    ResponseEntity<String> response = create(createBody(key, "") + trailing);

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(400);
    assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("BAD_REQUEST");
    assertThat(storedRows(key)).isZero();
  }

  @Test
  void aCreateFollowedByOnlyWhiteSpaceIsAccepted() {
    String key = newKey();

    ResponseEntity<String> response = create(createBody(key, "") + " \n\t ");

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
    assertThat(storedRows(key)).isEqualTo(1);
  }

  @ParameterizedTest(name = "{0} with content after the value, on a {1} record, is 400")
  @ValueSource(
      strings = {
        "PUT|DRAFT",
        "PATCH|DRAFT",
        "PUT|ACTIVE",
        "PATCH|ACTIVE",
        "PUT|RETIRED",
        "PATCH|RETIRED"
      })
  void contentAfterTheValueOfAnEditIsBadRequestBeforeTheConflict(String combination) {
    String[] parts = combination.split("\\|");
    HttpMethod method = HttpMethod.valueOf(parts[0]);
    Fixture fixture =
        switch (parts[1]) {
          case "DRAFT" -> draft();
          case "ACTIVE" -> active();
          default -> retired();
        };
    String before = rowState(fixture.draftId());
    String valid = editBody(method, fixture, "");

    ResponseEntity<String> response = edit(method, fixture, valid + " x");

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(400);
    assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("BAD_REQUEST");
    assertThat(rowState(fixture.draftId())).isEqualTo(before);
    // The contrast: without the trailing content the request is parsed, so the 400 above is the
    // parse rule and not a general refusal of the route.
    ResponseEntity<String> parsed = edit(method, fixture, valid);
    assertThat(parsed.getStatusCode().value())
        .as(parsed.getBody())
        .isEqualTo("DRAFT".equals(parts[1]) ? 200 : 409);
  }
}

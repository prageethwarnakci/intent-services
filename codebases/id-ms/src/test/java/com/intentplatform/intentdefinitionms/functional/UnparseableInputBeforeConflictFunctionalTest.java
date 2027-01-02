package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * ID-AC-002 (b) and ID-AC-113: for a {@code PUT} or {@code PATCH} on an ACTIVE or RETIRED record
 * the {@code 409} of ID-AC-018 and ID-AC-098 takes precedence over the body rules, except that
 * input that cannot be parsed (malformed JSON, an empty body) is answered {@code 400 BAD_REQUEST}
 * first, before the {@code If-Match} checks and before the {@code 409}. Every case also sends the
 * same request with a body that parses, which is the {@code 409}, so the test shows that the
 * precedence is the thing under test; the stored row is read back after every refusal.
 */
class UnparseableInputBeforeConflictFunctionalTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";
  private static final MediaType MERGE_PATCH = MediaType.valueOf("application/merge-patch+json");

  private record Fixture(String key, String draftId, String specId, String etag) {}

  private static String newKey() {
    return "ub-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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

  private ResponseEntity<String> send(
      HttpMethod method, Fixture fixture, String ifMatch, String body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.setContentType(method == HttpMethod.PATCH ? MERGE_PATCH : MediaType.APPLICATION_JSON);
    if (ifMatch != null) {
      headers.set(HttpHeaders.IF_MATCH, ifMatch);
    }
    return restTemplate.exchange(
        url(BASE + "/draft/" + fixture.draftId()),
        method,
        new HttpEntity<>(body, headers),
        String.class);
  }

  /**
   * The stored etag, no If-Match and a stale If-Match: the parse failure is answered before all.
   */
  private static Stream<Arguments> unparseableBodies() {
    Stream.Builder<Arguments> cases = Stream.builder();
    for (String state : new String[] {"ACTIVE", "RETIRED"}) {
      for (HttpMethod method : new HttpMethod[] {HttpMethod.PUT, HttpMethod.PATCH}) {
        for (String body : new String[] {"{\"name\": ", "{not json}", ""}) {
          for (String precondition : new String[] {"current", "absent", "stale"}) {
            cases.add(Arguments.of(state, method, body, precondition));
          }
        }
      }
    }
    return cases.build();
  }

  @ParameterizedTest(name = "{1} on a {0} record with body [{2}] and a {3} If-Match is 400")
  @MethodSource("unparseableBodies")
  void unparseableInputIsAnsweredBeforeTheIfMatchChecksAndTheConflict(
      String state, HttpMethod method, String body, String precondition) {
    Fixture fixture = "ACTIVE".equals(state) ? active() : retired();
    String ifMatch =
        switch (precondition) {
          case "current" -> fixture.etag();
          case "stale" -> "\"stale-etag\"";
          default -> null;
        };
    String before = rowState(fixture.draftId());

    ResponseEntity<String> refused = send(method, fixture, ifMatch, body);

    assertThat(refused.getStatusCode().value()).as(refused.getBody()).isEqualTo(400);
    assertThat(readTree(refused.getBody()).path("code").asText()).isEqualTo("BAD_REQUEST");
    assertThat(readTree(refused.getBody()).path("reason").asText()).isEqualTo("BAD_REQUEST");
    assertThat(rowState(fixture.draftId())).isEqualTo(before);

    // The contrast: the same request with a body that parses is the conflict of ID-AC-018, so the
    // 400 above is the precedence of unparseable input and not a general refusal of the route.
    ResponseEntity<String> parsed =
        send(
            method,
            fixture,
            fixture.etag(),
            "{\"specKey\": \"" + fixture.key() + "\", \"name\": \"N\"}");
    assertThat(parsed.getStatusCode().value()).as(parsed.getBody()).isEqualTo(409);
    assertThat(rowState(fixture.draftId())).isEqualTo(before);
  }
}

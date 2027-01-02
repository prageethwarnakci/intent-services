package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Class B checks of the edit routes that already behave as the criteria say: the 409 of an ACTIVE
 * or RETIRED record before any body rule (ID-AC-018, ID-AC-098), a {@code PUT} with another
 * lifecycle status (ID-AC-100), the retire of an id whose DRAFTs were deleted (ID-AC-018), the
 * forms of {@code If-Match} (ID-AC-097) and a malformed {@code relatedParty} in a {@code PATCH}
 * (ID-AC-103). The state and the audit records are read back after every refusal.
 */
class EditPreconditionsFunctionalTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";
  private static final String MERGE_PATCH = "application/merge-patch+json";

  @Autowired private IdMsAuditRepository auditRepository;

  private record Fixture(String key, String draftId, String specId, String etag) {}

  private static String newKey() {
    return "ep-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  private Fixture draft() {
    String key = newKey();
    CreatedDraft created = createDraft(FunctionalTestJwtSupport.devopsToken(), key);
    return new Fixture(key, created.draftId(), created.specId(), created.etag());
  }

  private Fixture active() {
    Fixture draft = draft();
    ActivatedSpecification active =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(), draft.draftId(), draft.etag(), draft.key());
    return new Fixture(draft.key(), draft.draftId(), active.specId(), etagInRow(draft.draftId()));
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

  private String bodyInRow(String draftId) {
    return naasFixtureJdbc.queryForObject(
        "select resource_body from intent_specification where draft_id = ?", String.class, draftId);
  }

  private String statusInRow(String draftId) {
    return naasFixtureJdbc.queryForObject(
        "select lifecycle_status from intent_specification where draft_id = ?",
        String.class,
        draftId);
  }

  private long failureRecords(Fixture fixture) {
    return auditRepository.findAll().stream()
        .filter(
            row ->
                "FAILURE".equals(row.getResult())
                    && (fixture.draftId().equals(row.getResourceId())
                        || fixture.specId().equals(row.getResourceId())))
        .count();
  }

  private ResponseEntity<String> send(
      HttpMethod method, String path, String ifMatch, MediaType type, String body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.setContentType(type);
    if (ifMatch != null) {
      headers.set(HttpHeaders.IF_MATCH, ifMatch);
    }
    return restTemplate.exchange(url(path), method, new HttpEntity<>(body, headers), String.class);
  }

  private void assertAnswer(ResponseEntity<String> response, int status, String code) {
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(status);
    assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo(code);
  }

  /** The answer, the unchanged row and one more failure audit record. */
  private void assertRefusedUnchanged(Fixture fixture, Runnable request) {
    String body = bodyInRow(fixture.draftId());
    String etag = etagInRow(fixture.draftId());
    String state = statusInRow(fixture.draftId());
    long failures = failureRecords(fixture);
    request.run();
    assertThat(bodyInRow(fixture.draftId())).isEqualTo(body);
    assertThat(etagInRow(fixture.draftId())).isEqualTo(etag);
    assertThat(statusInRow(fixture.draftId())).isEqualTo(state);
    assertThat(failureRecords(fixture)).isEqualTo(failures + 1);
  }

  // --- ID-AC-018 and ID-AC-098: the 409 comes before any body rule -----------------------------

  static Stream<Arguments> bodiesBrokenOnADraft() {
    return Stream.of(
        Arguments.of("a server-managed field (400 on a DRAFT)", "\"href\": \"/x\""),
        Arguments.of("a blank name (422 on a DRAFT)", "\"name\": \"  \""),
        Arguments.of("a NaaS attribute (422 on a DRAFT)", "\"naasVersion\": \"1\""),
        Arguments.of("a wrong type (422 on a DRAFT)", "\"isBundle\": \"yes\""));
  }

  @ParameterizedTest(name = "PUT on an ACTIVE record with {0} is 409")
  @MethodSource("bodiesBrokenOnADraft")
  void anActiveRecordAnswersTheConflictBeforeAnyBodyRuleOfAPut(String label, String member) {
    Fixture fixture = active();
    assertThat(label).isNotBlank();

    String state = bodyInRow(fixture.draftId());
    long failures = failureRecords(fixture);
    ResponseEntity<String> response =
        send(
            HttpMethod.PUT,
            BASE + "/draft/" + fixture.draftId(),
            fixture.etag(),
            MediaType.APPLICATION_JSON,
            "{\"specKey\": \"" + fixture.key() + "\", \"name\": \"N\", " + member + "}");

    assertAnswer(response, 409, "RESOURCE_IMMUTABLE");
    assertThat(failureRecords(fixture)).isEqualTo(failures + 1);
    assertThat(bodyInRow(fixture.draftId())).isEqualTo(state);
    assertThat(statusInRow(fixture.draftId())).isEqualTo("ACTIVE");
  }

  @ParameterizedTest(name = "PATCH on a RETIRED record with {0} is 409")
  @MethodSource("bodiesBrokenOnADraft")
  void aRetiredRecordAnswersTheConflictBeforeAnyBodyRuleOfAPatch(String label, String member) {
    Fixture fixture = retired();
    assertThat(label).isNotBlank();

    String state = bodyInRow(fixture.draftId());
    long failures = failureRecords(fixture);
    ResponseEntity<String> response =
        send(
            HttpMethod.PATCH,
            BASE + "/draft/" + fixture.draftId(),
            fixture.etag(),
            MediaType.valueOf(MERGE_PATCH),
            "{" + member + "}");

    assertAnswer(response, 409, "RESOURCE_IMMUTABLE");
    assertThat(failureRecords(fixture)).isEqualTo(failures + 1);
    assertThat(bodyInRow(fixture.draftId())).isEqualTo(state);
    assertThat(statusInRow(fixture.draftId())).isEqualTo("RETIRED");
  }

  @Test
  @DisplayName("ID-AC-018: a PUT activation of a RETIRED record is the 409 activation refusal")
  void aPutActivationOfARetiredRecordIsRefused() {
    Fixture fixture = retired();
    long failures = failureRecords(fixture);

    ResponseEntity<String> response =
        send(
            HttpMethod.PUT,
            BASE + "/draft/" + fixture.draftId(),
            fixture.etag(),
            MediaType.APPLICATION_JSON,
            "{\"specKey\": \"" + fixture.key() + "\", \"lifecycleStatus\": \"ACTIVE\"}");

    assertAnswer(response, 409, "INVALID_LIFECYCLE_TRANSITION");
    assertThat(failureRecords(fixture)).isEqualTo(failures + 1);
    assertThat(readTree(response.getBody()).path("reason").asText())
        .isEqualTo("INTENT_SPECIFICATION_ACTIVATION_NOT_ALLOWED");
    assertThat(statusInRow(fixture.draftId())).isEqualTo("RETIRED");
  }

  @Test
  @DisplayName("ID-AC-018: retire of an id whose every DRAFT was deleted is 404")
  void retireOfAnIdWhoseDraftsWereDeletedIsNotFound() {
    Fixture fixture = draft();
    ResponseEntity<String> deleted =
        restTemplate.exchange(
            url(BASE + "/draft/" + fixture.draftId()),
            HttpMethod.DELETE,
            withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), fixture.etag()),
            String.class);
    assertThat(deleted.getStatusCode().value()).isEqualTo(204);

    ResponseEntity<String> response =
        restTemplate.exchange(
            url(BASE + "/" + fixture.specId()),
            HttpMethod.DELETE,
            withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), "\"anything\""),
            String.class);

    assertAnswer(response, 404, "RESOURCE_NOT_FOUND");
  }

  // --- ID-AC-100: a PUT with another lifecycle status ------------------------------------------

  @Test
  @DisplayName("ID-AC-100: a PUT with RETIRED is 409 and leaves the draft unchanged")
  void aPutWithRetiredIsTheConflict() {
    Fixture fixture = draft();
    String state = bodyInRow(fixture.draftId());

    ResponseEntity<String> response =
        send(
            HttpMethod.PUT,
            BASE + "/draft/" + fixture.draftId(),
            fixture.etag(),
            MediaType.APPLICATION_JSON,
            "{\"specKey\": \""
                + fixture.key()
                + "\", \"name\": \"N\","
                + " \"lifecycleStatus\": \"RETIRED\"}");

    assertAnswer(response, 409, "INVALID_LIFECYCLE_TRANSITION");
    assertThat(bodyInRow(fixture.draftId())).isEqualTo(state);
    assertThat(etagInRow(fixture.draftId())).isEqualTo(fixture.etag().replace("\"", ""));
  }

  @Test
  @DisplayName("ID-AC-100: a PUT with RETIRED and a field fault is still the 409")
  void aPutWithRetiredAndAFieldFaultIsStillTheConflict() {
    Fixture fixture = draft();

    ResponseEntity<String> response =
        send(
            HttpMethod.PUT,
            BASE + "/draft/" + fixture.draftId(),
            fixture.etag(),
            MediaType.APPLICATION_JSON,
            "{\"specKey\": \"" + fixture.key() + "\", \"lifecycleStatus\": \"RETIRED\"}");

    assertAnswer(response, 409, "INVALID_LIFECYCLE_TRANSITION");
    assertThat(etagInRow(fixture.draftId())).isEqualTo(fixture.etag().replace("\"", ""));
  }

  @Test
  @DisplayName("ID-AC-100: a PUT with RETIRED and a NaaS attribute is the 422 first")
  void aPutWithRetiredAndANaasAttributeIsTheUnprocessableFirst() {
    Fixture fixture = draft();

    ResponseEntity<String> response =
        send(
            HttpMethod.PUT,
            BASE + "/draft/" + fixture.draftId(),
            fixture.etag(),
            MediaType.APPLICATION_JSON,
            "{\"specKey\": \""
                + fixture.key()
                + "\", \"name\": \"N\","
                + " \"lifecycleStatus\": \"RETIRED\", \"naasVersion\": \"1\"}");

    assertAnswer(response, 422, "VALIDATION_FAILED");
    assertThat(etagInRow(fixture.draftId())).isEqualTo(fixture.etag().replace("\"", ""));
  }

  // --- ID-AC-097: the forms of If-Match --------------------------------------------------------

  static Stream<Arguments> ifMatchForms() {
    return Stream.of(
        Arguments.of("*", 412, "PRECONDITION_FAILED"),
        Arguments.of("\"a\", \"b\"", 412, "PRECONDITION_FAILED"),
        Arguments.of("W/\"same\"", 412, "PRECONDITION_FAILED"),
        Arguments.of("\"never-the-current-tag\"", 412, "PRECONDITION_FAILED"),
        Arguments.of("", 428, "PRECONDITION_REQUIRED"));
  }

  @ParameterizedTest(name = "If-Match [{0}] is {1} on PUT, PATCH, draft DELETE and retire")
  @MethodSource("ifMatchForms")
  void everyWriteRouteJudgesTheIfMatchAsOneOpaqueValue(String ifMatch, int status, String code) {
    Fixture draft = draft();
    Fixture active = active();

    assertRefusedUnchanged(
        draft,
        () ->
            assertAnswer(
                send(
                    HttpMethod.PUT,
                    BASE + "/draft/" + draft.draftId(),
                    ifMatch,
                    MediaType.APPLICATION_JSON,
                    "{\"specKey\": \"" + draft.key() + "\", \"name\": \"N2\"}"),
                status,
                code));
    assertRefusedUnchanged(
        draft,
        () ->
            assertAnswer(
                send(
                    HttpMethod.PATCH,
                    BASE + "/draft/" + draft.draftId(),
                    ifMatch,
                    MediaType.valueOf(MERGE_PATCH),
                    "{\"name\": \"N3\"}"),
                status,
                code));
    assertRefusedUnchanged(
        draft,
        () ->
            assertAnswer(
                send(
                    HttpMethod.DELETE,
                    BASE + "/draft/" + draft.draftId(),
                    ifMatch,
                    MediaType.APPLICATION_JSON,
                    null),
                status,
                code));
    assertRefusedUnchanged(
        active,
        () ->
            assertAnswer(
                send(
                    HttpMethod.DELETE,
                    BASE + "/" + active.specId(),
                    ifMatch,
                    MediaType.APPLICATION_JSON,
                    null),
                status,
                code));
    assertThat(statusInRow(active.draftId())).isEqualTo("ACTIVE");
  }

  // --- ID-AC-103: a malformed relatedParty in a PATCH ------------------------------------------

  @ParameterizedTest(name = "a PATCH with relatedParty {0} is 422 and changes nothing")
  @ValueSource(
      strings = {
        "\"text\"",
        "[\"text\"]",
        "[{\"partyOrPartyRole\": {\"id\": \"p\"}}]",
        "[{\"role\": \"owner\"}]",
        "[{\"role\": \"owner\", \"partyOrPartyRole\": {\"id\": \" \"}}]"
      })
  void aMalformedRelatedPartyOfAPatchIsRefused(String relatedParty) {
    Fixture fixture = draft();
    String state = bodyInRow(fixture.draftId());

    ResponseEntity<String> response =
        send(
            HttpMethod.PATCH,
            BASE + "/draft/" + fixture.draftId(),
            fixture.etag(),
            MediaType.valueOf(MERGE_PATCH),
            "{\"relatedParty\": " + relatedParty + "}");

    assertAnswer(response, 422, "VALIDATION_FAILED");
    assertThat(bodyInRow(fixture.draftId())).isEqualTo(state);
    assertThat(etagInRow(fixture.draftId())).isEqualTo(fixture.etag().replace("\"", ""));
    JsonNode error = readTree(response.getBody());
    assertThat(error.path("message").asText()).contains("relatedParty");
  }
}

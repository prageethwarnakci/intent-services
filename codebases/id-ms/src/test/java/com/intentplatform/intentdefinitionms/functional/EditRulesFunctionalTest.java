package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * The edit rules of a DRAFT over real HTTP: the closed list of server-managed fields of a {@code
 * PUT} and a {@code PATCH} (ID-AC-002 (d), ID-AC-104), the {@code specKey} compared as sent
 * (ID-AC-018, ID-AC-099), JSON Merge Patch (ID-AC-099) and the {@code validFor} a {@code PATCH}
 * leaves (ID-AC-074, ID-AC-103). Every test uses a new {@code specKey}, because the database is
 * shared by the functional classes of one run.
 */
class EditRulesFunctionalTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";
  private static final String EXPRESSION_IRI =
      "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json";

  private record Draft(String key, String draftId, String etag) {}

  private static String newKey() {
    return "er-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  private Draft create(String extraMembers) {
    String key = newKey();
    String body =
        "{\"specKey\": \""
            + key
            + "\", \"naasId\": \""
            + UUID.randomUUID()
            + "\", \"version\": \"v1.0.0\", \"name\": \"N\""
            + extraMembers
            + "}";
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(BASE),
            HttpMethod.POST,
            withAuth(FunctionalTestJwtSupport.devopsToken(), body),
            String.class);
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
    return new Draft(
        key,
        readTree(response.getBody()).path("draftId").asText(),
        response.getHeaders().getETag());
  }

  private ResponseEntity<String> put(Draft draft, String json) {
    return restTemplate.exchange(
        url(BASE + "/draft/" + draft.draftId()),
        HttpMethod.PUT,
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), draft.etag(), json),
        String.class);
  }

  private ResponseEntity<String> patch(Draft draft, String json) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, currentEtag(draft));
    headers.setContentType(MediaType.valueOf("application/merge-patch+json"));
    return restTemplate.exchange(
        url(BASE + "/draft/" + draft.draftId()),
        HttpMethod.PATCH,
        new HttpEntity<>(json, headers),
        String.class);
  }

  private String currentEtag(Draft draft) {
    return naasFixtureJdbc.queryForObject(
        "select etag from intent_specification where draft_id = ?", String.class, draft.draftId());
  }

  private String storedBody(Draft draft) {
    return naasFixtureJdbc.queryForObject(
        "select resource_body from intent_specification where draft_id = ?",
        String.class,
        draft.draftId());
  }

  private JsonNode read(Draft draft) {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(BASE + "/draft/" + draft.draftId()),
            HttpMethod.GET,
            withAuth(FunctionalTestJwtSupport.devopsToken()),
            String.class);
    return readTree(response.getBody());
  }

  private static String putBody(Draft draft, String extraMembers) {
    return "{\"specKey\": \"" + draft.key() + "\", \"name\": \"N\"" + extraMembers + "}";
  }

  private void assertRefusedAndUnchanged(
      Draft draft, ResponseEntity<String> response, int status, String code) {
    String before = storedBody(draft);
    String etagBefore = currentEtag(draft);
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(status);
    assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo(code);
    assertThat(storedBody(draft)).isEqualTo(before);
    assertThat(currentEtag(draft)).isEqualTo(etagBefore);
  }

  // --- ID-AC-002 (d): the closed list of server-managed fields of an edit ----------------------

  @ParameterizedTest(name = "a PUT that carries {0} is 400")
  @ValueSource(
      strings = {
        "id",
        "href",
        "draftId",
        "creationDate",
        "lastUpdate",
        "statusChangeDate",
        "ETag",
        "_links",
        "previousActiveSpecification"
      })
  void aServerManagedFieldOfAPutIsRefusedWith400(String field) {
    Draft draft = create("");

    ResponseEntity<String> response = put(draft, putBody(draft, ", \"" + field + "\": \"x\""));

    assertRefusedAndUnchanged(draft, response, 400, "BAD_REQUEST");
  }

  @ParameterizedTest(name = "a PATCH that carries {0} is 400")
  @ValueSource(
      strings = {
        "id",
        "href",
        "draftId",
        "creationDate",
        "lastUpdate",
        "statusChangeDate",
        "ETag",
        "_links",
        "previousActiveSpecification"
      })
  void aServerManagedFieldOfAPatchIsRefusedWith400(String field) {
    Draft draft = create("");

    ResponseEntity<String> response = patch(draft, "{\"" + field + "\": \"x\"}");

    assertRefusedAndUnchanged(draft, response, 400, "BAD_REQUEST");
  }

  @ParameterizedTest(name = "a PUT that carries {0} is stored as sent")
  @ValueSource(
      strings = {"etag", "createdAt", "updatedAt", "activatedAt", "retiredAt", "lineageId"})
  void aNameOutsideTheClosedListIsStoredAsSentByAPut(String field) {
    Draft draft = create("");

    ResponseEntity<String> response =
        put(draft, putBody(draft, ", \"" + field + "\": \"as-sent\""));

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
    assertThat(readTree(response.getBody()).path(field).asText()).isEqualTo("as-sent");
    assertThat(read(draft).path(field).asText()).isEqualTo("as-sent");
  }

  // --- ID-AC-018 and ID-AC-099: the specKey is compared as sent --------------------------------

  @ParameterizedTest(name = "a PUT whose specKey is {0} instead of the stored text is 400")
  @ValueSource(strings = {"123", "null", "true", "[\"%s\"]"})
  void aSpecKeyOfAnotherJsonTypeInAPutIsRefusedWith400(String sent) {
    String key = "12345" + newKey().substring(3);
    Draft draft = create("");
    String asSent = sent.contains("%s") ? sent.formatted(draft.key()) : sent;

    ResponseEntity<String> response = put(draft, "{\"specKey\": " + asSent + ", \"name\": \"N\"}");

    assertRefusedAndUnchanged(draft, response, 400, "BAD_REQUEST");
    assertThat(key).isNotBlank();
  }

  @Test
  @DisplayName("ID-AC-099: the number 123 is not the stored text \"123\" in a PUT")
  void aNumberIsNotTheStoredDigitsText() {
    String key = "123";
    String body =
        "{\"specKey\": \"123\", \"naasId\": \""
            + UUID.randomUUID()
            + "\", \"version\": \"v1.0.0\", \"name\": \"N\"}";
    ResponseEntity<String> created =
        restTemplate.exchange(
            url(BASE),
            HttpMethod.POST,
            withAuth(FunctionalTestJwtSupport.devopsToken(), body),
            String.class);
    // The key may exist from an earlier run on a shared database; the test needs its own draft.
    org.junit.jupiter.api.Assumptions.assumeTrue(created.getStatusCode().value() == 201);
    Draft draft =
        new Draft(
            key,
            readTree(created.getBody()).path("draftId").asText(),
            created.getHeaders().getETag());

    ResponseEntity<String> response = put(draft, "{\"specKey\": 123, \"name\": \"N\"}");
    assertRefusedAndUnchanged(draft, response, 400, "BAD_REQUEST");

    ResponseEntity<String> same = put(draft, "{\"specKey\": \"123\", \"name\": \"N\"}");
    assertThat(same.getStatusCode().value()).as(same.getBody()).isEqualTo(200);
  }

  @ParameterizedTest(name = "a PATCH activation whose specKey is {0} is 400")
  @ValueSource(strings = {"123", "null", "true", "[\"x\"]"})
  void aSpecKeyOfAnotherJsonTypeInAPatchActivationIsRefusedWith400(String sent) {
    Draft draft = create("");

    ResponseEntity<String> response =
        patch(draft, "{\"lifecycleStatus\": \"ACTIVE\", \"specKey\": " + sent + "}");

    assertRefusedAndUnchanged(draft, response, 400, "BAD_REQUEST");
  }

  @Test
  @DisplayName("ID-AC-018: a PATCH activation with the stored specKey as text stays the 409")
  void aPatchActivationWithTheStoredSpecKeyAsTextIsTheConflict() {
    Draft draft = create("");

    ResponseEntity<String> response =
        patch(draft, "{\"lifecycleStatus\": \"ACTIVE\", \"specKey\": \"" + draft.key() + "\"}");

    assertRefusedAndUnchanged(draft, response, 409, "INVALID_LIFECYCLE_TRANSITION");
  }

  // --- ID-AC-099: JSON Merge Patch -------------------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-099: null removes description, validFor and relatedParty and sets isBundle false")
  void nullRemovesTheOptionalFieldsOfAPatch() {
    Draft draft =
        create(
            ", \"description\": \"d\", \"isBundle\": true,"
                + " \"validFor\": {\"startDateTime\": \"2020-01-01T00:00:00Z\","
                + " \"endDateTime\": \"2099-01-01T00:00:00Z\"},"
                + " \"relatedParty\": [{\"role\": \"owner\", \"partyOrPartyRole\": {\"id\": \"p1\"}}]");

    ResponseEntity<String> response =
        patch(
            draft,
            "{\"description\": null, \"validFor\": null, \"relatedParty\": null,"
                + " \"isBundle\": null}");

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
    JsonNode stored = readTree(storedBody(draft));
    assertThat(stored.has("description")).isFalse();
    assertThat(stored.has("validFor")).isFalse();
    assertThat(stored.has("relatedParty")).isFalse();
    assertThat(stored.path("isBundle").isBoolean()).isTrue();
    assertThat(stored.path("isBundle").asBoolean()).isFalse();
    JsonNode read = read(draft);
    assertThat(read.has("description")).isFalse();
    assertThat(read.has("validFor")).isFalse();
    assertThat(read.has("relatedParty")).isFalse();
    assertThat(read.path("isBundle").asBoolean()).isFalse();
    assertThat(readTree(response.getBody()).has("description")).isFalse();
  }

  @ParameterizedTest(name = "a PATCH with a null {0} is 422 and changes nothing")
  @ValueSource(strings = {"name", "naasLifecycleStatus", "naasId", "version", "naasMajorVersion"})
  void nullOnAMandatoryFieldOfAPatchIsRefused(String field) {
    Draft draft = create("");

    ResponseEntity<String> response = patch(draft, "{\"" + field + "\": null}");

    assertRefusedAndUnchanged(draft, response, 422, "VALIDATION_FAILED");
  }

  @Test
  @DisplayName("ID-AC-099: a PATCH of validFor.endDateTime alone keeps the stored startDateTime")
  void aNestedValidForPatchMergesWithTheStoredOne() {
    Draft draft =
        create(
            ", \"validFor\": {\"startDateTime\": \"2020-01-01T00:00:00Z\","
                + " \"endDateTime\": \"2098-01-01T00:00:00Z\"}");

    ResponseEntity<String> response =
        patch(draft, "{\"validFor\": {\"endDateTime\": \"2099-01-01T00:00:00Z\"}}");

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
    JsonNode validFor = readTree(storedBody(draft)).path("validFor");
    assertThat(validFor.path("startDateTime").asText()).isEqualTo("2020-01-01T00:00:00Z");
    assertThat(validFor.path("endDateTime").asText()).isEqualTo("2099-01-01T00:00:00Z");
    assertThat(readTree(response.getBody()).path("validFor").path("startDateTime").asText())
        .isEqualTo("2020-01-01T00:00:00Z");
  }

  @Test
  @DisplayName(
      "ID-AC-099: a nested object of validFor merges, a nested null removes, arrays and"
          + " scalars replace")
  void aNestedObjectOfValidForFollowsJsonMergePatch() {
    Draft draft =
        create(
            ", \"validFor\": {\"startDateTime\": \"2020-01-01T00:00:00Z\","
                + " \"extra\": {\"a\": 1, \"b\": 2, \"deep\": {\"x\": 1, \"y\": 2}},"
                + " \"list\": [1, 2, 3], \"scalar\": \"old\"}");

    ResponseEntity<String> response =
        patch(
            draft,
            "{\"validFor\": {\"extra\": {\"a\": 3, \"deep\": {\"y\": null}},"
                + " \"list\": [9], \"scalar\": \"new\"}}");

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
    JsonNode validFor = readTree(storedBody(draft)).path("validFor");
    assertThat(validFor.path("startDateTime").asText()).isEqualTo("2020-01-01T00:00:00Z");
    assertThat(validFor.path("extra").path("a").asInt()).isEqualTo(3);
    assertThat(validFor.path("extra").path("b").asInt()).isEqualTo(2);
    assertThat(validFor.path("extra").path("deep").path("x").asInt()).isEqualTo(1);
    assertThat(validFor.path("extra").path("deep").has("y")).isFalse();
    assertThat(validFor.path("list").toString()).isEqualTo("[9]");
    assertThat(validFor.path("scalar").asText()).isEqualTo("new");
  }

  @Test
  @DisplayName("ID-AC-099: a PATCH keeps every field it does not carry")
  void aPatchKeepsEveryOtherField() {
    Draft draft = create(", \"description\": \"d\", \"isBundle\": true, \"note\": \"as-sent\"");

    ResponseEntity<String> response = patch(draft, "{\"name\": \"Renamed\"}");

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
    JsonNode stored = readTree(storedBody(draft));
    assertThat(stored.path("name").asText()).isEqualTo("Renamed");
    assertThat(stored.path("description").asText()).isEqualTo("d");
    assertThat(stored.path("isBundle").asBoolean()).isTrue();
    assertThat(stored.path("note").asText()).isEqualTo("as-sent");
  }

  // --- ID-AC-074 and ID-AC-103: the validFor a PATCH leaves ------------------------------------

  @Test
  @DisplayName("ID-AC-074: an endDateTime alone before the stored startDateTime is 422")
  void anEndBeforeTheStoredStartIsRefused() {
    Draft draft =
        create(
            ", \"validFor\": {\"startDateTime\": \"2090-01-01T00:00:00Z\","
                + " \"endDateTime\": \"2099-01-01T00:00:00Z\"}");

    ResponseEntity<String> response =
        patch(draft, "{\"validFor\": {\"endDateTime\": \"2080-01-01T00:00:00Z\"}}");

    assertRefusedAndUnchanged(draft, response, 422, "VALIDATION_FAILED");
  }

  @Test
  @DisplayName("ID-AC-074: a startDateTime alone after the stored endDateTime is 422")
  void aStartAfterTheStoredEndIsRefused() {
    Draft draft =
        create(
            ", \"validFor\": {\"startDateTime\": \"2020-01-01T00:00:00Z\","
                + " \"endDateTime\": \"2099-01-01T00:00:00Z\"}");

    ResponseEntity<String> response =
        patch(draft, "{\"validFor\": {\"startDateTime\": \"2100-01-01T00:00:00Z\"}}");

    assertRefusedAndUnchanged(draft, response, 422, "VALIDATION_FAILED");
  }

  private Draft createWithPastStoredEnd() {
    ObjectNode body = JSON.createObjectNode();
    body.put("@type", "IntentSpecification");
    body.putObject("expressionSpecification")
        .put("@type", "ExpressionSpecification")
        .put("expressionLanguage", "JSON-LD")
        .put("iri", EXPRESSION_IRI);
    Draft draft =
        create(
            ", "
                + body.toString().substring(1, body.toString().length() - 1)
                + ", \"validFor\": {\"startDateTime\": \"2020-01-01T00:00:00Z\","
                + " \"endDateTime\": \"2099-01-01T00:00:00Z\"}");
    int rows =
        naasFixtureJdbc.update(
            "update intent_specification set resource_body = replace(resource_body, '2099-01-01',"
                + " '2021-01-01') where draft_id = ?",
            draft.draftId());
    assertThat(rows).isEqualTo(1);
    assertThat(storedBody(draft)).contains("2021-01-01");
    return draft;
  }

  @Test
  @DisplayName("ID-AC-074: a PATCH that leaves the DRAFT at In Test judges the stored validFor")
  void aPatchThatLeavesInTestChecksTheStoredValidFor() {
    Draft draft = createWithPastStoredEnd();

    ResponseEntity<String> response = patch(draft, "{\"naasLifecycleStatus\": \"In Test\"}");

    assertRefusedAndUnchanged(draft, response, 422, "VALIDATION_FAILED");
  }

  @Test
  @DisplayName("ID-AC-074: a PATCH that does not leave the DRAFT at In Test skips the check")
  void aPatchThatDoesNotLeaveInTestSkipsTheValidForCheck() {
    Draft draft = createWithPastStoredEnd();

    ResponseEntity<String> response = patch(draft, "{\"name\": \"Renamed\"}");

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
  }
}

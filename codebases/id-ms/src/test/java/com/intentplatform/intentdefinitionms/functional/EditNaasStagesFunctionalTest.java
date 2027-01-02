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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Edit of a DRAFT with the NaaS attributes over real HTTP (OpenSpec change {@code
 * feat-1770-id-ms-major-tracks}, tasks 4.1 to 4.3; ID-SL-006; ID MS specification sections 3.19, 8
 * and 9; ID-AC-068, ID-AC-094 (its check as code), ID-AC-099, ID-AC-167). Every test uses a new
 * {@code specKey} and new {@code naasId}, because the database is shared by the functional classes
 * of one run.
 */
class EditNaasStagesFunctionalTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private JdbcTemplate jdbc;

  private record Draft(String key, String naasId, String draftId, String etag) {}

  private static String newKey() {
    return "es-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  /** Everything NaaS requires of a DRAFT at In Test. */
  private static ObjectNode complete(ObjectNode node) {
    node.put("@type", "IntentSpecification");
    node.putObject("expressionSpecification")
        .put("@type", "ExpressionSpecification")
        .put("expressionLanguage", "JSON-LD")
        .put(
            "iri",
            "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json");
    return node;
  }

  private Draft create(boolean completeBody) {
    String key = newKey();
    String naasId = UUID.randomUUID().toString();
    ObjectNode body = JSON.createObjectNode();
    body.put("specKey", key).put("naasId", naasId).put("version", "v1.0.0").put("name", "N");
    if (completeBody) {
      complete(body);
    }
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(BASE),
            HttpMethod.POST,
            withAuth(FunctionalTestJwtSupport.busopsToken(), body.toString()),
            String.class);
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
    JsonNode created = readTree(response.getBody());
    return new Draft(
        key, naasId, created.path("draftId").asText(), response.getHeaders().getETag());
  }

  private ResponseEntity<String> put(Draft draft, String etag, ObjectNode body) {
    return restTemplate.exchange(
        url(BASE + "/draft/" + draft.draftId()),
        HttpMethod.PUT,
        withAuthAndIfMatch(FunctionalTestJwtSupport.busopsToken(), etag, body.toString()),
        String.class);
  }

  private ResponseEntity<String> patch(Draft draft, String etag, String json) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.busopsToken());
    headers.set(HttpHeaders.IF_MATCH, etag);
    headers.setContentType(MediaType.valueOf("application/merge-patch+json"));
    return restTemplate.exchange(
        url(BASE + "/draft/" + draft.draftId()),
        HttpMethod.PATCH,
        new HttpEntity<>(json, headers),
        String.class);
  }

  private ObjectNode putBody(Draft draft, boolean completeBody) {
    ObjectNode body = JSON.createObjectNode();
    body.put("specKey", draft.key()).put("name", "N");
    return completeBody ? complete(body) : body;
  }

  private void assertRefused(
      ResponseEntity<String> response, int status, String code, String reason) {
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(status);
    JsonNode error = readTree(response.getBody());
    assertThat(error.path("code").asText()).as(response.getBody()).isEqualTo(code);
    assertThat(error.path("reason").asText()).as(response.getBody()).isEqualTo(reason);
  }

  private String stageInRow(Draft draft) {
    return jdbc.queryForObject(
        "select naas_lifecycle_status from intent_specification where draft_id = ?",
        String.class,
        draft.draftId());
  }

  private String etagInRow(Draft draft) {
    return jdbc.queryForObject(
        "select etag from intent_specification where draft_id = ?", String.class, draft.draftId());
  }

  private String stageOnRead(Draft draft) {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(BASE + "/draft/" + draft.draftId()),
            HttpMethod.GET,
            withAuth(FunctionalTestJwtSupport.busopsToken()),
            String.class);
    return readTree(response.getBody()).path("naasLifecycleStatus").asText();
  }

  // ---- the stage -------------------------------------------------------------------------------

  @ParameterizedTest(name = "[{index}] PATCH to {0}")
  @ValueSource(strings = {"In Study", "In Design", "In Test", "Rejected"})
  @DisplayName("ID-AC-068: a PATCH sets each of the four stages, stored, version unchanged")
  void patchSetsEachStage(String stage) {
    Draft draft = create(true);

    ResponseEntity<String> response =
        patch(draft, draft.etag(), "{\"naasLifecycleStatus\": \"" + stage + "\"}");

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
    JsonNode body = readTree(response.getBody());
    assertThat(body.path("naasLifecycleStatus").asText()).isEqualTo(stage);
    assertThat(body.path("version").asText()).isEqualTo("v1.0.0");
    assertThat(body.path("naasId").asText()).isEqualTo(draft.naasId());
    assertThat(body.path("naasMajorVersion").asInt()).isEqualTo(1);
    assertThat(body.path("naasPublicationState").asText()).isEqualTo("internal");
    assertThat(stageInRow(draft)).isEqualTo(stage);
    assertThat(stageOnRead(draft)).isEqualTo(stage);
  }

  @ParameterizedTest(name = "[{index}] PUT to {0}")
  @ValueSource(strings = {"In Study", "In Design", "In Test", "Rejected"})
  @DisplayName("ID-AC-068: a PUT sets each of the four stages, stored, version unchanged")
  void putSetsEachStage(String stage) {
    Draft draft = create(false);
    ObjectNode body = putBody(draft, true);
    body.put("naasLifecycleStatus", stage);

    ResponseEntity<String> response = put(draft, draft.etag(), body);

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
    JsonNode result = readTree(response.getBody());
    assertThat(result.path("naasLifecycleStatus").asText()).isEqualTo(stage);
    assertThat(result.path("version").asText()).isEqualTo("v1.0.0");
    assertThat(stageInRow(draft)).isEqualTo(stage);
  }

  @Test
  @DisplayName("ID-AC-068: a PUT that omits the stage leaves it, and the answer still shows it")
  void putOmittingTheStageKeepsIt() {
    Draft draft = create(true);
    assertThat(
            patch(draft, draft.etag(), "{\"naasLifecycleStatus\": \"In Design\"}")
                .getStatusCode()
                .value())
        .isEqualTo(200);

    ResponseEntity<String> response = put(draft, etagInRow(draft), putBody(draft, true));

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
    assertThat(readTree(response.getBody()).path("naasLifecycleStatus").asText())
        .isEqualTo("In Design");
    assertThat(stageInRow(draft)).isEqualTo("In Design");
  }

  @ParameterizedTest(name = "[{index}] {0}")
  @ValueSource(
      strings = {
        "\"in study\"",
        "\"IN TEST\"",
        "\"In  Test\"",
        "\"InTest\"",
        "\" In Test\"",
        "\"Active\"",
        "\"Launched\"",
        "\"Retired\"",
        "\"Obsolete\"",
        "\"\"",
        "\"Closed\"",
        "5",
        "true",
        "{}",
        "[]"
      })
  @DisplayName("ID-AC-068: another spelling or value is 422 NAAS_LIFECYCLE_STATUS_INVALID")
  void aStageOutsideTheFourIsRefused(String value) {
    Draft draft = create(true);
    ObjectNode body = putBody(draft, true);
    try {
      body.set("naasLifecycleStatus", JSON.readTree(value));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }

    assertRefused(
        put(draft, draft.etag(), body), 422, "VALIDATION_FAILED", "NAAS_LIFECYCLE_STATUS_INVALID");
    assertRefused(
        patch(draft, draft.etag(), "{\"naasLifecycleStatus\": " + value + "}"),
        422,
        "VALIDATION_FAILED",
        "NAAS_LIFECYCLE_STATUS_INVALID");
    assertThat(stageInRow(draft)).isEqualTo("In Study");
    assertThat(etagInRow(draft)).isEqualTo(draft.etag().replace("\"", ""));
  }

  @Test
  @DisplayName("ID-AC-099: a null stage is NAAS_LIFECYCLE_STATUS_INVALID on PUT and PATCH")
  void aNullStageIsRefused() {
    Draft draft = create(true);
    ObjectNode body = putBody(draft, true);
    body.putNull("naasLifecycleStatus");

    assertRefused(
        put(draft, draft.etag(), body), 422, "VALIDATION_FAILED", "NAAS_LIFECYCLE_STATUS_INVALID");
    assertRefused(
        patch(draft, draft.etag(), "{\"naasLifecycleStatus\": null}"),
        422,
        "VALIDATION_FAILED",
        "NAAS_LIFECYCLE_STATUS_INVALID");
  }

  // ---- the attributes a caller may not change
  // ----------------------------------------------------

  @Test
  @DisplayName("ID-AC-068: naasId, version and naasMajorVersion repeated unchanged are accepted")
  void unchangedAttributesAreAccepted() {
    Draft draft = create(false);
    ObjectNode body = putBody(draft, false);
    body.put("naasId", draft.naasId()).put("version", "v1.0.0").put("naasMajorVersion", 1);
    body.put("description", "d");

    ResponseEntity<String> response = put(draft, draft.etag(), body);

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
    JsonNode result = readTree(response.getBody());
    assertThat(result.path("naasId").asText()).isEqualTo(draft.naasId());
    assertThat(result.path("version").asText()).isEqualTo("v1.0.0");
    assertThat(result.path("naasMajorVersion").asInt()).isEqualTo(1);

    ResponseEntity<String> patched =
        patch(
            draft,
            response.getHeaders().getETag(),
            "{\"naasId\": \""
                + draft.naasId()
                + "\", \"version\": \"v1.0.0\", \"naasMajorVersion\": 1, \"description\": \"e\"}");
    assertThat(patched.getStatusCode().value()).as(patched.getBody()).isEqualTo(200);
  }

  @ParameterizedTest(name = "[{index}] {0}")
  @ValueSource(
      strings = {
        "\"naasId\": \"00000000-0000-4000-8000-000000000001\"",
        "\"naasId\": null",
        "\"naasId\": 5",
        "\"naasMajorVersion\": 2",
        "\"naasMajorVersion\": null",
        "\"naasMajorVersion\": \"1\"",
        "\"version\": \"v1.0.1\"",
        "\"version\": \"v2.0.0\"",
        "\"naasVersion\": \"v1.0.0\"",
        "\"naasPublicationState\": \"sent\"",
        "\"naasPublicationState\": \"internal\"",
        "\"naasRequestedStatus\": \"Active\"",
        "\"naasPublicationCode\": \"x\"",
        "\"naasPublicationMessage\": \"x\""
      })
  @DisplayName("ID-AC-068: a changed or forbidden NaaS attribute is 422 NAAS_ATTRIBUTE_NOT_ALLOWED")
  void aChangedOrForbiddenAttributeIsRefused(String member) {
    Draft draft = create(true);
    String json = "{" + member + "}";
    ObjectNode putBody = putBody(draft, true);
    try {
      putBody.setAll((ObjectNode) JSON.readTree(json));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }

    assertRefused(
        put(draft, draft.etag(), putBody), 422, "VALIDATION_FAILED", "NAAS_ATTRIBUTE_NOT_ALLOWED");
    assertRefused(
        patch(draft, draft.etag(), json), 422, "VALIDATION_FAILED", "NAAS_ATTRIBUTE_NOT_ALLOWED");
    assertThat(etagInRow(draft)).isEqualTo(draft.etag().replace("\"", ""));
  }

  @ParameterizedTest(name = "[{index}] version {0}")
  @ValueSource(
      strings = {"\"1.0.0\"", "\"v1.0\"", "\"v01.0.0\"", "\"v1.0.0-rc1\"", "null", "7", "\"\""})
  @DisplayName("ID-AC-068: a version that is not of the form is 422 VERSION_INVALID")
  void aMalformedVersionIsRefused(String value) {
    Draft draft = create(true);
    ObjectNode body = putBody(draft, true);
    try {
      body.set("version", JSON.readTree(value));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }

    assertRefused(put(draft, draft.etag(), body), 422, "VALIDATION_FAILED", "VERSION_INVALID");
    assertRefused(
        patch(draft, draft.etag(), "{\"version\": " + value + "}"),
        422,
        "VALIDATION_FAILED",
        "VERSION_INVALID");
  }

  @Test
  @DisplayName("ID-AC-068: a NaaS attribute or version is 422 before a server-managed field's 400")
  void theNaasRefusalComesBeforeTheBadRequest() {
    Draft draft = create(true);
    ObjectNode body = putBody(draft, true);
    body.put("id", "other").put("version", "v1.0.1");

    assertRefused(
        put(draft, draft.etag(), body), 422, "VALIDATION_FAILED", "NAAS_ATTRIBUTE_NOT_ALLOWED");
    assertRefused(
        patch(
            draft, draft.etag(), "{\"draftId\": \"x\", \"naasId\": \"" + UUID.randomUUID() + "\"}"),
        422,
        "VALIDATION_FAILED",
        "NAAS_ATTRIBUTE_NOT_ALLOWED");
  }

  @Test
  @DisplayName("ID-AC-099: a server-managed field with no NaaS fault stays 400 BAD_REQUEST")
  void aServerManagedFieldStaysBadRequest() {
    Draft draft = create(true);
    ObjectNode body = putBody(draft, true);
    body.put("id", "other");

    assertRefused(put(draft, draft.etag(), body), 400, "BAD_REQUEST", "BAD_REQUEST");
  }

  @Test
  @DisplayName("ID-AC-018: an activation PATCH that carries version is still 409, not 400 or 422")
  void anActivationPatchWithVersionIsConflict() {
    Draft draft = create(true);

    ResponseEntity<String> response =
        restTemplate.exchange(
            url(BASE + "/draft/" + draft.draftId()),
            HttpMethod.PATCH,
            patchEntity(
                FunctionalTestJwtSupport.devopsToken(),
                draft.etag(),
                "{\"lifecycleStatus\": \"ACTIVE\", \"version\": \"v1.0.0\"}"),
            String.class);

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(409);
  }

  private HttpEntity<String> patchEntity(String token, String etag, String json) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    headers.set(HttpHeaders.IF_MATCH, etag);
    headers.setContentType(MediaType.valueOf("application/merge-patch+json"));
    return new HttpEntity<>(json, headers);
  }

  // ---- no going back from In Test
  // ----------------------------------------------------------------

  private Draft atStage(String stage) {
    Draft draft = create(true);
    ResponseEntity<String> response =
        patch(draft, draft.etag(), "{\"naasLifecycleStatus\": \"" + stage + "\"}");
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
    return new Draft(draft.key(), draft.naasId(), draft.draftId(), response.getHeaders().getETag());
  }

  @ParameterizedTest(name = "[{index}] {0} then {1}")
  @ValueSource(
      strings = {
        "In Test|In Study",
        "In Test|In Design",
        "Rejected|In Study",
        "Rejected|In Design"
      })
  @DisplayName("ID-AC-167 (a): a DRAFT at In Test or Rejected never goes back to an earlier stage")
  void noGoingBack(String pair) {
    String[] parts = pair.split("\\|");
    Draft draft = atStage(parts[0]);
    ObjectNode body = putBody(draft, true);
    body.put("naasLifecycleStatus", parts[1]);

    assertRefused(
        put(draft, draft.etag(), body),
        409,
        "INVALID_LIFECYCLE_TRANSITION",
        "INTENT_SPECIFICATION_STATUS_CHANGE_NOT_ALLOWED");
    assertRefused(
        patch(draft, draft.etag(), "{\"naasLifecycleStatus\": \"" + parts[1] + "\"}"),
        409,
        "INVALID_LIFECYCLE_TRANSITION",
        "INTENT_SPECIFICATION_STATUS_CHANGE_NOT_ALLOWED");
    assertThat(stageInRow(draft)).isEqualTo(parts[0]);
    assertThat(etagInRow(draft)).isEqualTo(draft.etag().replace("\"", ""));
  }

  @Test
  @DisplayName(
      "ID-AC-167 (b): at In Test a content edit that repeats or omits the stage is accepted")
  void contentEditsAtInTestAreAccepted() {
    Draft draft = atStage("In Test");

    ObjectNode repeat = putBody(draft, true);
    repeat.put("naasLifecycleStatus", "In Test").put("description", "one");
    ResponseEntity<String> first = put(draft, draft.etag(), repeat);
    assertThat(first.getStatusCode().value()).as(first.getBody()).isEqualTo(200);

    ObjectNode omit = putBody(draft, true);
    omit.put("description", "two");
    ResponseEntity<String> second = put(draft, first.getHeaders().getETag(), omit);
    assertThat(second.getStatusCode().value()).as(second.getBody()).isEqualTo(200);

    ResponseEntity<String> third =
        patch(draft, second.getHeaders().getETag(), "{\"description\": \"three\"}");
    assertThat(third.getStatusCode().value()).as(third.getBody()).isEqualTo(200);
    assertThat(stageInRow(draft)).isEqualTo("In Test");
  }

  @Test
  @DisplayName("ID MS specification 3.19: a DRAFT moves between In Test and Rejected")
  void inTestAndRejectedMoveBetweenThemselves() {
    Draft draft = atStage("In Test");

    ResponseEntity<String> rejected =
        patch(draft, draft.etag(), "{\"naasLifecycleStatus\": \"Rejected\"}");
    assertThat(rejected.getStatusCode().value()).as(rejected.getBody()).isEqualTo(200);
    ResponseEntity<String> back =
        patch(draft, rejected.getHeaders().getETag(), "{\"naasLifecycleStatus\": \"In Test\"}");
    assertThat(back.getStatusCode().value()).as(back.getBody()).isEqualTo(200);
    assertThat(stageInRow(draft)).isEqualTo("In Test");
  }

  @ParameterizedTest(name = "[{index}] {0} then {1}")
  @ValueSource(
      strings = {
        "In Study|In Design",
        "In Design|In Study",
        "In Study|In Study",
        "In Design|In Test",
        "In Study|Rejected",
        "In Design|Rejected"
      })
  @DisplayName("ID-AC-167 (c): from In Study or In Design any of the four stages is allowed")
  void earlyStagesMoveFreely(String pair) {
    String[] parts = pair.split("\\|");
    Draft draft = atStage(parts[0]);

    ResponseEntity<String> response =
        patch(draft, draft.etag(), "{\"naasLifecycleStatus\": \"" + parts[1] + "\"}");

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
    assertThat(stageInRow(draft)).isEqualTo(parts[1]);
  }

  // ---- what NaaS requires from In Test
  // -------------------------------------------------------------

  @Test
  @DisplayName("ID-AC-094: a move to In Test without what NaaS requires is 422, nothing changes")
  void inTestNeedsTheRequiredAttributes() {
    Draft draft = create(false);

    assertRefused(
        patch(draft, draft.etag(), "{\"naasLifecycleStatus\": \"In Test\"}"),
        422,
        "VALIDATION_FAILED",
        "NAAS_REQUIRED_ATTRIBUTE_INVALID");
    ObjectNode body = putBody(draft, false);
    body.put("naasLifecycleStatus", "In Test");
    assertRefused(
        put(draft, draft.etag(), body),
        422,
        "VALIDATION_FAILED",
        "NAAS_REQUIRED_ATTRIBUTE_INVALID");
    assertThat(stageInRow(draft)).isEqualTo("In Study");
    assertThat(etagInRow(draft)).isEqualTo(draft.etag().replace("\"", ""));
  }

  @Test
  @DisplayName("ID-AC-094: a member of a block that NaaS requires is asked for at In Test")
  void inTestChecksTheMembersOfBlocks() {
    Draft draft = create(false);
    ObjectNode body = putBody(draft, true);
    body.put("naasLifecycleStatus", "In Test");
    body.putArray("constraint").addObject().put("id", "c1").put("name", "c1");

    ResponseEntity<String> refused = put(draft, draft.etag(), body);

    assertRefused(refused, 422, "VALIDATION_FAILED", "NAAS_REQUIRED_ATTRIBUTE_INVALID");
    assertThat(readTree(refused.getBody()).path("message").asText()).contains("constraint");

    ((ObjectNode) body.path("constraint").get(0)).put("@type", "Constraint");
    assertThat(put(draft, draft.etag(), body).getStatusCode().value()).isEqualTo(200);
  }

  @Test
  @DisplayName("ID-AC-094: a DRAFT that stays at In Test is checked on every edit")
  void aDraftStayingAtInTestIsChecked() {
    Draft draft = atStage("In Test");
    ObjectNode body = putBody(draft, false);

    assertRefused(
        put(draft, draft.etag(), body),
        422,
        "VALIDATION_FAILED",
        "NAAS_REQUIRED_ATTRIBUTE_INVALID");
    assertThat(stageInRow(draft)).isEqualTo("In Test");
  }

  @Test
  @DisplayName("ID-AC-094: at In Study or In Design the required attributes are not asked for")
  void earlyStagesAreNotChecked() {
    Draft draft = create(false);
    ObjectNode body = putBody(draft, false);
    body.put("naasLifecycleStatus", "In Design");

    assertThat(put(draft, draft.etag(), body).getStatusCode().value()).isEqualTo(200);
    assertThat(stageInRow(draft)).isEqualTo("In Design");
  }

  @Test
  @DisplayName("ID-AC-094: a PATCH that leaves In Test checks the stored content, a PUT its body")
  void thePatchChecksTheStoredContent() {
    Draft draft = create(true);
    ResponseEntity<String> moved =
        patch(draft, draft.etag(), "{\"naasLifecycleStatus\": \"In Test\"}");
    assertThat(moved.getStatusCode().value()).isEqualTo(200);

    ResponseEntity<String> renamed =
        patch(draft, moved.getHeaders().getETag(), "{\"name\": \"Other\"}");

    assertThat(renamed.getStatusCode().value()).as(renamed.getBody()).isEqualTo(200);
  }
}

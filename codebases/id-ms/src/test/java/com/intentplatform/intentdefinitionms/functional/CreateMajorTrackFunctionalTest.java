package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationReadCache;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * Create with major tracks over real HTTP (OpenSpec change {@code feat-1770-id-ms-major-tracks},
 * tasks 2.1, 2.3 and 2.4; ID-SL-002; ID MS specification sections 3.8, 3.11, 3.19 and 5.1;
 * ID-AC-001, ID-AC-002, ID-AC-065, ID-AC-066, ID-AC-068, ID-AC-151). It has its own small fixtures:
 * every test uses a new {@code specKey} and new {@code naasId} values, because the database is
 * shared by the functional test classes of one run. The limit of a track is 3 here.
 */
@TestPropertySource(properties = "intent.track.max-drafts=3")
class CreateMajorTrackFunctionalTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";
  private static final String NAAS_ID_1 = "3f0c9a52-6d1e-4b7a-9c2e-8a4d5b6f7e10";

  @Autowired private JdbcTemplate jdbc;

  @Autowired private IntentSpecificationReadCache readCache;

  // ---- fixtures ---------------------------------------------------------------------------------

  private static String newKey() {
    return "mt-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  private static String newNaasId() {
    return UUID.randomUUID().toString();
  }

  private static ObjectNode body(String specKey, String naasId, String version) {
    ObjectNode node = JSON.createObjectNode();
    node.put("specKey", specKey);
    if (naasId != null) {
      node.put("naasId", naasId);
    }
    if (version != null) {
      node.put("version", version);
    }
    node.put("name", "Name-" + specKey);
    return node;
  }

  private ResponseEntity<String> post(ObjectNode body) {
    return post(body, "");
  }

  private ResponseEntity<String> post(ObjectNode body, String query) {
    HttpEntity<String> request = withAuth(FunctionalTestJwtSupport.busopsToken(), body.toString());
    return restTemplate.exchange(url(BASE + query), HttpMethod.POST, request, String.class);
  }

  private ResponseEntity<String> get(String path) {
    return restTemplate.exchange(
        url(path), HttpMethod.GET, withAuth(FunctionalTestJwtSupport.busopsToken()), String.class);
  }

  private JsonNode created(String specKey, String naasId, String version) {
    ResponseEntity<String> response = post(body(specKey, naasId, version));
    assertThat(response.getStatusCode().value())
        .as("create %s %s %s: %s", specKey, naasId, version, response.getBody())
        .isEqualTo(201);
    return readTree(response.getBody());
  }

  private void assertRefused(
      ResponseEntity<String> response, int status, String code, String reason) {
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(status);
    JsonNode error = readTree(response.getBody());
    assertThat(error.path("code").asText()).as(response.getBody()).isEqualTo(code);
    assertThat(error.path("reason").asText()).as(response.getBody()).isEqualTo(reason);
  }

  private int rowsOf(String specKey) {
    return jdbc.queryForObject(
        "select count(*) from intent_specification where spec_key = ?", Integer.class, specKey);
  }

  private int tracksOf(String specKey) {
    return jdbc.queryForObject(
        "select count(*) from naas_major_track where spec_key = ?", Integer.class, specKey);
  }

  // ---- the success paths ------------------------------------------------------------------------

  @Test
  @DisplayName("ID-AC-001, ID-AC-065: the first create of a specKey opens major 1 at v1.0.0")
  void theFirstCreateOpensMajorOne() {
    String key = newKey();
    String naasId = newNaasId();

    ResponseEntity<String> response = post(body(key, naasId, "v1.0.0"));

    assertThat(response.getStatusCode().value()).isEqualTo(201);
    JsonNode created = readTree(response.getBody());
    assertThat(created.path("id").asText()).isEqualTo("ispec-" + key);
    assertThat(created.path("version").asText()).isEqualTo("v1.0.0");
    assertThat(created.path("lifecycleStatus").asText()).isEqualTo("DRAFT");
    assertThat(created.path("naasId").asText()).isEqualTo(naasId);
    assertThat(created.path("naasMajorVersion").isIntegralNumber()).isTrue();
    assertThat(created.path("naasMajorVersion").asInt()).isEqualTo(1);
    assertThat(created.path("naasLifecycleStatus").asText()).isEqualTo("In Study");
    assertThat(created.path("naasPublicationState").asText()).isEqualTo("internal");
    assertThat(created.has("naasRequestedStatus")).isFalse();
    assertThat(created.has("naasPublicationCode")).isFalse();
    assertThat(created.has("naasPublicationMessage")).isFalse();
    assertThat(response.getHeaders().getLocation().getPath())
        .isEqualTo(BASE + "/draft/" + created.path("draftId").asText());
    assertThat(response.getHeaders().getETag()).isNotBlank();
    assertThat(tracksOf(key)).isEqualTo(1);
    assertThat(
            jdbc.queryForMap(
                "select naas_id, naas_major_version, naas_lifecycle_status, version from"
                    + " intent_specification where spec_key = ?",
                key))
        .containsEntry("naas_id", naasId)
        .containsEntry("naas_lifecycle_status", "In Study")
        .containsEntry("version", "v1.0.0");
  }

  @Test
  @DisplayName("ID MS specification 3.19: no publication state is stored, it is computed")
  void noPublicationFlagIsStored() {
    int columns =
        jdbc.queryForObject(
            "select count(*) from INFORMATION_SCHEMA.COLUMNS where lower(COLUMN_NAME) like"
                + " 'naas_publication%'",
            Integer.class);
    assertThat(columns).isZero();
  }

  @Test
  @DisplayName("ID-AC-065: a create that names the naasId of an open track joins the track's id")
  void aCreateJoinsTheOpenTrack() {
    String key = newKey();
    String naasId = newNaasId();
    JsonNode first = created(key, naasId, "v1.0.0");

    JsonNode second = created(key, naasId, "v1.1.0");

    assertThat(second.path("id").asText()).isEqualTo(first.path("id").asText());
    assertThat(second.path("draftId").asText()).isNotEqualTo(first.path("draftId").asText());
    assertThat(second.path("version").asText()).isEqualTo("v1.1.0");
    assertThat(second.path("naasMajorVersion").asInt()).isEqualTo(1);
    assertThat(second.path("naasId").asText()).isEqualTo(naasId);
    assertThat(tracksOf(key)).isEqualTo(1);
    assertThat(rowsOf(key)).isEqualTo(2);
  }

  @Test
  @DisplayName("ID-AC-065: the version is stored as sent, whatever its parts, and not derived")
  void theVersionIsStoredAsSent() {
    String key = newKey();
    String naasId = newNaasId();
    created(key, naasId, "v1.0.0");

    JsonNode second = created(key, naasId, "v1.10.27");

    assertThat(second.path("version").asText()).isEqualTo("v1.10.27");
    assertThat(get(BASE + "/draft/" + second.path("draftId").asText()).getBody())
        .contains("\"version\":\"v1.10.27\"");
  }

  @Test
  @DisplayName("ID-AC-065: a new naasId with v2.0.0 opens the next major under a new id")
  void aNewNaasIdOpensTheNextMajor() {
    String key = newKey();
    JsonNode first = created(key, newNaasId(), "v1.0.0");
    String secondNaasId = newNaasId();

    JsonNode second = created(key, secondNaasId, "v2.0.0");

    assertThat(second.path("id").asText()).isNotEqualTo(first.path("id").asText());
    assertThat(second.path("id").asText()).startsWith("ispec-" + key);
    assertThat(second.path("naasMajorVersion").asInt()).isEqualTo(2);
    assertThat(second.path("naasId").asText()).isEqualTo(secondNaasId);
    assertThat(tracksOf(key)).isEqualTo(2);
    JsonNode joined = created(key, secondNaasId, "v2.3.0");
    assertThat(joined.path("id").asText()).isEqualTo(second.path("id").asText());
    assertThat(joined.path("naasMajorVersion").asInt()).isEqualTo(2);
  }

  @Test
  @DisplayName("ID-AC-065: the next major is one above the highest the specKey ever had")
  void theNextMajorIsOneAboveTheHighest() {
    String key = newKey();
    created(key, newNaasId(), "v1.0.0");
    created(key, newNaasId(), "v2.0.0");

    assertRefused(
        post(body(key, newNaasId(), "v2.0.0")), 422, "VALIDATION_FAILED", "VERSION_INVALID");
    assertRefused(
        post(body(key, newNaasId(), "v4.0.0")), 422, "VALIDATION_FAILED", "VERSION_INVALID");
    assertThat(created(key, newNaasId(), "v3.0.0").path("naasMajorVersion").asInt()).isEqualTo(3);
  }

  @Test
  @DisplayName("ID-AC-065: a track with an ACTIVE version is not fully retired and is joined")
  void aTrackWithAnActiveVersionIsJoined() {
    String key = newKey();
    String naasId = newNaasId();
    JsonNode active = created(key, naasId, "v1.0.0");
    JsonNode retired = created(key, naasId, "v1.1.0");
    jdbc.update(
        "update intent_specification set lifecycle_status = 'ACTIVE' where draft_id = ?",
        active.path("draftId").asText());
    jdbc.update(
        "update intent_specification set lifecycle_status = 'RETIRED' where draft_id = ?",
        retired.path("draftId").asText());

    JsonNode joined = created(key, naasId, "v1.2.0");

    assertThat(joined.path("id").asText()).isEqualTo(active.path("id").asText());
  }

  // ---- naasId refusals --------------------------------------------------------------------------

  @Test
  @DisplayName("ID-AC-066: the naasId of a fully retired track is refused, NAAS_ID_IN_USE")
  void theNaasIdOfAFullyRetiredTrackIsRefused() {
    String key = newKey();
    String naasId = newNaasId();
    created(key, naasId, "v1.0.0");
    jdbc.update(
        "update intent_specification set lifecycle_status = 'RETIRED' where spec_key = ?", key);
    int rowsBefore = rowsOf(key);

    ResponseEntity<String> response = post(body(key, naasId, "v1.1.0"));

    assertRefused(response, 422, "VALIDATION_FAILED", "NAAS_ID_IN_USE");
    assertThat(rowsOf(key)).isEqualTo(rowsBefore);
  }

  @Test
  @DisplayName("ID-AC-066: after a fully retired major, the restart is a new major, never major 1")
  void aRestartIsANewMajor() {
    String key = newKey();
    String naasId = newNaasId();
    created(key, naasId, "v1.0.0");
    jdbc.update(
        "update intent_specification set lifecycle_status = 'RETIRED' where spec_key = ?", key);

    assertRefused(
        post(body(key, newNaasId(), "v1.0.0")), 422, "VALIDATION_FAILED", "VERSION_INVALID");
    JsonNode restarted = created(key, newNaasId(), "v2.0.0");

    assertThat(restarted.path("naasMajorVersion").asInt()).isEqualTo(2);
    assertThat(restarted.path("id").asText()).isNotEqualTo("ispec-" + key);
  }

  @Test
  @DisplayName("ID-AC-066: the naasId of another specKey is refused, NAAS_ID_IN_USE")
  void theNaasIdOfAnotherSpecKeyIsRefused() {
    String owner = newKey();
    String other = newKey();
    String naasId = newNaasId();
    created(owner, naasId, "v1.0.0");

    ResponseEntity<String> response = post(body(other, naasId, "v1.0.0"));

    assertRefused(response, 422, "VALIDATION_FAILED", "NAAS_ID_IN_USE");
    assertThat(rowsOf(other)).isZero();
    assertThat(tracksOf(other)).isZero();
  }

  @Test
  @DisplayName("ID-AC-065: a version that a definition of the track already has is VERSION_IN_USE")
  void aVersionInUseIsRefused() {
    String key = newKey();
    String naasId = newNaasId();
    created(key, naasId, "v1.0.0");
    JsonNode second = created(key, naasId, "v1.1.0");
    jdbc.update(
        "update intent_specification set lifecycle_status = 'ACTIVE' where spec_key = ? and"
            + " version = 'v1.0.0'",
        key);

    assertRefused(post(body(key, naasId, "v1.0.0")), 422, "VALIDATION_FAILED", "VERSION_IN_USE");
    jdbc.update(
        "update intent_specification set lifecycle_status = 'RETIRED' where draft_id = ?",
        second.path("draftId").asText());
    assertRefused(post(body(key, naasId, "v1.1.0")), 422, "VALIDATION_FAILED", "VERSION_IN_USE");
    assertThat(rowsOf(key)).isEqualTo(2);
  }

  @Test
  @DisplayName("ID-AC-065: a join with the version of another major is VERSION_INVALID")
  void aJoinWithAnotherMajorIsRefused() {
    String key = newKey();
    String naasId = newNaasId();
    created(key, naasId, "v1.0.0");

    assertRefused(post(body(key, naasId, "v2.0.0")), 422, "VALIDATION_FAILED", "VERSION_INVALID");
    assertRefused(post(body(key, naasId, "v2.1.0")), 422, "VALIDATION_FAILED", "VERSION_INVALID");
    assertThat(rowsOf(key)).isEqualTo(1);
  }

  // ---- refusals, each with its status, code and reason ------------------------------------------

  private static Stream<Arguments> refusals() {
    String upper = NAAS_ID_1.toUpperCase();
    return Stream.of(
        refusal("naasId missing", 422, "NAAS_ID_INVALID", n -> n.remove("naasId")),
        refusal("naasId null", 422, "NAAS_ID_INVALID", n -> n.putNull("naasId")),
        refusal("naasId a number", 422, "NAAS_ID_INVALID", n -> n.put("naasId", 7)),
        refusal("naasId an object", 422, "NAAS_ID_INVALID", n -> n.putObject("naasId")),
        refusal("naasId upper-case", 422, "NAAS_ID_INVALID", n -> n.put("naasId", upper)),
        refusal("naasId not a uuid", 422, "NAAS_ID_INVALID", n -> n.put("naasId", "abc")),
        refusal("naasId blank", 422, "NAAS_ID_INVALID", n -> n.put("naasId", " ")),
        refusal(
            "naasId a version 1 uuid",
            422,
            "NAAS_ID_INVALID",
            n -> n.put("naasId", "3f0c9a52-6d1e-1b7a-9c2e-8a4d5b6f7e10")),
        refusal(
            "naasId with a padding space",
            422,
            "NAAS_ID_INVALID",
            n -> n.put("naasId", " " + NAAS_ID_1)),
        refusal("version missing", 422, "VERSION_INVALID", n -> n.remove("version")),
        refusal("version null", 422, "VERSION_INVALID", n -> n.putNull("version")),
        refusal("version a number", 422, "VERSION_INVALID", n -> n.put("version", 1)),
        refusal("version without v", 422, "VERSION_INVALID", n -> n.put("version", "1.0.0")),
        refusal("version two parts", 422, "VERSION_INVALID", n -> n.put("version", "v1.0")),
        refusal("version leading zero", 422, "VERSION_INVALID", n -> n.put("version", "v01.0.0")),
        refusal("version major zero", 422, "VERSION_INVALID", n -> n.put("version", "v0.1.0")),
        refusal("version label", 422, "VERSION_INVALID", n -> n.put("version", "v1.0.0-rc1")),
        refusal("version upper-case v", 422, "VERSION_INVALID", n -> n.put("version", "V1.0.0")),
        refusal(
            "version non-ASCII digit",
            422,
            "VERSION_INVALID",
            n -> n.put("version", "v\u0661.0.0")),
        refusal(
            "version over 64 characters",
            422,
            "VERSION_INVALID",
            n -> n.put("version", "v1.0." + "1".repeat(60))),
        refusal("first track not x.0.0", 422, "VERSION_INVALID", n -> n.put("version", "v1.1.0")),
        refusal("first track not major 1", 422, "VERSION_INVALID", n -> n.put("version", "v2.0.0")),
        refusal(
            "naasVersion sent",
            422,
            "NAAS_ATTRIBUTE_NOT_ALLOWED",
            n -> n.put("naasVersion", "v1.0.0")),
        refusal(
            "naasMajorVersion sent",
            422,
            "NAAS_ATTRIBUTE_NOT_ALLOWED",
            n -> n.put("naasMajorVersion", 1)),
        refusal(
            "naasLifecycleStatus sent",
            422,
            "NAAS_ATTRIBUTE_NOT_ALLOWED",
            n -> n.put("naasLifecycleStatus", "In Study")),
        refusal(
            "naasPublicationState sent",
            422,
            "NAAS_ATTRIBUTE_NOT_ALLOWED",
            n -> n.put("naasPublicationState", "internal")),
        refusal(
            "naasPublicationCode sent",
            422,
            "NAAS_ATTRIBUTE_NOT_ALLOWED",
            n -> n.put("naasPublicationCode", "X")),
        refusal(
            "naasPublicationMessage sent",
            422,
            "NAAS_ATTRIBUTE_NOT_ALLOWED",
            n -> n.put("naasPublicationMessage", "X")),
        refusal(
            "naasRequestedStatus sent",
            422,
            "NAAS_ATTRIBUTE_NOT_ALLOWED",
            n -> n.put("naasRequestedStatus", "Active")),
        refusal("specKey missing", 422, "VALIDATION_FAILED", n -> n.remove("specKey")),
        refusal("specKey blank", 422, "VALIDATION_FAILED", n -> n.put("specKey", "  ")),
        refusal("specKey a number", 422, "VALIDATION_FAILED", n -> n.put("specKey", 5)),
        refusal("name blank", 422, "VALIDATION_FAILED", n -> n.put("name", " ")),
        refusal(
            "specCharacteristic empty",
            422,
            "VALIDATION_FAILED",
            n -> n.putArray("specCharacteristic")),
        refusal("id sent", 400, "BAD_REQUEST", n -> n.put("id", "ispec-x")),
        refusal("href sent", 400, "BAD_REQUEST", n -> n.put("href", "/x")),
        refusal("draftId sent", 400, "BAD_REQUEST", n -> n.put("draftId", "id-draft-x")),
        refusal("lifecycleStatus sent", 400, "BAD_REQUEST", n -> n.put("lifecycleStatus", "DRAFT")),
        refusal("creationDate sent", 400, "BAD_REQUEST", n -> n.put("creationDate", "2026-01-01")),
        refusal("lastUpdate sent", 400, "BAD_REQUEST", n -> n.put("lastUpdate", "2026-01-01")),
        refusal(
            "statusChangeDate sent",
            400,
            "BAD_REQUEST",
            n -> n.put("statusChangeDate", "2026-01-01")),
        refusal("ETag sent", 400, "BAD_REQUEST", n -> n.put("ETag", "x")),
        refusal("_links sent", 400, "BAD_REQUEST", n -> n.putObject("_links")),
        refusal(
            "previousActiveSpecification sent",
            400,
            "BAD_REQUEST",
            n -> n.putObject("previousActiveSpecification")));
  }

  private static Arguments refusal(
      String label, int status, String reason, Consumer<ObjectNode> change) {
    return Arguments.of(label, status, reason, change);
  }

  @ParameterizedTest(name = "{0}: {1} {2}")
  @MethodSource("refusals")
  @DisplayName(
      "ID-AC-002, ID-AC-066: each refusal has its status, code and reason, and stores nothing")
  void eachRefusalAnswersWithItsReasonAndStoresNothing(
      String label, int status, String reason, Consumer<ObjectNode> change) {
    String key = newKey();
    ObjectNode request = body(key, newNaasId(), "v1.0.0");
    change.accept(request);

    ResponseEntity<String> response = post(request);

    String code = status == 400 ? "BAD_REQUEST" : "VALIDATION_FAILED";
    assertRefused(response, status, code, reason);
    assertThat(rowsOf(key)).as("rows stored after: " + label).isZero();
    assertThat(tracksOf(key)).as("tracks stored after: " + label).isZero();
  }

  @Test
  @DisplayName("ID-AC-002: version is no longer a forbidden field of a create")
  void versionIsNotAServerManagedField() {
    ResponseEntity<String> response = post(body(newKey(), newNaasId(), "v1.0.0"));

    assertThat(response.getStatusCode().value()).isEqualTo(201);
  }

  // ---- the check order of section 5.1 -----------------------------------------------------------

  @Test
  @DisplayName(
      "Order: a NaaS attribute a caller may not send is refused before a server-managed field")
  void naasAttributeBeforeServerManagedField() {
    ObjectNode request = body(newKey(), newNaasId(), "v1.0.0");
    request.put("id", "ispec-x");
    request.put("naasMajorVersion", 1);

    assertRefused(post(request), 422, "VALIDATION_FAILED", "NAAS_ATTRIBUTE_NOT_ALLOWED");
  }

  @Test
  @DisplayName("Order: a missing specKey is answered before the NaaS rules")
  void specKeyBeforeNaasRules() {
    ObjectNode request = body(newKey(), "NOT-A-UUID", "bad");
    request.remove("specKey");

    ResponseEntity<String> response = post(request);

    assertRefused(response, 422, "VALIDATION_FAILED", "VALIDATION_FAILED");
    assertThat(readTree(response.getBody()).path("message").asText()).contains("specKey");
  }

  @Test
  @DisplayName("Order: a specKey over 256 characters is SPEC_KEY_TOO_LONG before the NaaS rules")
  void longSpecKeyBeforeNaasRules() {
    String key = "a" + " ".repeat(300) + "a";

    ResponseEntity<String> response = post(body(key, "NOT-A-UUID", "bad"));

    assertRefused(response, 422, "VALIDATION_FAILED", "SPEC_KEY_TOO_LONG");
    assertThat(readTree(response.getBody()).path("message").asText()).contains("256");
  }

  @Test
  @DisplayName("Order: a slug over 110 characters is SPEC_KEY_TOO_LONG before the NaaS rules")
  void longSlugBeforeNaasRules() {
    String key = "q".repeat(111);

    assertRefused(
        post(body(key, "NOT-A-UUID", "bad")), 422, "VALIDATION_FAILED", "SPEC_KEY_TOO_LONG");
  }

  @Test
  @DisplayName("Order: the naasId rules come before the version rules")
  void naasIdBeforeVersion() {
    assertRefused(
        post(body(newKey(), "NOT-A-UUID", "bad")), 422, "VALIDATION_FAILED", "NAAS_ID_INVALID");
  }

  @Test
  @DisplayName("Order: a naasId refusal comes before a version that is invalid")
  void naasIdInUseBeforeVersion() {
    String naasId = newNaasId();
    created(newKey(), naasId, "v1.0.0");

    assertRefused(post(body(newKey(), naasId, "bad")), 422, "VALIDATION_FAILED", "NAAS_ID_IN_USE");
  }

  @Test
  @DisplayName("Order: the version rules come before the shape rules")
  void versionBeforeShape() {
    ObjectNode request = body(newKey(), newNaasId(), "bad");
    request.put("name", " ");

    assertRefused(post(request), 422, "VALIDATION_FAILED", "VERSION_INVALID");
  }

  @Test
  @DisplayName("Order: VERSION_IN_USE comes before the shape rules")
  void versionInUseBeforeShape() {
    String key = newKey();
    String naasId = newNaasId();
    created(key, naasId, "v1.0.0");
    ObjectNode request = body(key, naasId, "v1.0.0");
    request.put("name", " ");

    assertRefused(post(request), 422, "VALIDATION_FAILED", "VERSION_IN_USE");
  }

  // ---- the DRAFT limit (ID-AC-151), 3 in this class ---------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-151: a track holds at most INTENT_TRACK_MAX_DRAFTS DRAFTs, DRAFT_LIMIT_REACHED")
  void theDraftLimitIsEnforced() {
    String key = newKey();
    String naasId = newNaasId();
    created(key, naasId, "v1.0.0");
    created(key, naasId, "v1.1.0");
    JsonNode third = created(key, naasId, "v1.2.0");

    ResponseEntity<String> response = post(body(key, naasId, "v1.3.0"));

    assertRefused(response, 422, "VALIDATION_FAILED", "DRAFT_LIMIT_REACHED");
    assertThat(readTree(response.getBody()).path("message").asText())
        .containsIgnoringCase("delete");
    assertThat(rowsOf(key)).isEqualTo(3);

    jdbc.update(
        "update intent_specification set lifecycle_status = 'ACTIVE' where draft_id = ?",
        third.path("draftId").asText());
    assertThat(post(body(key, naasId, "v1.3.0")).getStatusCode().value()).isEqualTo(201);
    assertRefused(
        post(body(key, naasId, "v1.4.0")), 422, "VALIDATION_FAILED", "DRAFT_LIMIT_REACHED");
  }

  @Test
  @DisplayName("ID-AC-151: a deleted DRAFT makes room for another")
  void aDeletedDraftMakesRoom() {
    String key = newKey();
    String naasId = newNaasId();
    created(key, naasId, "v1.0.0");
    created(key, naasId, "v1.1.0");
    JsonNode third = created(key, naasId, "v1.2.0");
    jdbc.update(
        "delete from intent_specification where draft_id = ?", third.path("draftId").asText());

    assertThat(post(body(key, naasId, "v1.2.0")).getStatusCode().value()).isEqualTo(201);
  }

  @Test
  @DisplayName("ID-AC-151: the limit is of one track, a second major has its own room")
  void theLimitIsPerTrack() {
    String key = newKey();
    String first = newNaasId();
    created(key, first, "v1.0.0");
    created(key, first, "v1.1.0");
    created(key, first, "v1.2.0");

    assertThat(created(key, newNaasId(), "v2.0.0").path("naasMajorVersion").asInt()).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "ID-AC-151: an earlier rule of section 5.1 gives the answer when the limit is reached too")
  void anEarlierRuleBeatsTheLimit() {
    String key = newKey();
    String naasId = newNaasId();
    created(key, naasId, "v1.0.0");
    created(key, naasId, "v1.1.0");
    created(key, naasId, "v1.2.0");
    ObjectNode shape = body(key, naasId, "v1.3.0");
    shape.put("name", " ");
    ObjectNode version = body(key, naasId, "bad");

    assertRefused(post(shape), 422, "VALIDATION_FAILED", "VALIDATION_FAILED");
    assertRefused(post(version), 422, "VALIDATION_FAILED", "VERSION_INVALID");
  }

  // ---- the attributes on the response, the read, the list and the projection --------------------

  private static void assertAttributes(JsonNode node, String naasId, int major, String stage) {
    assertThat(node.path("naasId").asText()).isEqualTo(naasId);
    assertThat(node.path("naasMajorVersion").isIntegralNumber()).isTrue();
    assertThat(node.path("naasMajorVersion").asInt()).isEqualTo(major);
    assertThat(node.path("naasLifecycleStatus").asText()).isEqualTo(stage);
    assertThat(node.path("naasPublicationState").asText()).isEqualTo("internal");
  }

  @Test
  @DisplayName("ID-AC-068: the read by draftId carries the four attributes, also from the cache")
  void theDraftReadCarriesTheAttributes() {
    String key = newKey();
    String naasId = newNaasId();
    JsonNode created = created(key, naasId, "v1.0.0");
    String path = BASE + "/draft/" + created.path("draftId").asText();

    JsonNode first = readTree(get(path).getBody());
    JsonNode second = readTree(get(path).getBody());

    assertAttributes(first, naasId, 1, "In Study");
    assertAttributes(second, naasId, 1, "In Study");
  }

  @Test
  @DisplayName("ID-AC-068: the read by id of an ACTIVE version carries the four attributes")
  void theReadByIdCarriesTheAttributes() {
    String key = newKey();
    String naasId = newNaasId();
    JsonNode created = created(key, naasId, "v1.0.0");
    jdbc.update(
        "update intent_specification set lifecycle_status = 'ACTIVE', naas_lifecycle_status ="
            + " 'Active' where draft_id = ?",
        created.path("draftId").asText());

    JsonNode read = readTree(get(BASE + "/" + created.path("id").asText()).getBody());

    assertAttributes(read, naasId, 1, "Active");
    assertThat(read.path("version").asText()).isEqualTo("v1.0.0");
  }

  @Test
  @DisplayName("ID-AC-068: a cached entry without the attributes is not served")
  void aCachedShapeWithoutTheAttributesIsNotServed() {
    String key = newKey();
    String naasId = newNaasId();
    JsonNode created = created(key, naasId, "v1.0.0");
    String draftId = created.path("draftId").asText();
    String specId = created.path("id").asText();
    jdbc.update(
        "update intent_specification set lifecycle_status = 'ACTIVE' where draft_id = ?", draftId);
    ObjectNode old = created.deepCopy();
    old.remove(
        List.of("naasId", "naasMajorVersion", "naasLifecycleStatus", "naasPublicationState"));
    readCache.refreshObject(
        "draft|" + draftId, () -> new IntentSpecificationReadCache.CachedObject(old, "\"stale\""));
    readCache.refreshObject(
        "id|" + specId + "|",
        () -> new IntentSpecificationReadCache.CachedObject(old.deepCopy(), "\"stale\""));

    assertAttributes(readTree(get(BASE + "/draft/" + draftId).getBody()), naasId, 1, "In Study");
    assertAttributes(readTree(get(BASE + "/" + specId).getBody()), naasId, 1, "In Study");
  }

  @Test
  @DisplayName("ID-AC-068: the list carries the four attributes in each row")
  void theListCarriesTheAttributes() {
    String key = newKey();
    String naasId = newNaasId();
    created(key, naasId, "v1.0.0");

    ResponseEntity<String> response = get(BASE + "?name=Name-" + key);

    JsonNode rows = readTree(response.getBody());
    assertThat(rows).hasSize(1);
    assertAttributes(rows.get(0), naasId, 1, "In Study");
  }

  @Test
  @DisplayName("ID-AC-068: fields keeps the NaaS attributes that are named and drops the rest")
  void fieldsProjectsTheAttributes() {
    String key = newKey();
    String naasId = newNaasId();

    ResponseEntity<String> response =
        post(body(key, naasId, "v1.0.0"), "?fields=naasId,naasLifecycleStatus");
    JsonNode projected = readTree(response.getBody());

    assertThat(response.getStatusCode().value()).isEqualTo(201);
    assertThat(fieldNames(projected)).containsExactlyInAnyOrder("naasId", "naasLifecycleStatus");

    JsonNode created = created(newKey(), newNaasId(), "v1.0.0");
    String draftPath = BASE + "/draft/" + created.path("draftId").asText();
    JsonNode read =
        readTree(get(draftPath + "?fields=naasMajorVersion,naasPublicationState").getBody());
    assertThat(fieldNames(read))
        .containsExactlyInAnyOrder("naasMajorVersion", "naasPublicationState");
    assertThat(read.path("naasMajorVersion").asInt()).isEqualTo(1);
    assertThat(read.path("naasPublicationState").asText()).isEqualTo("internal");

    JsonNode rows =
        readTree(get(BASE + "?name=Name-" + key + "&fields=naasId,naasMajorVersion").getBody());
    assertThat(rows).hasSize(1);
    assertThat(fieldNames(rows.get(0))).containsExactlyInAnyOrder("naasId", "naasMajorVersion");
  }

  private static List<String> fieldNames(JsonNode node) {
    Iterator<String> names = node.fieldNames();
    List<String> result = new java.util.ArrayList<>();
    names.forEachRemaining(result::add);
    return result;
  }
}

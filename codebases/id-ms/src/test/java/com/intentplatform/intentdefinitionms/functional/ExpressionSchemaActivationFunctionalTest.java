package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.NaasMajorTrack;
import com.intentplatform.intentdefinitionms.persistence.NaasMajorTrackRepository;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import java.math.BigInteger;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Expression schema checks of ID MS specification sections 3.5 and 5: ID-AC-071 (activation address
 * test, by PUT and PATCH), ID-AC-072 (shape on every write), ID-AC-073 ({@code targetEntitySchema})
 * and ID-AC-075 (stored old-shape ACTIVE definitions).
 */
class ExpressionSchemaActivationFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final String HOST = "https://git.example.com";
  private static final String PROJECT_PATH =
      "/example/group/ime/intents/intent-definition-schemas";
  private static final String PROJECT = HOST + PROJECT_PATH;
  private static final String FILE_PATH =
      "/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json";
  private static final String PASSING_IRI = PROJECT + FILE_PATH;
  private static final String SHA256_64 = "sha256:" + "0123456789abcdef".repeat(4);
  private static final String PLACEHOLDER = "sha256:REPLACE_WITH_PUBLISHED_SCHEMA_HASH";

  @Autowired private IntentSpecificationRecordRepository repository;
  @Autowired private NaasMajorTrackRepository tracks;

  // --- ID-AC-071: the address test -------------------------------------------------------------

  static Stream<String> passingAddresses() {
    return Stream.of(
        PASSING_IRI,
        PROJECT
            + "/-/raw/hospital-surgical-slice-v10.2.31/hospital-surgical-slice/"
            + "hospital-surgical-slice.v10.2.31.expression.schema.json");
  }

  static Stream<Arguments> failingAddresses() {
    String tag = "/-/raw/box-migration-v2.0.0";
    String file = "box-migration.v2.0.0.expression.schema.json";
    return Stream.of(
        Arguments.of("vocabulary address", "https://ime.example.com/expr"),
        Arguments.of("not a URL", "box-migration"),
        Arguments.of("relative path", PROJECT_PATH + FILE_PATH),
        Arguments.of("http scheme", PASSING_IRI.replace("https://", "http://")),
        Arguments.of("other scheme", PASSING_IRI.replace("https://", "ftp://")),
        Arguments.of("other host", "https://gitlab.example.com" + PROJECT_PATH + FILE_PATH),
        Arguments.of("host suffix", HOST + ".example.com" + PROJECT_PATH + FILE_PATH),
        Arguments.of(
            "host in another letter case",
            "https://Git.example.com" + PROJECT_PATH + FILE_PATH),
        Arguments.of("host with trailing dot", HOST + "." + PROJECT_PATH + FILE_PATH),
        Arguments.of("user information", PASSING_IRI.replace("https://", "https://user:secret@")),
        Arguments.of("non-default port", HOST + ":8443" + PROJECT_PATH + FILE_PATH),
        Arguments.of("query", PASSING_IRI + "?ref=main"),
        Arguments.of("fragment", PASSING_IRI + "#L1"),
        Arguments.of("encoded separator %2F", PROJECT + tag + "/box-migration%2F" + file),
        Arguments.of("encoded separator %2f", PROJECT + tag + "%2fbox-migration/" + file),
        Arguments.of("encoded backslash %5C", PROJECT + tag + "/box-migration%5C" + file),
        Arguments.of("dot segment ..", PROJECT + tag + "/x/../box-migration/" + file),
        Arguments.of("dot segment .", PROJECT + tag + "/./box-migration/" + file),
        Arguments.of("dot segment %2e%2e", PROJECT + tag + "/x/%2e%2e/box-migration/" + file),
        Arguments.of("dot segment %2E%2E", PROJECT + tag + "/x/%2E%2E/box-migration/" + file),
        Arguments.of("dot segment .%2e", PROJECT + tag + "/x/.%2e/box-migration/" + file),
        Arguments.of("branch path", PROJECT + "/-/raw/main/box-migration/" + file),
        Arguments.of("untagged path", PROJECT + "/box-migration/" + file),
        Arguments.of("blob instead of raw", PASSING_IRI.replace("/-/raw/", "/-/blob/")),
        Arguments.of(
            "version that is not semver",
            PROJECT
                + "/-/raw/box-migration-v2/box-migration/"
                + "box-migration.v2.expression.schema.json"),
        Arguments.of("tag schema differs", PROJECT + "/-/raw/other-v2.0.0/box-migration/" + file),
        Arguments.of("folder differs", PROJECT + tag + "/other/" + file),
        Arguments.of(
            "file schema differs",
            PROJECT + tag + "/box-migration/other.v2.0.0.expression.schema.json"),
        Arguments.of(
            "file semver differs",
            PROJECT + tag + "/box-migration/box-migration.v2.0.1.expression.schema.json"),
        Arguments.of(
            "another project on the same host",
            HOST + "/example/group/ime/intents/other-schemas" + FILE_PATH),
        Arguments.of("project path only as a prefix", PROJECT + "-copy" + FILE_PATH),
        Arguments.of("project below the schemas project", PROJECT + "/fork" + FILE_PATH),
        Arguments.of("content after the file name", PASSING_IRI + "/extra"),
        Arguments.of("suffix after the file name", PASSING_IRI + ".bak"),
        Arguments.of("trailing slash", PASSING_IRI + "/"),
        Arguments.of("space in the schema name", schemaAddress("box migration")),
        Arguments.of("newline in the schema name", schemaAddress("box\nmigration")),
        Arguments.of("control character in the schema name", schemaAddress("box\u0001migration")),
        Arguments.of(
            "other file type", PASSING_IRI.replace(".expression.schema.json", ".context.jsonld")));
  }

  /** An address that is consistent in all three places the schema name appears. */
  private static String schemaAddress(String schema) {
    return PASSING_IRI.replace("box-migration", schema);
  }

  @ParameterizedTest(name = "ID-AC-071: PUT activates {0}")
  @MethodSource("passingAddresses")
  void idAc071PutActivatesAPassingAddress(String iri) {
    Draft draft = createDraft(body(newSpecKey(), expression(iri)));

    ResponseEntity<String> response = putActivation(draft, draft.sent());

    assertActivated(draft, response);
  }

  @ParameterizedTest(name = "ID-AC-071: PATCH activates {0}")
  @MethodSource("passingAddresses")
  void idAc071PatchActivatesAPassingAddress(String iri) {
    Draft draft = createDraft(body(newSpecKey(), expression(iri)));

    ResponseEntity<String> response = patchActivation(draft);

    assertActivated(draft, response);
  }

  @ParameterizedTest(name = "ID-AC-071: PUT refuses {0}")
  @MethodSource("failingAddresses")
  void idAc071PutRefusesAFailingAddress(String failure, String iri) {
    Draft draft = createDraft(withTargetSchema(body(newSpecKey(), expression(iri))));

    ResponseEntity<String> response = putActivation(draft, draft.sent());

    assertRefused(response);
    assertDraftUnchanged(draft);
  }

  @ParameterizedTest(name = "ID-AC-071: PATCH refuses {0}")
  @MethodSource("failingAddresses")
  void idAc071PatchRefusesAFailingAddress(String failure, String iri) {
    Draft draft = createDraft(withTargetSchema(body(newSpecKey(), expression(iri))));

    ResponseEntity<String> response = patchActivation(draft);

    assertRefused(response);
    assertDraftUnchanged(draft);
  }

  // --- ID-AC-072: expressionSchema, @type and schemaHash on every write -------------------------

  static Stream<Arguments> refusedShapes() {
    return Stream.of(
        Arguments.of("expressionSchema", "expressionSchema", "https://ime.example.com/s.json"),
        Arguments.of("another @type", "@type", "OtherSpecification"),
        Arguments.of("schemaHash of another algorithm", "schemaHash", "md5:abc123"),
        Arguments.of("schemaHash without prefix", "schemaHash", "abc123"),
        Arguments.of("schemaHash without digest", "schemaHash", "sha256:"),
        Arguments.of("schemaHash that is not hex", "schemaHash", "sha256:xyz"),
        Arguments.of("schemaHash of 16 hex characters", "schemaHash", "sha256:0123456789abcdef"),
        Arguments.of("schemaHash of 63 hex characters", "schemaHash", SHA256_64.substring(0, 70)),
        Arguments.of("schemaHash of 65 hex characters", "schemaHash", SHA256_64 + "0"),
        Arguments.of("schemaHash in upper case", "schemaHash", SHA256_64.toUpperCase()),
        Arguments.of(
            "schemaHash with upper-case digest", "schemaHash", "sha256:" + "ABCDEF01".repeat(8)),
        Arguments.of("placeholder schemaHash", "schemaHash", PLACEHOLDER));
  }

  @ParameterizedTest(name = "ID-AC-072: create refuses {0}")
  @MethodSource("refusedShapes")
  void idAc072CreateRefuses(String violation, String field, String value) {
    String specKey = newSpecKey();

    ResponseEntity<String> response =
        post(body(specKey, expression(PASSING_IRI).put(field, value)));

    assertRefused(response);
    assertThat(repository.findBySpecKeyOrderByCreatedAtAsc(specKey)).isEmpty();
  }

  @ParameterizedTest(name = "ID-AC-072: plain PUT refuses {0}")
  @MethodSource("refusedShapes")
  void idAc072PutRefuses(String violation, String field, String value) {
    Draft draft = createDraft(body(newSpecKey(), expression(PASSING_IRI)));
    ObjectNode replacement = draft.sent().deepCopy();
    replacement.set("expressionSpecification", expression(PASSING_IRI).put(field, value));

    ResponseEntity<String> response = put(draft, replacement);

    assertRefused(response);
    assertDraftUnchanged(draft);
  }

  @ParameterizedTest(name = "ID-AC-072: PUT activation refuses {0}")
  @MethodSource("refusedShapes")
  void idAc072PutActivationRefuses(String violation, String field, String value) {
    Draft draft = createDraft(withTargetSchema(body(newSpecKey(), expression(PASSING_IRI))));
    ObjectNode activation = draft.sent().deepCopy();
    activation.set("expressionSpecification", expression(PASSING_IRI).put(field, value));

    ResponseEntity<String> response = putActivation(draft, activation);

    assertRefused(response);
    assertDraftUnchanged(draft);
  }

  @ParameterizedTest(name = "ID-AC-072: PATCH activation of a stored DRAFT refuses {0}")
  @MethodSource("refusedShapes")
  void idAc072PatchActivationRefuses(String violation, String field, String value) {
    // Seeded directly: a create can no longer store such a DRAFT.
    String specKey = newSpecKey();
    ObjectNode stored = withTargetSchema(body(specKey, expression(PASSING_IRI).put(field, value)));
    IntentSpecificationRecord record = seed(stored, SpecificationLifecycleStatus.DRAFT, null);
    Draft draft = new Draft(record.getDraftId(), get(draftPath(record.getDraftId())), stored);

    ResponseEntity<String> response = patchActivation(draft);

    assertRefused(response);
    assertDraftUnchanged(draft);
  }

  static Stream<Arguments> acceptedShapes() {
    return Stream.of(
        Arguments.of("ExpressionSpecification", SHA256_64),
        Arguments.of("ExpressionSpecification", null),
        Arguments.of(null, SHA256_64),
        Arguments.of(null, null));
  }

  @ParameterizedTest(name = "ID-AC-072: @type {0}, schemaHash {1} is stored as sent")
  @MethodSource("acceptedShapes")
  void idAc072AcceptedShapeIsStoredAndReturnedAsSent(String type, String schemaHash) {
    ObjectNode expression = expression(PASSING_IRI);
    expression.put("@schemaLocation", "https://ime.example.com/expression-type.json");
    if (type != null) {
      expression.put("@type", type);
    }
    if (schemaHash != null) {
      expression.put("schemaHash", schemaHash);
    }
    Draft draft = createDraft(body(newSpecKey(), expression));
    assertThat(json(draft.created()).path("expressionSpecification")).isEqualTo(expression);

    ResponseEntity<String> replaced = put(draft, draft.sent());
    assertThat(replaced.getStatusCode()).isEqualTo(HttpStatus.OK);
    ResponseEntity<String> activated =
        patchActivation(new Draft(draft.draftId(), replaced, draft.sent()));

    assertActivated(draft, activated);
    assertThat(getSpecification(activated).path("expressionSpecification")).isEqualTo(expression);
  }

  // --- ID-AC-073: targetEntitySchema is not the expression schema ------------------------------

  static Stream<String> targetSchemaHashes() {
    // ID MS no longer checks this field: it is stored as sent.
    return Stream.of("sha256:abcdef", "md5:abc", PLACEHOLDER);
  }

  @ParameterizedTest(name = "ID-AC-073: targetEntitySchema with schemaHash {0} is stored as sent")
  @MethodSource("targetSchemaHashes")
  void idAc073TargetEntitySchemaIsStoredAsSent(String schemaHash) {
    ObjectNode sent = body(newSpecKey(), expression(PASSING_IRI));
    ObjectNode target =
        sent.putObject("targetEntitySchema")
            .put("@schemaLocation", "https://ime.example.com/schema.json")
            .put("schemaHash", schemaHash);
    Draft draft = createDraft(sent);

    ResponseEntity<String> activated = putActivation(draft, draft.sent());

    assertActivated(draft, activated);
    assertThat(getSpecification(activated).path("targetEntitySchema")).isEqualTo(target);
  }

  @ParameterizedTest(name = "ID-AC-073: {0} activation needs no targetEntitySchema")
  @ValueSource(strings = {"PUT", "PATCH"})
  void idAc073ActivationNeedsNoTargetEntitySchema(String method) {
    Draft draft = createDraft(body(newSpecKey(), expression(PASSING_IRI)));

    ResponseEntity<String> activated =
        "PUT".equals(method) ? putActivation(draft, draft.sent()) : patchActivation(draft);

    assertActivated(draft, activated);
    assertThat(getSpecification(activated).has("targetEntitySchema")).isFalse();
  }

  @ParameterizedTest(name = "ID-AC-073: {0} without @schemaLocation is refused")
  @ValueSource(strings = {"create", "PUT", "activation"})
  void idAc073TargetEntitySchemaWithoutSchemaLocationIsRefused(String write) {
    ObjectNode bad = body(newSpecKey(), expression(PASSING_IRI));
    bad.putObject("targetEntitySchema").put("schemaHash", "sha256:abcdef");

    if ("create".equals(write)) {
      assertRefused(post(bad));
      return;
    }
    ObjectNode good = bad.deepCopy();
    good.remove("targetEntitySchema");
    Draft draft = createDraft(good);

    assertRefused("PUT".equals(write) ? put(draft, bad) : putActivation(draft, bad));
    assertDraftUnchanged(draft);
  }

  // --- ID-AC-075: a stored ACTIVE definition in the old shape ----------------------------------

  static Stream<Arguments> oldShapes() {
    return Stream.of(
        Arguments.of(
            "vocabulary iri",
            "{\"expressionLanguage\":\"JSON-LD\",\"iri\":\"https://ime.example.com/expr\"}",
            null),
        Arguments.of(
            "expressionSchema",
            "{\"expressionLanguage\":\"JSON-LD\",\"iri\":\"https://ime.example.com/expr\","
                + "\"expressionSchema\":\"https://ime.example.com/schema.json\"}",
            null),
        Arguments.of(
            "schema in targetEntitySchema",
            "{\"expressionLanguage\":\"JSON-LD\",\"iri\":\"https://ime.example.com/expr\"}",
            "{\"@schemaLocation\":\"https://ime.example.com/schema.json\","
                + "\"schemaHash\":\"sha256:abcdef\"}"));
  }

  @ParameterizedTest(name = "ID-AC-075: old shape with {0} is served as stored, then superseded")
  @MethodSource("oldShapes")
  void idAc075OldShapeActiveIsServedAsStoredAndSuperseded(
      String shape, String expression, String targetSchema) {
    String specKey = newSpecKey();
    ObjectNode stored = body(specKey, (ObjectNode) readTree(expression));
    if (targetSchema != null) {
      stored.set("targetEntitySchema", readTree(targetSchema));
    }
    stored.put("lifecycleStatus", "ACTIVE").put("version", "1.1");
    IntentSpecificationRecord old = seed(stored, SpecificationLifecycleStatus.ACTIVE, "1.1");

    ResponseEntity<String> read = get(SPEC_BASE + "/" + old.getSpecId());

    assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(json(read).path("expressionSpecification"))
        .isEqualTo(stored.path("expressionSpecification"));
    assertThat(json(read).path("targetEntitySchema")).isEqualTo(stored.path("targetEntitySchema"));
    IntentSpecificationRecord afterRead = repository.findByDraftId(old.getDraftId()).orElseThrow();
    assertThat(afterRead.getResourceBody()).isEqualTo(old.getResourceBody());
    assertThat(afterRead.getEtag()).isEqualTo(old.getEtag());

    Draft draft = createDraft(body(specKey, expression(PASSING_IRI)));
    ResponseEntity<String> activated = patchActivation(draft);

    assertActivated(draft, activated);
    assertThat(json(activated).path("id").asText()).isEqualTo(old.getSpecId());
    assertThat(repository.findByDraftId(old.getDraftId()).orElseThrow().getLifecycleStatus())
        .isEqualTo(SpecificationLifecycleStatus.RETIRED);
  }

  // --- helpers ---------------------------------------------------------------------------------

  private record Draft(String draftId, ResponseEntity<String> created, ObjectNode sent) {
    String etag() {
      return created.getHeaders().getETag();
    }
  }

  private static String newSpecKey() {
    return "expr-" + UUID.randomUUID().toString().substring(0, 13);
  }

  private static ObjectNode expression(String iri) {
    return JSON.createObjectNode().put("expressionLanguage", "JSON-LD").put("iri", iri);
  }

  /** A body that meets the ACTIVE profile apart from what the test varies. */
  private static ObjectNode body(String specKey, ObjectNode expression) {
    ObjectNode body = JSON.createObjectNode().put("specKey", specKey).put("name", "Expression");
    body.putArray("specCharacteristic").addObject().put("id", "context").put("name", "context");
    body.set("expressionSpecification", expression);
    return body;
  }

  /**
   * Adds a valid {@code targetEntitySchema} to a body that must be refused, so that the refusal can
   * only come from the check under test.
   */
  private static ObjectNode withTargetSchema(ObjectNode body) {
    body.putObject("targetEntitySchema")
        .put("@schemaLocation", "https://ime.example.com/schema.json");
    return body;
  }

  private IntentSpecificationRecord seed(
      ObjectNode body, SpecificationLifecycleStatus status, String version) {
    String specKey = body.path("specKey").asText();
    String specId = "ispec-" + specKey;
    String draftId = "draft-" + specKey;
    body.put("id", specId).put("draftId", draftId);
    tracks.save(
        new NaasMajorTrack(specId, specKey, NaasFixtures.naasIdFor(specKey), BigInteger.ONE));
    return repository.save(
        new IntentSpecificationRecord(
            specId,
            specKey,
            draftId,
            NaasFixtures.orFreshVersion(version),
            status,
            specId,
            "etag-" + specKey,
            body.toString(),
            version == null ? null : Instant.parse("2026-07-10T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor(specKey),
            BigInteger.ONE));
  }

  private Draft createDraft(ObjectNode body) {
    ResponseEntity<String> response = post(body);
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    return new Draft(json(response).path("draftId").asText(), response, body);
  }

  private ResponseEntity<String> post(ObjectNode body) {
    return restTemplate.exchange(
        url(SPEC_BASE),
        HttpMethod.POST,
        withAuth(FunctionalTestJwtSupport.devopsToken(), body.toString()),
        String.class);
  }

  private ResponseEntity<String> put(Draft draft, ObjectNode body) {
    return restTemplate.exchange(
        url(draftPath(draft.draftId())),
        HttpMethod.PUT,
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), draft.etag(), body.toString()),
        String.class);
  }

  private ResponseEntity<String> putActivation(Draft draft, ObjectNode body) {
    return put(draft, body.deepCopy().put("lifecycleStatus", "ACTIVE"));
  }

  private ResponseEntity<String> patchActivation(Draft draft) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.setContentType(MediaType.valueOf("application/merge-patch+json"));
    headers.set(HttpHeaders.IF_MATCH, draft.etag());
    return restTemplate.exchange(
        url(draftPath(draft.draftId())),
        HttpMethod.PATCH,
        new HttpEntity<>("{\"lifecycleStatus\":\"ACTIVE\"}", headers),
        String.class);
  }

  private ResponseEntity<String> get(String path) {
    return restTemplate.exchange(
        url(path), HttpMethod.GET, withAuth(FunctionalTestJwtSupport.devopsToken()), String.class);
  }

  private static String draftPath(String draftId) {
    return SPEC_BASE + "/draft/" + draftId;
  }

  private JsonNode json(ResponseEntity<String> response) {
    return readTree(response.getBody());
  }

  private JsonNode getSpecification(ResponseEntity<String> activated) {
    return json(get(SPEC_BASE + "/" + json(activated).path("id").asText()));
  }

  private void assertActivated(Draft draft, ResponseEntity<String> response) {
    assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
    assertThat(repository.findByDraftId(draft.draftId()).orElseThrow().getLifecycleStatus())
        .isEqualTo(SpecificationLifecycleStatus.ACTIVE);
  }

  private void assertRefused(ResponseEntity<String> response) {
    assertThat(response.getStatusCode())
        .as(response.getBody())
        .isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    assertThat(json(response).path("code").asText()).isEqualTo("VALIDATION_FAILED");
  }

  private void assertDraftUnchanged(Draft draft) {
    ResponseEntity<String> read = get(draftPath(draft.draftId()));
    assertThat(json(read).path("lifecycleStatus").asText("DRAFT")).isEqualTo("DRAFT");
    assertThat(read.getHeaders().getETag()).isEqualTo(draft.etag());
    assertThat(repository.findByDraftId(draft.draftId()).orElseThrow().getLifecycleStatus())
        .isEqualTo(SpecificationLifecycleStatus.DRAFT);
  }
}

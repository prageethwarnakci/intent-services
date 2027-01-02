package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

/**
 * The body rules of a create over real HTTP: the closed list of server-managed fields and the JSON
 * types (ID-AC-002 (d) and (e)), trimming by the Unicode {@code White_Space} property, the
 * characters the database cannot store (ID-AC-103), the exact case of the listed values (ID-AC-098
 * and ID-AC-103), the exact form of {@code schemaHash} (ID-AC-072), and the answer to a body that
 * is not a JSON object (ID-AC-002 (a) and (b)).
 */
class CreateBodyRulesFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final String HASH_64 =
      "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  private static String newKey() {
    return "body-rules-" + UUID.randomUUID();
  }

  /**
   * Sends a create. The NaaS attributes are added here, so the test client does not rewrite the
   * body: a rewrite would parse it and lose a lone surrogate before it is sent.
   */
  private ResponseEntity<String> create(String sent) {
    String body =
        sent.startsWith("{")
            ? "{\"naasId\": \""
                + UUID.randomUUID()
                + "\", \"version\": \"v1.0.0\","
                + sent.substring(1)
            : sent;
    HttpEntity<String> request = withAuth(FunctionalTestJwtSupport.devopsToken(), body);
    return restTemplate.exchange(url(SPEC_BASE), HttpMethod.POST, request, String.class);
  }

  private int storedRows(String specKey) {
    return naasFixtureJdbc.queryForObject(
        "select count(*) from intent_specification where spec_key = ?", Integer.class, specKey);
  }

  private static String body(String key, String extraMember) {
    return "{\"specKey\": \"" + key + "\", \"name\": \"Rules\"" + extraMember + "}";
  }

  // --- ID-AC-002 (d): the closed list of server-managed fields of a create --------------------

  @ParameterizedTest(name = "a create that carries {0} is 400")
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
        "previousActiveSpecification",
        "lifecycleStatus",
        "Location"
      })
  void aServerManagedFieldOfACreateIsRefusedWith400(String field) {
    String key = newKey();

    ResponseEntity<String> response = create(body(key, ", \"" + field + "\": \"x\""));

    assertThat(response.getStatusCode().value()).isEqualTo(400);
    assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("BAD_REQUEST");
    assertThat(storedRows(key)).isZero();
  }

  @ParameterizedTest(name = "a create that carries {0} is stored as sent")
  @ValueSource(strings = {"etag", "attachment"})
  void aNameOutsideTheClosedListIsNotRefused(String field) {
    String key = newKey();

    ResponseEntity<String> response = create(body(key, ", \"" + field + "\": \"v1.0.0\""));

    assertThat(response.getStatusCode().value()).isEqualTo(201);
    assertThat(storedRows(key)).isEqualTo(1);
  }

  // --- ID-AC-002 (e): JSON types ------------------------------------------------------------

  @ParameterizedTest(name = "a create with {0} is 422")
  @ValueSource(
      strings = {
        "\"@type\": 1",
        "\"@type\": null",
        "\"@baseType\": []",
        "\"@schemaLocation\": {}",
        "\"isBundle\": \"false\"",
        "\"isBundle\": 0",
        "\"description\": null",
        "\"description\": 7",
        "\"expressionSpecification\": null",
        "\"targetEntitySchema\": null",
        "\"name\": null",
        "\"name\": 5"
      })
  void aFieldOfAnotherJsonTypeIsRefusedWith422(String member) {
    String key = newKey();

    ResponseEntity<String> response = create("{\"specKey\": \"" + key + "\", " + member + "}");

    assertThat(response.getStatusCode().value()).isEqualTo(422);
    assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("VALIDATION_FAILED");
    assertThat(storedRows(key)).isZero();
  }

  @ParameterizedTest(name = "a create with {0} is 201")
  @ValueSource(
      strings = {
        "\"@type\": \"IntentSpecification\"",
        "\"@baseType\": \"EntitySpecification\"",
        "\"@schemaLocation\": \"https://example.com/s.json\"",
        "\"isBundle\": true",
        "\"isBundle\": null",
        "\"description\": \"\""
      })
  void aFieldOfTheListedJsonTypeIsAccepted(String member) {
    String key = newKey();

    ResponseEntity<String> response = create(body(key, ", " + member));

    assertThat(response.getStatusCode().value()).isEqualTo(201);
    assertThat(storedRows(key)).isEqualTo(1);
  }

  // --- trimming by the Unicode White_Space property ------------------------------------------

  @ParameterizedTest(name = "a specKey of only U+{0} is 422 and nothing is stored")
  @ValueSource(strings = {"00A0", "0085", "2003", "3000", "2028"})
  void aSpecKeyOfOnlyWhiteSpaceIsNotUsable(String codePoint) {
    String blank = "\\u" + codePoint;

    ResponseEntity<String> response =
        create("{\"specKey\": \"" + blank + blank + "\", \"name\": \"Blank\"}");

    assertThat(response.getStatusCode().value()).isEqualTo(422);
    assertThat(readTree(response.getBody()).path("message").asText()).contains("specKey");
  }

  @ParameterizedTest(name = "a name of only U+{0} is 422")
  @ValueSource(strings = {"00A0", "2003", "3000"})
  void aNameOfOnlyWhiteSpaceIsBlank(String codePoint) {
    String key = newKey();

    ResponseEntity<String> response =
        create("{\"specKey\": \"" + key + "\", \"name\": \"\\u" + codePoint + "\"}");

    assertThat(response.getStatusCode().value()).isEqualTo(422);
    assertThat(storedRows(key)).isZero();
  }

  @ParameterizedTest(name = "a specKey wrapped in U+{0} is stored trimmed")
  @ValueSource(strings = {"00A0", "2003", "3000"})
  void aSpecKeyIsStoredTrimmedByTheWhiteSpaceSet(String codePoint) {
    String key = newKey();
    String pad = "\\u" + codePoint;

    ResponseEntity<String> response =
        create("{\"specKey\": \"" + pad + key + pad + "\", \"name\": \"Trim\"}");

    assertThat(response.getStatusCode().value()).isEqualTo(201);
    assertThat(readTree(response.getBody()).path("specKey").asText()).isEqualTo(key);
    assertThat(storedRows(key)).isEqualTo(1);
  }

  @ParameterizedTest(name = "a 256-character specKey padded with U+{0} is accepted")
  @ValueSource(strings = {"00A0", "3000"})
  void theLengthLimitCountsAfterTheWhiteSpaceTrim(String codePoint) {
    // 36 + 219 + 1 = 256 characters; the slug is the identifier alone, so it is short.
    String key = UUID.randomUUID() + "-".repeat(219) + "b";
    String pad = "\\u" + codePoint;

    ResponseEntity<String> ok =
        create("{\"specKey\": \"" + pad + key + pad + "\", \"name\": \"Len\"}");
    ResponseEntity<String> tooLong =
        create("{\"specKey\": \"" + pad + key + "c" + pad + "\", \"name\": \"Len\"}");

    assertThat(ok.getStatusCode().value()).isEqualTo(201);
    assertThat(tooLong.getStatusCode().value()).isEqualTo(422);
    assertThat(readTree(tooLong.getBody()).path("reason").asText()).isEqualTo("SPEC_KEY_TOO_LONG");
  }

  // --- ID-AC-103: U+0000 and unpaired surrogates ---------------------------------------------

  @ParameterizedTest(name = "a create with {0} in a body value is 422 and nothing is stored")
  @ValueSource(strings = {"\\u0000", "\\ud800", "a\\udc00b"})
  void aCharacterTheDatabaseCannotStoreIsRefusedAtAnyDepth(String text) {
    String key = newKey();

    ResponseEntity<String> deep =
        create(body(key, ", \"attachment\": [{\"a\": {\"b\": [\"x" + text + "y\"]}}]"));
    // The JSON parser is the first to see an unpaired surrogate in an attribute name; it is 422
    // too.
    ResponseEntity<String> inName = create(body(key, ", \"constraint\": {\"n" + text + "\": 1}"));

    assertThat(deep.getStatusCode().value()).isEqualTo(422);
    assertThat(inName.getStatusCode().value()).isEqualTo(422);
    assertThat(storedRows(key)).isZero();
  }

  @ParameterizedTest(name = "a specKey holding {0} is answered as one without a usable specKey")
  @ValueSource(strings = {"\\u0000", "\\ud800"})
  void aSpecKeyWithAnUnstorableCharacterIsNotUsable(String text) {
    ResponseEntity<String> response =
        create("{\"specKey\": \"k" + text + "k\", \"name\": \"Nul\"}");

    assertThat(response.getStatusCode().value()).isEqualTo(422);
    assertThat(readTree(response.getBody()).path("message").asText()).contains("specKey");
  }

  @ParameterizedTest(name = "a paired surrogate and the character {0} are stored")
  @ValueSource(strings = {"\\ud83d\\ude00", "\\u0001", "\\u2028"})
  void otherCharactersAreAccepted(String text) {
    String key = newKey();

    ResponseEntity<String> response = create(body(key, ", \"attachment\": [\"x" + text + "y\"]"));

    assertThat(response.getStatusCode().value()).isEqualTo(201);
  }

  // --- the exact case of the listed values (specification section 3.9) ------------------------

  @ParameterizedTest(name = "intentLayer {0} is 201 only in the listed case")
  @ValueSource(strings = {"BUSINESS", "SERVICE", "RESOURCE", "service", "Business", "resource"})
  void intentLayerIsMatchedExactly(String value) {
    String key = newKey();

    ResponseEntity<String> response = create(body(key, ", \"intentLayer\": \"" + value + "\""));

    assertThat(response.getStatusCode().value())
        .isEqualTo(value.equals(value.toUpperCase(java.util.Locale.ROOT)) ? 201 : 422);
    assertThat(storedRows(key)).isEqualTo(response.getStatusCode().value() == 201 ? 1 : 0);
  }

  @ParameterizedTest(name = "intentBehaviour {0} is 201 only in the listed case")
  @ValueSource(strings = {"REALTIME", "realtime", "Batch", "ASSURANCE"})
  void intentBehaviourCategoryIsMatchedExactly(String value) {
    String key = newKey();

    ResponseEntity<String> response =
        create(body(key, ", \"intentBehaviour\": {\"category\": \"" + value + "\"}"));

    assertThat(response.getStatusCode().value())
        .isEqualTo(value.equals(value.toUpperCase(java.util.Locale.ROOT)) ? 201 : 422);
  }

  // --- ID-AC-072: schemaHash form ------------------------------------------------------------

  @ParameterizedTest(name = "a create with schemaHash {0} is 422")
  @ValueSource(
      strings = {
        "sha256:abcdef",
        "sha256:0123456789ABCDEF0123456789abcdef0123456789abcdef0123456789abcdef",
        "sha256:REPLACE_WITH_PUBLISHED_SCHEMA_HASH"
      })
  void aSchemaHashInAnotherFormIsRefused(String hash) {
    String key = newKey();

    ResponseEntity<String> response = create(body(key, ", " + expression(hash)));

    assertThat(response.getStatusCode().value()).isEqualTo(422);
    assertThat(storedRows(key)).isZero();
  }

  @ParameterizedTest(name = "a create with a 64-character lower-case schemaHash is stored as sent")
  @ValueSource(strings = {HASH_64})
  void aSchemaHashOfTheExactFormIsStoredAsSent(String hash) {
    String key = newKey();

    ResponseEntity<String> response = create(body(key, ", " + expression(hash)));

    assertThat(response.getStatusCode().value()).isEqualTo(201);
    assertThat(
            readTree(response.getBody())
                .path("expressionSpecification")
                .path("schemaHash")
                .asText())
        .isEqualTo(hash);
  }

  private static String expression(String hash) {
    return "\"expressionSpecification\": {\"iri\": \"https://example.com/x\","
        + " \"expressionLanguage\": \"JSON\", \"schemaHash\": \""
        + hash
        + "\"}";
  }

  // --- ID-AC-002 (a), (b): a body that is not a JSON object is 400 at parse time --------------

  @ParameterizedTest(name = "a create whose body is {0} is 400")
  @ValueSource(strings = {"[]", "[{\"specKey\": \"k\"}]", "null", "\"text\"", "12", "true"})
  void aBodyThatIsNotAnObjectIsRefusedOnCreate(String body) {
    ResponseEntity<String> response = create(body);

    assertThat(response.getStatusCode().value()).isEqualTo(400);
    assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("BAD_REQUEST");
  }

  @ParameterizedTest(name = "a PUT on a DRAFT whose body is {0} is 400 and the draft is unchanged")
  @ValueSource(strings = {"[]", "null", "\"text\"", "12"})
  void aBodyThatIsNotAnObjectIsRefusedOnADraft(String body) {
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), newKey());

    ResponseEntity<String> response = put(draft.draftId(), draft.etag(), body);

    assertThat(response.getStatusCode().value()).isEqualTo(400);
    assertThat(get(draft.draftId()).getHeaders().getETag()).isEqualTo(draft.etag());
  }

  @ParameterizedTest(name = "a PUT on an ACTIVE record whose body is {0} is 400 (recorded choice)")
  @ValueSource(strings = {"[]", "null", "\"text\"", "12"})
  void aBodyThatIsNotAnObjectIsAnsweredAt400BeforeTheConflictOnAnActiveRecord(String body) {
    String key = newKey();
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), key);
    ActivatedSpecification active =
        activateDraft(FunctionalTestJwtSupport.devopsToken(), draft.draftId(), draft.etag(), key);

    ResponseEntity<String> response = put(draft.draftId(), active.etag(), body);

    assertThat(response.getStatusCode().value()).isEqualTo(400);
    assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("BAD_REQUEST");
  }

  private ResponseEntity<String> put(String draftId, String etag, String body) {
    HttpEntity<String> request =
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), etag, body);
    return restTemplate.exchange(
        url(SPEC_BASE + "/draft/" + draftId), HttpMethod.PUT, request, String.class);
  }

  private ResponseEntity<String> get(String draftId) {
    return restTemplate.exchange(
        url(SPEC_BASE + "/draft/" + draftId),
        HttpMethod.GET,
        withAuth(FunctionalTestJwtSupport.devopsToken()),
        String.class);
  }
}

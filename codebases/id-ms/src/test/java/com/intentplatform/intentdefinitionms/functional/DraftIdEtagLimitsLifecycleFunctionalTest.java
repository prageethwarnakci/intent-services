package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.intentplatform.intentdefinitionms.functional.support.SlugLengthSpecKeys;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.NaasMajorTrack;
import com.intentplatform.intentdefinitionms.persistence.NaasMajorTrackRepository;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import java.math.BigInteger;
import java.time.Instant;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Functional coverage for the length of a draft id and an ETag over real HTTP: a draft whose {@code
 * specKey} slug is accepted can be replaced, patched, activated and retired, and every ETag it is
 * given is returned and stored whole. The draft id is the slug plus 18 characters, and the ETag
 * after a write is the draft id, {@code -r} and 13 digits of revision time, so a slug of 96 to 110
 * characters gives an ETag of 129 to 143 characters. The refusal of a slug of 111 characters or
 * more is in {@link DraftIdEtagLimitsRefusalFunctionalTest}.
 */
class DraftIdEtagLimitsLifecycleFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final MediaType MERGE_PATCH = MediaType.valueOf("application/merge-patch+json");

  private static final int LONGEST_ACCEPTED_SLUG = 110;
  private static final int SHORTEST_SLUG_WITH_A_LONG_ETAG = 96;
  private static final int LONGEST_SLUG_WITH_A_SHORT_ETAG = 95;

  /** What follows the draft id in an ETag written after the create: {@code -r}, 13 digits. */
  private static final String REVISION_SUFFIX = "-r\\d{13}";

  @Autowired private IntentSpecificationRecordRepository repository;
  @Autowired private NaasMajorTrackRepository tracks;

  @Test
  void
      aDraftWithA110CharacterSlugCanBeReplacedPatchedActivatedAndRetiredWithTheEtagEachResponseReturned() {
    String specKey = SlugLengthSpecKeys.ofSlugLength('b', LONGEST_ACCEPTED_SLUG);

    ResponseEntity<String> created = create(specKey);
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String draftId = readTree(created.getBody()).path("draftId").asText();
    String specId = readTree(created.getBody()).path("id").asText();
    assertThat(draftId).as("the draft id of the longest accepted slug").hasSize(128);
    assertThat(unquoted(created.getHeaders().getETag())).isEqualTo(draftId);

    ResponseEntity<String> replaced =
        replace(draftId, created.getHeaders().getETag(), governedBody(specKey, "Replaced"));
    assertThat(replaced.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertEtagIsReturnedWholeAndStored(replaced, draftId);

    ResponseEntity<String> patched =
        patch(draftId, replaced.getHeaders().getETag(), "{\"description\":\"Patched\"}");
    assertThat(patched.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertEtagIsReturnedWholeAndStored(patched, draftId);

    ResponseEntity<String> activated =
        patch(draftId, patched.getHeaders().getETag(), "{\"lifecycleStatus\":\"ACTIVE\"}");
    assertThat(activated.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(activated.getBody()).contains("\"lifecycleStatus\":\"ACTIVE\"");
    assertEtagIsReturnedWholeAndStored(activated, draftId);

    ResponseEntity<String> retired = retire(specId, activated.getHeaders().getETag());
    assertThat(retired.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    // Retirement answers 204 without an ETag; the retired record carries the one to send.
    assertRetiredWithAWholeEtag(draftId);
  }

  @Test
  void aDraftWithA110CharacterSlugCanBeReplaced() {
    String specKey = SlugLengthSpecKeys.ofSlugLength('c', LONGEST_ACCEPTED_SLUG);
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);

    ResponseEntity<String> replaced =
        replace(draft.draftId(), draft.etag(), governedBody(specKey, "Replaced"));

    assertThat(replaced.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertEtagIsReturnedWholeAndStored(replaced, draft.draftId());
  }

  @Test
  void aDraftWithA110CharacterSlugCanBePatched() {
    String specKey = SlugLengthSpecKeys.ofSlugLength('d', LONGEST_ACCEPTED_SLUG);
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);

    ResponseEntity<String> patched =
        patch(draft.draftId(), draft.etag(), "{\"description\":\"Patched\"}");

    assertThat(patched.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertEtagIsReturnedWholeAndStored(patched, draft.draftId());
  }

  // The active row is written straight to the table so that this test reaches the retirement
  // however the activation of a draft with a slug this long behaves.
  @Test
  void anActiveSpecificationWithA110CharacterSlugCanBeRetired() {
    String specKey = SlugLengthSpecKeys.ofSlugLength('e', LONGEST_ACCEPTED_SLUG);
    String draftId = "id-draft-" + specKey + "-seeded01";
    IntentSpecificationRecord active = seedActive(specKey, draftId);

    try {
      ResponseEntity<String> retired = retire(active.getSpecId(), draftId);

      assertThat(retired.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
      assertRetiredWithAWholeEtag(draftId);
    } finally {
      repository.deleteById(draftId);
    }
  }

  // Activating a draft also writes an ETag on the version it supersedes: the draft id of that
  // version is as long as the new one, because both come from the same specKey.
  @Test
  void aPreviouslyActiveSpecificationWithA110CharacterSlugIsRetiredWhenALaterDraftIsActivated() {
    String specKey = SlugLengthSpecKeys.ofSlugLength('f', LONGEST_ACCEPTED_SLUG);
    String previousDraftId = "id-draft-" + specKey + "-seeded01";
    seedActive(specKey, previousDraftId);
    CreatedDraft later = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);

    try {
      ResponseEntity<String> activated =
          replace(later.draftId(), later.etag(), activationBody(specKey, "Later version"));

      assertThat(activated.getStatusCode()).isEqualTo(HttpStatus.OK);
      assertEtagIsReturnedWholeAndStored(activated, later.draftId());
      IntentSpecificationRecord previous = repository.findByDraftId(previousDraftId).orElseThrow();
      assertThat(previous.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.RETIRED);
      assertThat(previous.getEtag()).matches(Pattern.quote(previousDraftId) + REVISION_SUFFIX);
    } finally {
      repository.deleteById(previousDraftId);
    }
  }

  // Negative case: a request that really does not match the current ETag is still refused as
  // before, and the stored ETag is not touched.
  @Test
  void aStaleIfMatchOnADraftWithA110CharacterSlugIsStillRefusedWithPreconditionFailed() {
    String specKey = SlugLengthSpecKeys.ofSlugLength('g', LONGEST_ACCEPTED_SLUG);
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);

    ResponseEntity<String> response =
        replace(draft.draftId(), "\"deliberately-stale\"", governedBody(specKey, "Never applied"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
    assertThat(response.getBody()).contains("\"code\":\"PRECONDITION_FAILED\"");
    assertThat(response.getBody()).contains("\"reason\":\"ETAG_MISMATCH\"");
    assertThat(storedEtag(draft.draftId())).isEqualTo(draft.draftId());
  }

  @Test
  void aDraftWithA96CharacterSlugCanBeActivatedWithTheEtagTheCreateReturned() {
    assertActivatesWithTheEtagTheCreateReturned(
        SlugLengthSpecKeys.ofSlugLength('h', SHORTEST_SLUG_WITH_A_LONG_ETAG));
  }

  // Control: the longest slug whose ETag after a write has always fitted the column.
  @Test
  void aDraftWithA95CharacterSlugCanBeActivatedWithTheEtagTheCreateReturned() {
    assertActivatesWithTheEtagTheCreateReturned(
        SlugLengthSpecKeys.ofSlugLength('j', LONGEST_SLUG_WITH_A_SHORT_ETAG));
  }

  private void assertActivatesWithTheEtagTheCreateReturned(String specKey) {
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);

    ResponseEntity<String> activated =
        replace(draft.draftId(), draft.etag(), activationBody(specKey, "Activated"));

    assertThat(activated.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(activated.getBody()).contains("\"lifecycleStatus\":\"ACTIVE\"");
    assertEtagIsReturnedWholeAndStored(activated, draft.draftId());
  }

  private void assertEtagIsReturnedWholeAndStored(ResponseEntity<String> response, String draftId) {
    String returned = unquoted(response.getHeaders().getETag());
    assertThat(returned)
        .as("the ETag header: the draft id, -r and 13 digits")
        .matches(Pattern.quote(draftId) + REVISION_SUFFIX);
    assertThat(storedEtag(draftId)).as("the stored ETag").isEqualTo(returned);
  }

  private void assertRetiredWithAWholeEtag(String draftId) {
    IntentSpecificationRecord retired = repository.findByDraftId(draftId).orElseThrow();
    assertThat(retired.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.RETIRED);
    assertThat(retired.getEtag()).matches(Pattern.quote(draftId) + REVISION_SUFFIX);
  }

  private String storedEtag(String draftId) {
    return repository.findByDraftId(draftId).orElseThrow().getEtag();
  }

  private IntentSpecificationRecord seedActive(String specKey, String draftId) {
    String specId = "ispec-" + specKey;
    tracks.save(
        new NaasMajorTrack(specId, specKey, NaasFixtures.naasIdFor(specKey), BigInteger.ONE));
    return repository.save(
        new IntentSpecificationRecord(
            specId,
            specKey,
            draftId,
            "1.1",
            SpecificationLifecycleStatus.ACTIVE,
            specId,
            draftId,
            "{\"name\":\"Seeded active\",\"lifecycleStatus\":\"ACTIVE\",\"version\":\"1.1\"}",
            Instant.parse("2026-07-10T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor(specKey),
            BigInteger.ONE));
  }

  private ResponseEntity<String> create(String specKey) {
    HttpEntity<String> request =
        withAuth(
            FunctionalTestJwtSupport.devopsToken(),
            "{\"specKey\": \"" + specKey + "\", \"name\": \"Draft Id Etag Limits\"}");
    return restTemplate.exchange(url(SPEC_BASE), HttpMethod.POST, request, String.class);
  }

  private ResponseEntity<String> replace(String draftId, String ifMatch, String body) {
    HttpEntity<String> request =
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), ifMatch, body);
    return restTemplate.exchange(
        url(SPEC_BASE + "/draft/" + draftId), HttpMethod.PUT, request, String.class);
  }

  private ResponseEntity<String> patch(String draftId, String ifMatch, String body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.setContentType(MERGE_PATCH);
    headers.set(HttpHeaders.IF_MATCH, ifMatch);
    return restTemplate.exchange(
        url(SPEC_BASE + "/draft/" + draftId),
        HttpMethod.PATCH,
        new HttpEntity<>(body, headers),
        String.class);
  }

  private ResponseEntity<String> retire(String specId, String ifMatch) {
    HttpEntity<Void> request = withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), ifMatch);
    return restTemplate.exchange(
        url(SPEC_BASE + "/" + specId), HttpMethod.DELETE, request, String.class);
  }

  /** A full replacement carrying the fields an activation needs, still in the DRAFT state. */
  private String governedBody(String specKey, String name) {
    return """
        {
          "specKey": "%s",
          "name": "%s",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {
            "expressionLanguage": "JSON-LD",
            "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
          },
          "targetEntitySchema": {
            "@schemaLocation": "https://ime.example.com/schema.json",
            "schemaHash": "sha256:abcdef"
          }
        }
        """
        .formatted(specKey, name);
  }

  private String activationBody(String specKey, String name) {
    return ((ObjectNode) readTree(governedBody(specKey, name)))
        .put("lifecycleStatus", "ACTIVE")
        .toString();
  }

  private static String unquoted(String etag) {
    return etag == null ? null : etag.replace("\"", "");
  }
}

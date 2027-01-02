package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Functional coverage for activation (via {@code PUT}/{@code PATCH} on the draft candidate route),
 * restricted to {@code devops}.
 */
class ActivationFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private IntentSpecificationRecordRepository repository;
  @Autowired private NaasMajorTrackRepository tracks;

  @Test
  void devopsCallerActivatesDraftSuccessfully() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-activation-success");

    ActivatedSpecification activated =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(),
            draft.draftId(),
            draft.etag(),
            "functional-activation-success");

    assertThat(activated.specId()).isNotBlank();
    assertThat(activated.version()).isNotBlank();
    assertThat(activated.etag()).isNotBlank();

    // The returned ETag is the value required for the next If-Match.
    HttpEntity<Void> retrieve = withAuth(FunctionalTestJwtSupport.devopsToken());
    ResponseEntity<String> retrieved =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + activated.specId()), HttpMethod.GET, retrieve, String.class);
    assertThat(retrieved.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(retrieved.getBody()).contains("\"lifecycleStatus\":\"ACTIVE\"");
  }

  @Test
  void busopsCallerIsRejected() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.busopsToken(), "functional-activation-busops");

    HttpEntity<String> request =
        withAuthAndIfMatch(
            FunctionalTestJwtSupport.busopsToken(),
            draft.etag(),
            """
            {
              "specKey": "functional-activation-busops",
              "name": "Functional Activation Busops",
              "lifecycleStatus": "ACTIVE"
            }
            """);
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.PUT, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void missingIfMatchIsRejected() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-activation-no-if-match");

    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.setContentType(MediaType.APPLICATION_JSON);
    HttpEntity<String> request =
        new HttpEntity<>(
            """
            {
              "specKey": "functional-activation-no-if-match",
              "name": "Functional Activation No If-Match",
              "lifecycleStatus": "ACTIVE"
            }
            """,
            headers);
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.PUT, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_REQUIRED);
  }

  @Test
  void concurrentActivationDoesNotCreateDuplicateActiveVersions() {
    // A specKey whose only history is a RETIRED row has a fully retired track: a new create must
    // use a new naasId and the next major, and it opens a new track with its own id. Two drafts of
    // that track never leave two ACTIVE rows, and a draft of a further major cannot be activated
    // while the new track is ACTIVE.
    String specKey = "functional-activation-conflict";
    String historyId = "ispec-functional-activation-conflict-history";
    tracks.save(
        new NaasMajorTrack(historyId, specKey, NaasFixtures.naasIdFor(specKey), BigInteger.ONE));
    repository.save(
        new IntentSpecificationRecord(
            historyId,
            specKey,
            "draft-functional-activation-conflict-history",
            "v1.0.0",
            SpecificationLifecycleStatus.RETIRED,
            historyId,
            "etag-functional-activation-conflict-history",
            "{\"name\":\"Retired history\"}",
            Instant.parse("2026-07-10T00:00:00Z"),
            Instant.parse("2026-07-11T00:00:00Z"),
            NaasFixtures.naasIdFor(specKey),
            BigInteger.ONE));

    ResponseEntity<String> firstCreate = createGovernedDraft(governedPayload(specKey));
    ResponseEntity<String> secondCreate = createGovernedDraft(governedPayload(specKey));
    assertThat(firstCreate.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(secondCreate.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String trackId = readTree(firstCreate.getBody()).path("id").asText();
    assertThat(trackId).isNotEqualTo(historyId);
    assertThat(readTree(secondCreate.getBody()).path("id").asText()).isEqualTo(trackId);
    assertThat(readTree(firstCreate.getBody()).path("naasMajorVersion").asInt()).isEqualTo(2);
    String firstVersion = readTree(firstCreate.getBody()).path("version").asText();
    String secondVersion = readTree(secondCreate.getBody()).path("version").asText();
    assertThat(firstVersion).isEqualTo("v2.0.0");
    assertThat(secondVersion).isNotEqualTo(firstVersion);
    String firstDraftId = readTree(firstCreate.getBody()).path("draftId").asText();
    String secondDraftId = readTree(secondCreate.getBody()).path("draftId").asText();

    ResponseEntity<String> firstActivation =
        patchLifecycleStatusActive(firstDraftId, firstCreate.getHeaders().getETag());
    assertThat(firstActivation.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(firstActivation.getBody()).path("version").asText())
        .isEqualTo(firstVersion);

    ResponseEntity<String> secondActivation =
        patchLifecycleStatusActive(secondDraftId, secondCreate.getHeaders().getETag());
    assertThat(secondActivation.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(secondActivation.getBody()).path("version").asText())
        .isEqualTo(secondVersion);
    assertThat(repository.findByDraftId(firstDraftId).orElseThrow().getLifecycleStatus())
        .isEqualTo(SpecificationLifecycleStatus.RETIRED);
    assertThat(repository.findByDraftId(secondDraftId).orElseThrow().getLifecycleStatus())
        .isEqualTo(SpecificationLifecycleStatus.ACTIVE);

    ResponseEntity<String> thirdMajor =
        createGovernedDraft(governedPayload(specKey, NaasFixtures.naasIdFor(specKey, 3), "v3.0.0"));
    assertThat(thirdMajor.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    ResponseEntity<String> thirdActivation =
        patchLifecycleStatusActive(
            readTree(thirdMajor.getBody()).path("draftId").asText(),
            thirdMajor.getHeaders().getETag());
    assertThat(thirdActivation.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(thirdActivation.getBody()).contains("\"code\":\"VERSION_CONFLICT\"");
    // The stale-lineage conflict has its own reason, distinct from the generic VERSION_CONFLICT
    // reason returned by the unique-constraint backstop.
    assertThat(thirdActivation.getBody())
        .contains("\"reason\":\"SPEC_KEY_ACTIVE_LINEAGE_CONFLICT\"");
  }

  @Test
  void independentDraftsSharingAnUnactivatedSpecIdCanEachActivateInSequence() {
    // Fresh-specKey coverage the sibling concurrentActivationDoesNotCreateDuplicateActiveVersions
    // test deliberately does not exercise (see that test's comment): here there is no prior
    // ACTIVE/RETIRED history for the specKey, so resolveSpecId() hands out the same deterministic
    // "ispec-" + slugify(specKey) id to every DRAFT row created before any of them is activated or
    // retired. Draft A and Draft B below are two independently-created, content-unrelated drafts
    // for the same fresh specKey, created before either is activated, and they therefore collide
    // on the same specId despite having different draftIds and no real lineage relationship to one
    // another. This is intentional per the source specification: creation order has no bearing on
    // which draft may legitimately become the active version. Whichever draft activates first
    // keeps the version set at create; a different, independently-created draft sharing the same
    // specId may still activate afterwards and correctly supersede it with its own version,
    // retiring the previous ACTIVE draft as ordinary versioning -- this is normal supersession, not
    // a conflict.
    String specKey = "functional-activation-draft-id-collision";

    String draftAPayload =
        """
        {
          "specKey": "%s",
          "name": "Draft A - unrelated content",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {
            "expressionLanguage": "JSON-LD",
            "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/draft-a-v2.0.0/draft-a/draft-a.v2.0.0.expression.schema.json"
          },
          "targetEntitySchema": {
            "@schemaLocation": "https://ime.example.com/draft-a-schema.json"
          }
        }
        """
            .formatted(specKey);
    String draftBPayload =
        """
        {
          "specKey": "%s",
          "name": "Draft B - unrelated content",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {
            "expressionLanguage": "JSON-LD",
            "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/draft-b-v2.0.0/draft-b/draft-b.v2.0.0.expression.schema.json"
          },
          "targetEntitySchema": {
            "@schemaLocation": "https://ime.example.com/draft-b-schema.json"
          }
        }
        """
            .formatted(specKey);

    ResponseEntity<String> draftACreate = createGovernedDraft(draftAPayload);
    ResponseEntity<String> draftBCreate = createGovernedDraft(draftBPayload);
    assertThat(draftACreate.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(draftBCreate.getStatusCode()).isEqualTo(HttpStatus.CREATED);

    String draftASpecId = readTree(draftACreate.getBody()).path("id").asText();
    String draftBSpecId = readTree(draftBCreate.getBody()).path("id").asText();
    String draftADraftId = readTree(draftACreate.getBody()).path("draftId").asText();
    String draftBDraftId = readTree(draftBCreate.getBody()).path("draftId").asText();

    // Sanity check documenting the shared-id mechanism: two unrelated drafts for the same fresh
    // specKey are assigned the same specId but different draftIds.
    assertThat(draftBSpecId).isEqualTo(draftASpecId);
    assertThat(draftBDraftId).isNotEqualTo(draftADraftId);

    ResponseEntity<String> draftAActivation =
        patchLifecycleStatusActive(draftADraftId, draftACreate.getHeaders().getETag());
    assertThat(draftAActivation.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(draftAActivation.getBody()).path("version").asText())
        .as("activation keeps the version set at create")
        .isEqualTo(readTree(draftACreate.getBody()).path("version").asText());

    ResponseEntity<String> draftBActivation =
        patchLifecycleStatusActive(draftBDraftId, draftBCreate.getHeaders().getETag());

    // Correct behaviour: Draft B has no real lineage relationship to Draft A, but that does not
    // matter -- any draft sharing the specId may activate at any time and simply becomes the new
    // version, superseding whatever was previously ACTIVE for that specKey.
    assertThat(draftBActivation.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(draftBActivation.getBody()).path("version").asText())
        .isEqualTo(readTree(draftBCreate.getBody()).path("version").asText());

    // Draft A must now be correctly retired as a side effect of Draft B's activation.
    IntentSpecificationRecord persistedDraftA =
        repository.findByDraftId(draftADraftId).orElseThrow();
    assertThat(persistedDraftA.getLifecycleStatus())
        .isEqualTo(SpecificationLifecycleStatus.RETIRED);
  }

  /**
   * Interim activation under the major-track model: the version set at create is kept, the NaaS
   * stage becomes Active, and nothing is derived.
   */
  @Test
  void activationKeepsTheVersionSetAtCreateAndSetsTheNaasStageToActive() {
    String specKey = "functional-activation-keeps-version";
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    IntentSpecificationRecord before = repository.findByDraftId(draft.draftId()).orElseThrow();
    String storedVersion = before.getVersion();
    assertThat(storedVersion).matches("v\\d+\\.\\d+\\.\\d+");
    assertThat(before.getNaasLifecycleStatus()).isEqualTo("In Study");

    ActivatedSpecification activated =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(), draft.draftId(), draft.etag(), specKey);

    assertThat(activated.version()).isEqualTo(storedVersion);
    IntentSpecificationRecord after = repository.findByDraftId(draft.draftId()).orElseThrow();
    assertThat(after.getVersion()).isEqualTo(storedVersion);
    assertThat(after.getNaasLifecycleStatus()).isEqualTo("Active");
    assertThat(after.getNaasId()).isEqualTo(before.getNaasId());
    assertThat(after.getNaasMajorVersion()).isEqualTo(before.getNaasMajorVersion());
    assertThat(after.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.ACTIVE);

    ResponseEntity<String> retrieved =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + activated.specId()),
            HttpMethod.GET,
            withAuth(FunctionalTestJwtSupport.devopsToken()),
            String.class);
    assertThat(retrieved.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(retrieved.getBody()).path("version").asText()).isEqualTo(storedVersion);
    assertThat(readTree(retrieved.getBody()).path("naasLifecycleStatus").asText())
        .isEqualTo("Active");
  }

  @Test
  void theActivationResponseShowsTheStoredVersionAndTheActiveNaasStage() {
    String specKey = "functional-activation-response-shape";
    ResponseEntity<String> created =
        createGovernedDraft(
            """
            {
              "specKey": "%s",
              "name": "Response shape",
              "specCharacteristic": [{"id": "context", "name": "context"}],
              "expressionSpecification": {
                "expressionLanguage": "JSON-LD",
                "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
              },
              "targetEntitySchema": {"@schemaLocation": "https://ime.example.com/schema.json"}
            }
            """
                .formatted(specKey));
    String draftId = readTree(created.getBody()).path("draftId").asText();
    String createdVersion = readTree(created.getBody()).path("version").asText();

    ResponseEntity<String> activation =
        patchLifecycleStatusActive(draftId, created.getHeaders().getETag());

    assertThat(activation.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(activation.getBody()).path("version").asText()).isEqualTo(createdVersion);
    assertThat(readTree(activation.getBody()).path("naasLifecycleStatus").asText())
        .isEqualTo("Active");
    assertThat(readTree(activation.getBody()).path("naasId").asText())
        .isEqualTo(readTree(created.getBody()).path("naasId").asText());
  }

  @Test
  void aSecondMajorCannotBeActivatedWhileAnotherMajorOfTheSpecKeyIsActive() {
    String specKey = "functional-activation-second-major";
    CreatedDraft first = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    activateDraft(FunctionalTestJwtSupport.devopsToken(), first.draftId(), first.etag(), specKey);

    IntentSpecificationRecord firstRow = repository.findByDraftId(first.draftId()).orElseThrow();
    int nextMajor = firstRow.getNaasMajorVersion().intValueExact() + 1;
    ResponseEntity<String> created =
        createGovernedDraft(
            """
            {
              "specKey": "%s",
              "name": "Second major",
              "naasId": "%s",
              "version": "v%d.0.0",
              "specCharacteristic": [{"id": "context", "name": "context"}],
              "expressionSpecification": {
                "expressionLanguage": "JSON-LD",
                "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
              },
              "targetEntitySchema": {"@schemaLocation": "https://ime.example.com/schema.json"}
            }
            """
                .formatted(specKey, NaasFixtures.naasIdFor(specKey, nextMajor), nextMajor));
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String secondDraftId = readTree(created.getBody()).path("draftId").asText();

    ResponseEntity<String> activation =
        patchLifecycleStatusActive(secondDraftId, created.getHeaders().getETag());

    assertThat(activation.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(activation.getBody()).contains("\"reason\":\"SPEC_KEY_ACTIVE_LINEAGE_CONFLICT\"");
    IntentSpecificationRecord second = repository.findByDraftId(secondDraftId).orElseThrow();
    assertThat(second.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.DRAFT);
    assertThat(second.getNaasLifecycleStatus()).isEqualTo("In Study");
  }

  private static String governedPayload(String specKey) {
    return governedPayload(specKey, null, null);
  }

  private static String governedPayload(String specKey, String naasId, String version) {
    String naas =
        naasId == null ? "" : "\"naasId\": \"" + naasId + "\", \"version\": \"" + version + "\",";
    return """
        {
          "specKey": "%s",
          %s
          "name": "Functional Activation Conflict",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {
            "expressionLanguage": "JSON-LD",
            "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
          },
          "targetEntitySchema": {
            "@schemaLocation": "https://ime.example.com/schema.json"
          }
        }
        """
        .formatted(specKey, naas);
  }

  private ResponseEntity<String> createGovernedDraft(String payload) {
    HttpEntity<String> request = withAuth(FunctionalTestJwtSupport.devopsToken(), payload);
    return restTemplate.exchange(url(SPEC_BASE), HttpMethod.POST, request, String.class);
  }

  private ResponseEntity<String> patchLifecycleStatusActive(String draftId, String ifMatch) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.setContentType(MediaType.valueOf("application/merge-patch+json"));
    headers.set(HttpHeaders.IF_MATCH, ifMatch);
    HttpEntity<String> request = new HttpEntity<>("{\"lifecycleStatus\":\"ACTIVE\"}", headers);
    return restTemplate.exchange(
        url(SPEC_BASE + "/draft/" + draftId), HttpMethod.PATCH, request, String.class);
  }
}

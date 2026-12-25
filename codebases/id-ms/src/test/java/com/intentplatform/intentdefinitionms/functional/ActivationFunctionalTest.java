package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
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
    // Mirrors
    // IntentSpecificationControllerTest#retiredOnlyLineageCannotProduceTwoActiveIdsForOneSpecKey:
    // a pre-existing RETIRED-only lineage for this specKey is what makes the second activation's
    // conflict reachable through the real create flow (a fresh specKey with no prior history
    // reuses one shared specId across both drafts and the second activation would just supersede
    // the first rather than conflict).
    String specKey = "functional-activation-conflict";
    repository.save(
        new IntentSpecificationRecord(
            "ispec-functional-activation-conflict-history",
            specKey,
            "draft-functional-activation-conflict-history",
            "1",
            SpecificationLifecycleStatus.RETIRED,
            "ispec-functional-activation-conflict-history",
            "etag-functional-activation-conflict-history",
            "{\"name\":\"Retired history\"}",
            Instant.parse("2026-07-10T00:00:00Z"),
            Instant.parse("2026-07-11T00:00:00Z")));

    String governedPayload =
        """
        {
          "specKey": "%s",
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
            .formatted(specKey);

    ResponseEntity<String> firstCreate = createGovernedDraft(governedPayload);
    ResponseEntity<String> secondCreate = createGovernedDraft(governedPayload);
    String firstDraftId = readTree(firstCreate.getBody()).path("draftId").asText();
    String secondDraftId = readTree(secondCreate.getBody()).path("draftId").asText();

    ResponseEntity<String> firstActivation =
        patchLifecycleStatusActive(firstDraftId, firstCreate.getHeaders().getETag());
    assertThat(firstActivation.getStatusCode()).isEqualTo(HttpStatus.OK);

    ResponseEntity<String> secondActivation =
        patchLifecycleStatusActive(secondDraftId, secondCreate.getHeaders().getETag());
    assertThat(secondActivation.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(secondActivation.getBody()).contains("\"code\":\"VERSION_CONFLICT\"");
    // Gap 6 decision 10: the stale-lineage conflict has its own reason, distinct from the generic
    // VERSION_CONFLICT reason returned by the unique-constraint backstop.
    assertThat(secondActivation.getBody())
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
    // becomes version 1.1; a different, independently-created draft sharing the same specId may
    // still activate afterwards and correctly supersede it as version 1.2, retiring the previous
    // ACTIVE draft as ordinary versioning -- this is normal supersession, not a conflict.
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
    assertThat(readTree(draftAActivation.getBody()).path("version").asText()).isEqualTo("1.1");

    ResponseEntity<String> draftBActivation =
        patchLifecycleStatusActive(draftBDraftId, draftBCreate.getHeaders().getETag());

    // Correct behaviour: Draft B has no real lineage relationship to Draft A, but that does not
    // matter -- any draft sharing the specId may activate at any time and simply becomes the new
    // version, superseding whatever was previously ACTIVE for that specKey.
    assertThat(draftBActivation.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(draftBActivation.getBody()).path("version").asText()).isEqualTo("1.2");

    // Draft A must now be correctly retired as a side effect of Draft B's activation.
    IntentSpecificationRecord persistedDraftA =
        repository.findByDraftId(draftADraftId).orElseThrow();
    assertThat(persistedDraftA.getLifecycleStatus())
        .isEqualTo(SpecificationLifecycleStatus.RETIRED);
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

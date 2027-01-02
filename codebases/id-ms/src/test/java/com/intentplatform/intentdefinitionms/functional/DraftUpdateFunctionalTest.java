package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Functional coverage for {@code PUT}/{@code PATCH
 * /intentManagement/v5/intentSpecification/draft/{draftId}}, including the {@code lifecycleStatus}
 * field-level authorisation exception.
 */
class DraftUpdateFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private IntentSpecificationRecordRepository repository;

  @Test
  void authorisedCallerUpdatesDraftSuccessfullyWithoutLifecycleStatus() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.busopsToken(), "functional-update-ok");

    HttpEntity<String> request =
        withAuthAndIfMatch(
            FunctionalTestJwtSupport.busopsToken(),
            draft.etag(),
            """
            {
              "specKey": "functional-update-ok",
              "name": "Functional Update Ok Renamed"
            }
            """);
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.PUT, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    assertThat(response.getBody()).contains("Functional Update Ok Renamed");
  }

  @Test
  void busopsCallerIsRejectedWhenLifecycleStatusIsPresent() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.busopsToken(), "functional-update-busops-lifecycle");

    HttpEntity<String> request =
        withAuthAndIfMatch(
            FunctionalTestJwtSupport.busopsToken(),
            draft.etag(),
            """
            {
              "specKey": "functional-update-busops-lifecycle",
              "name": "Functional Update Busops Lifecycle",
              "lifecycleStatus": "ACTIVE"
            }
            """);
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.PUT, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void busopsCallerIsRejectedWhenLifecycleStatusIsResubmittedAsNoOp() {
    CreatedDraft draft =
        createDraft(
            FunctionalTestJwtSupport.busopsToken(), "functional-update-busops-noop-lifecycle");

    HttpEntity<String> request =
        withAuthAndIfMatch(
            FunctionalTestJwtSupport.busopsToken(),
            draft.etag(),
            """
            {
              "specKey": "functional-update-busops-noop-lifecycle",
              "name": "Functional Test Spec",
              "lifecycleStatus": "DRAFT"
            }
            """);
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.PUT, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void busopsCallerIsRejectedWhenLifecycleStatusIsResubmittedAsNoOpViaPatch() {
    CreatedDraft draft =
        createDraft(
            FunctionalTestJwtSupport.busopsToken(),
            "functional-update-busops-noop-lifecycle-patch");

    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.busopsToken());
    headers.set(HttpHeaders.IF_MATCH, draft.etag());
    headers.setContentType(MediaType.valueOf("application/merge-patch+json"));
    HttpEntity<String> request = new HttpEntity<>("{\"lifecycleStatus\": \"DRAFT\"}", headers);
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.PATCH, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void devopsCallerSucceedsWhenLifecycleStatusIsResubmittedWithNoChange() {
    CreatedDraft draft =
        createDraft(
            FunctionalTestJwtSupport.devopsToken(), "functional-update-devops-noop-lifecycle");

    HttpEntity<String> request =
        withAuthAndIfMatch(
            FunctionalTestJwtSupport.devopsToken(),
            draft.etag(),
            """
            {
              "specKey": "functional-update-devops-noop-lifecycle",
              "name": "Functional Test Spec",
              "lifecycleStatus": "DRAFT"
            }
            """);
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.PUT, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).contains("\"lifecycleStatus\":\"DRAFT\"");
    // A resubmission that changes nothing is still a write: the ETag is new (ID-AC-099).
    assertThat(response.getHeaders().getETag()).isNotEqualTo(draft.etag());
  }

  @Test
  void devopsCallerSucceedsWithLifecycleStatus() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-update-devops-lifecycle");

    ActivatedSpecification activated =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(),
            draft.draftId(),
            draft.etag(),
            "functional-update-devops-lifecycle");

    assertThat(activated.specId()).isNotBlank();
  }

  @Test
  void devopsCallerSucceedsWithoutLifecycleStatus() {
    CreatedDraft draft =
        createDraft(
            FunctionalTestJwtSupport.devopsToken(), "functional-update-devops-no-lifecycle");

    HttpEntity<String> request =
        withAuthAndIfMatch(
            FunctionalTestJwtSupport.devopsToken(),
            draft.etag(),
            """
            {
              "specKey": "functional-update-devops-no-lifecycle",
              "name": "Functional Update Devops No Lifecycle Renamed"
            }
            """);
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.PUT, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).contains("Functional Update Devops No Lifecycle Renamed");
    assertThat(response.getBody()).contains("\"lifecycleStatus\":\"DRAFT\"");
  }

  @Test
  void callerWithoutBusopsOrDevopsIsRejected() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.busopsToken(), "functional-update-negative");

    HttpEntity<String> request =
        withAuthAndIfMatch(
            FunctionalTestJwtSupport.negativeToken(),
            draft.etag(),
            """
            {
              "specKey": "functional-update-negative",
              "name": "Functional Update Negative"
            }
            """);
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.PUT, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void staleIfMatchIsRejected() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-update-stale");

    HttpEntity<String> request =
        withAuthAndIfMatch(
            FunctionalTestJwtSupport.devopsToken(),
            "\"deliberately-stale\"",
            """
            {
              "specKey": "functional-update-stale",
              "name": "Functional Update Stale"
            }
            """);
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.PUT, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
  }

  // ID-AC-018 / specification 11.4 rows 7 and 8: the draft-mutation checks run before the
  // activation-body check, and a PATCH activation carrying any other field is a 409.

  @Test
  void patchActivationWithAServerManagedFieldIsBadRequestAndLeavesTheDraftUnchanged_IdAc018() {
    for (String managedField : new String[] {"\"_links\": {}"}) {
      String specKey = "functional-patch-managed-" + (managedField.startsWith("\"v") ? "v" : "l");
      CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
      IntentSpecificationRecord before = repository.findByDraftId(draft.draftId()).orElseThrow();

      ResponseEntity<String> response =
          patch(draft, "{\"lifecycleStatus\": \"ACTIVE\", " + managedField + "}");

      assertThat(response.getStatusCode()).as(managedField).isEqualTo(HttpStatus.BAD_REQUEST);
      assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("BAD_REQUEST");
      assertUnchanged(draft, before);
    }
  }

  @Test
  void patchActivationWithAVersionIsAConflictAndLeavesTheDraftUnchanged_IdAc018() {
    // A version is not a server-managed field: in an activation PATCH it counts as any other
    // field besides lifecycleStatus (specification section 11.4).
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-patch-managed-version");
    IntentSpecificationRecord before = repository.findByDraftId(draft.draftId()).orElseThrow();

    ResponseEntity<String> response =
        patch(draft, "{\"lifecycleStatus\": \"ACTIVE\", \"version\": \"1.9\"}");

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(readTree(response.getBody()).path("code").asText())
        .isEqualTo("INVALID_LIFECYCLE_TRANSITION");
    assertUnchanged(draft, before);
  }

  @Test
  void patchActivationWithTheStoredSpecKeyIsAConflictAndLeavesTheDraftUnchanged_IdAc018() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-patch-same-speckey");
    IntentSpecificationRecord before = repository.findByDraftId(draft.draftId()).orElseThrow();

    ResponseEntity<String> response =
        patch(
            draft,
            "{\"lifecycleStatus\": \"ACTIVE\", \"specKey\": \"functional-patch-same-speckey\"}");

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(readTree(response.getBody()).path("code").asText())
        .isEqualTo("INVALID_LIFECYCLE_TRANSITION");
    assertThat(readTree(response.getBody()).path("reason").asText())
        .isEqualTo("INTENT_SPECIFICATION_ACTIVATION_NOT_ALLOWED");
    assertUnchanged(draft, before);
  }

  @Test
  void patchActivationWithADifferentSpecKeyIsBadRequestAndLeavesTheDraftUnchanged_IdAc018() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-patch-other-speckey");
    IntentSpecificationRecord before = repository.findByDraftId(draft.draftId()).orElseThrow();

    ResponseEntity<String> response =
        patch(
            draft,
            "{\"lifecycleStatus\": \"ACTIVE\", \"specKey\": \"functional-patch-another-key\"}");

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("BAD_REQUEST");
    assertUnchanged(draft, before);
  }

  private ResponseEntity<String> patch(CreatedDraft draft, String body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, draft.etag());
    headers.setContentType(MediaType.valueOf("application/merge-patch+json"));
    return restTemplate.exchange(
        url(SPEC_BASE + "/draft/" + draft.draftId()),
        HttpMethod.PATCH,
        new HttpEntity<>(body, headers),
        String.class);
  }

  private void assertUnchanged(CreatedDraft draft, IntentSpecificationRecord before) {
    IntentSpecificationRecord after = repository.findByDraftId(draft.draftId()).orElseThrow();
    assertThat(after.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.DRAFT);
    assertThat(after.getEtag()).isEqualTo(before.getEtag());
    assertThat(after.getResourceBody()).isEqualTo(before.getResourceBody());
    // A DRAFT carries the version set at create; a refused activation leaves it, and the NaaS
    // stage, as they were.
    assertThat(after.getVersion()).isEqualTo(before.getVersion()).isNotBlank();
    assertThat(after.getNaasLifecycleStatus()).isEqualTo(before.getNaasLifecycleStatus());
  }
}

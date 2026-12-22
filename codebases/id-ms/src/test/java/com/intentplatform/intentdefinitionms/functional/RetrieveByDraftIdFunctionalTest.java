package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * Functional coverage for {@code GET /intentManagement/v5/intentSpecification/draft/{draftId}},
 * across both its pre-activation (mutable draft) and post-activation (read-only provenance) states.
 */
class RetrieveByDraftIdFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  @Test
  void draftCandidateIsReturnedBeforeActivation() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.busopsToken(), "functional-draft-pre-activation");

    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.busopsToken());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.GET, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).contains("\"lifecycleStatus\":\"DRAFT\"");
  }

  @Test
  void officialVersionIsReturnedAfterActivation() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-draft-post-activation");
    activateDraft(
        FunctionalTestJwtSupport.devopsToken(),
        draft.draftId(),
        draft.etag(),
        "functional-draft-post-activation");

    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.busopsToken());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.GET, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).contains("\"lifecycleStatus\":\"ACTIVE\"");
  }

  @Test
  void callerWithoutBusopsOrDevopsIsRejected() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.busopsToken(), "functional-draft-negative");

    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.negativeToken());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.GET, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void missingDraftIdReturnsNotFound() {
    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.devopsToken());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/does-not-exist"), HttpMethod.GET, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }
}

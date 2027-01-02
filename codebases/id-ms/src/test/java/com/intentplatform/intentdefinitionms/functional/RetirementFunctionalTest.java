package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import java.math.BigInteger;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * Functional coverage for retirement ({@code DELETE
 * /intentManagement/v5/intentSpecification/{id}}), restricted to {@code devops}.
 */
class RetirementFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private IntentSpecificationRecordRepository repository;

  @Test
  void devopsCallerRetiresActiveSpecificationSuccessfully() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-retire-ok");
    ActivatedSpecification active =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(),
            draft.draftId(),
            draft.etag(),
            "functional-retire-ok");

    HttpEntity<Void> request =
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), active.etag());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + active.specId()), HttpMethod.DELETE, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

    // GET /{id} without an explicit ?version= only resolves ACTIVE records (ID-AC-004: only an
    // active specification version is returned as usable) -- verify the historical record is
    // still available via the draft provenance route instead.
    HttpEntity<Void> retrieve = withAuth(FunctionalTestJwtSupport.devopsToken());
    ResponseEntity<String> retrieved =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.GET, retrieve, String.class);
    assertThat(retrieved.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(retrieved.getBody()).contains("\"lifecycleStatus\":\"RETIRED\"");
  }

  @Test
  void busopsCallerIsRejected() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-retire-busops");
    ActivatedSpecification active =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(),
            draft.draftId(),
            draft.etag(),
            "functional-retire-busops");

    HttpEntity<Void> request =
        withAuthAndIfMatch(FunctionalTestJwtSupport.busopsToken(), active.etag());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + active.specId()), HttpMethod.DELETE, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void missingIfMatchIsRejected() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-retire-no-if-match");
    ActivatedSpecification active =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(),
            draft.draftId(),
            draft.etag(),
            "functional-retire-no-if-match");

    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    HttpEntity<Void> request = new HttpEntity<>(headers);
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + active.specId()), HttpMethod.DELETE, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_REQUIRED);
  }

  // id_ms_specification.md #10.7.4: retiring an already-RETIRED specification must return 409
  // Conflict with code INVALID_LIFECYCLE_TRANSITION, not silently succeed or 404.
  @Test
  void alreadyRetiredSpecificationIsRejectedWithConflict() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-retire-twice");
    ActivatedSpecification active =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(),
            draft.draftId(),
            draft.etag(),
            "functional-retire-twice");

    HttpEntity<Void> firstRetire =
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), active.etag());
    ResponseEntity<String> firstResponse =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + active.specId()), HttpMethod.DELETE, firstRetire, String.class);
    assertThat(firstResponse.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

    HttpEntity<Void> secondRetire =
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), active.etag());
    ResponseEntity<String> secondResponse =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + active.specId()), HttpMethod.DELETE, secondRetire, String.class);

    assertThat(secondResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(secondResponse.getBody()).contains("\"code\":\"INVALID_LIFECYCLE_TRANSITION\"");
    assertThat(secondResponse.getBody())
        .contains("\"reason\":\"INTENT_SPECIFICATION_RETIREMENT_NOT_ALLOWED\"");
  }

  // id_ms_specification.md #10.7.6: a stale/mismatched If-Match on retire must return 412
  // Precondition Failed with code PRECONDITION_FAILED, reason ETAG_MISMATCH -- mirrors the
  // stale-ETag pattern already covered for draft-update (DraftUpdateFunctionalTest) and hub-delete
  // (HubSubscriptionFunctionalTest).
  @Test
  void staleIfMatchIsRejectedWithPreconditionFailed() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-retire-stale");
    ActivatedSpecification active =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(),
            draft.draftId(),
            draft.etag(),
            "functional-retire-stale");

    HttpEntity<Void> request =
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), "\"deliberately-stale\"");
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + active.specId()), HttpMethod.DELETE, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
    assertThat(response.getBody()).contains("\"code\":\"PRECONDITION_FAILED\"");
    assertThat(response.getBody()).contains("\"reason\":\"ETAG_MISMATCH\"");
  }

  // IntentSpecificationLifecycleService#retireActive parses the stored resourceBody after the
  // If-Match check succeeds; if that stored payload is not valid JSON, the internal-fault
  // branch there must answer the governed 500 INTERNAL_ERROR / UNEXPECTED_ERROR (specification
  // section 4.5, ID-AC-092), never a 400.
  //
  // The corrupted row is deleted in a finally block: FunctionalTestBase's @SpringBootTest context
  // (and its H2 database) is cached and reused across every functional test class in the same
  // Maven run, so a syntactically-invalid resourceBody left behind here would otherwise also be
  // iterated -- and fail to parse -- inside ListSpecificationsFunctionalTest's unfiltered and
  // ACTIVE-filtered list queries, which read every stored record.
  @Test
  void corruptedStoredPayloadIsAnInternalServerError() {
    String draftId = "draft-functional-retire-corrupt";
    repository.save(
        new IntentSpecificationRecord(
            "ispec-functional-retire-corrupt",
            "functional-retire-corrupt",
            draftId,
            "1",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-functional-retire-corrupt",
            "etag-functional-retire-corrupt",
            "not-valid-json",
            Instant.now(),
            null,
            NaasFixtures.naasIdFor("functional-retire-corrupt"),
            BigInteger.ONE));

    try {
      HttpEntity<Void> request =
          withAuthAndIfMatch(
              FunctionalTestJwtSupport.devopsToken(), "\"etag-functional-retire-corrupt\"");
      ResponseEntity<String> response =
          restTemplate.exchange(
              url(SPEC_BASE + "/ispec-functional-retire-corrupt"),
              HttpMethod.DELETE,
              request,
              String.class);

      assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
      assertThat(response.getBody()).contains("\"code\":\"INTERNAL_ERROR\"");
      assertThat(response.getBody()).contains("\"reason\":\"UNEXPECTED_ERROR\"");
      assertThat(response.getBody()).doesNotContain("Stored specification payload");
    } finally {
      repository.deleteById(draftId);
    }
  }

  // Gap 6 decision 2 (spec 10.7.3 / 4.1): retiring a specId that does not exist is a 404, not a
  // lifecycle conflict; only an existing-but-not-ACTIVE specification is a 409.
  @Test
  void unknownSpecIdIsRejectedWithNotFound() {
    HttpEntity<Void> request =
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), "\"any-etag\"");
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/ispec-functional-retire-unknown"),
            HttpMethod.DELETE,
            request,
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(response.getBody()).contains("\"code\":\"RESOURCE_NOT_FOUND\"");
    assertThat(response.getBody()).contains("\"reason\":\"INTENT_SPECIFICATION_NOT_FOUND\"");
  }
}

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
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** Functional coverage for {@code GET /intentManagement/v5/intentSpecification/{id}}. */
class RetrieveByIdFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private IntentSpecificationRecordRepository repository;

  @Test
  void authorisedCallerRetrievesExistingSpecification() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-get-by-id");
    ActivatedSpecification active =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(),
            draft.draftId(),
            draft.etag(),
            "functional-get-by-id");

    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.busopsToken());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + active.specId()), HttpMethod.GET, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).contains("\"specKey\":\"functional-get-by-id\"");
  }

  @Test
  void callerWithoutBusopsOrDevopsIsRejected() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-get-by-id-negative");
    ActivatedSpecification active =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(),
            draft.draftId(),
            draft.etag(),
            "functional-get-by-id-negative");

    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.negativeToken());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + active.specId()), HttpMethod.GET, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void missingIdReturnsNotFound() {
    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.devopsToken());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/does-not-exist"), HttpMethod.GET, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  // IntentSpecificationViewService#toResponse parses the stored resourceBody on every read; if
  // that stored payload is not valid JSON, the internal-fault branch there must answer the
  // governed 500 INTERNAL_ERROR / UNEXPECTED_ERROR (specification section 4.5, ID-AC-092), never a
  // 400.
  //
  // The corrupted row is deleted in a finally block: FunctionalTestBase's @SpringBootTest context
  // (and its H2 database) is cached and reused across every functional test class in the same
  // Maven run, so a syntactically-invalid resourceBody left behind here would otherwise also be
  // iterated -- and fail to parse -- inside ListSpecificationsFunctionalTest's unfiltered and
  // ACTIVE-filtered list queries, which read every stored record.
  @Test
  void corruptedStoredPayloadIsAnInternalServerError() {
    String draftId = "draft-functional-corrupted-payload";
    repository.save(
        new IntentSpecificationRecord(
            "ispec-functional-corrupted-payload",
            "functional-corrupted-payload",
            draftId,
            "1",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-functional-corrupted-payload",
            "etag-functional-corrupted-payload",
            "not-valid-json",
            Instant.now(),
            null,
            NaasFixtures.naasIdFor("functional-corrupted-payload"),
            BigInteger.ONE));

    try {
      HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.devopsToken());
      ResponseEntity<String> response =
          restTemplate.exchange(
              url(SPEC_BASE + "/ispec-functional-corrupted-payload"),
              HttpMethod.GET,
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
}

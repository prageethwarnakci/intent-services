package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * Design brief 27.6: a state-changing request that is refused leaves a FAILURE audit row with the
 * operation, the reason code and the resource it was aimed at. Hub subscription audit rows are in
 * {@link HubSubscriptionFunctionalTest}.
 */
class AuditRecordsFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private IdMsAuditRepository auditRepository;
  @Autowired private IntentSpecificationRecordRepository recordRepository;

  @Test
  void missingIfMatchIsAuditedAsAFailureWithIfMatchRequired() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-audit-no-if-match");

    ResponseEntity<String> response =
        exchange(HttpMethod.DELETE, "/draft/" + draft.draftId(), null, null);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_REQUIRED);
    assertFailureAudit("DELETE_DRAFT_SPECIFICATION", draft.draftId(), "IF_MATCH_REQUIRED");
  }

  @Test
  void etagMismatchIsAuditedAsAFailureWithEtagMismatch() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-audit-etag-mismatch");

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PUT,
            "/draft/" + draft.draftId(),
            "\"deliberately-stale\"",
            "{\"specKey\": \"functional-audit-etag-mismatch\", \"name\": \"Never Applied\"}");

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
    assertFailureAudit("REPLACE_DRAFT_SPECIFICATION", draft.draftId(), "ETAG_MISMATCH");
  }

  @Test
  void mutatingAnActiveSpecificationIsAuditedAsAFailureWithTheImmutableReason() {
    String specKey = "functional-audit-immutable-active";
    String devops = FunctionalTestJwtSupport.devopsToken();
    CreatedDraft draft = createDraft(devops, specKey);
    ActivatedSpecification active = activateDraft(devops, draft.draftId(), draft.etag(), specKey);

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PUT,
            "/draft/" + draft.draftId(),
            active.etag(),
            "{\"specKey\": \"" + specKey + "\", \"name\": \"Edited While Active\"}");

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertFailureAudit(
        "REPLACE_DRAFT_SPECIFICATION",
        draft.draftId(),
        "ACTIVE_OR_RETIRED_SPECIFICATION_IMMUTABLE");
  }

  @Test
  void mutatingARetiredSpecificationIsAuditedAsAFailureWithTheImmutableReason() {
    String specKey = "functional-audit-immutable-retired";
    String devops = FunctionalTestJwtSupport.devopsToken();
    CreatedDraft draft = createDraft(devops, specKey);
    ActivatedSpecification active = activateDraft(devops, draft.draftId(), draft.etag(), specKey);
    ResponseEntity<String> retired =
        exchange(HttpMethod.DELETE, "/" + active.specId(), active.etag(), null);
    assertThat(retired.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    // Retirement answers 204 without an ETag; the retired record carries the one to send.
    String retiredEtag = recordRepository.findByDraftId(draft.draftId()).orElseThrow().getEtag();

    ResponseEntity<String> response =
        exchange(
            HttpMethod.PUT,
            "/draft/" + draft.draftId(),
            retiredEtag,
            "{\"specKey\": \"" + specKey + "\", \"name\": \"Edited While Retired\"}");

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertFailureAudit(
        "REPLACE_DRAFT_SPECIFICATION",
        draft.draftId(),
        "ACTIVE_OR_RETIRED_SPECIFICATION_IMMUTABLE");
  }

  private ResponseEntity<String> exchange(
      HttpMethod method, String path, String ifMatch, String body) {
    HttpEntity<String> request =
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), ifMatch, body);
    return restTemplate.exchange(url(SPEC_BASE + path), method, request, String.class);
  }

  private void assertFailureAudit(String operation, String resourceId, String reasonCode) {
    List<IdMsAuditRecord> rows =
        auditRepository.findAll().stream()
            .filter(row -> resourceId.equals(row.getResourceId()))
            .filter(row -> operation.equals(row.getOperation()))
            .filter(row -> "FAILURE".equals(row.getResult()))
            .toList();
    assertThat(rows)
        .as("FAILURE audit rows for %s on %s", operation, resourceId)
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getReasonCode()).isEqualTo(reasonCode);
              assertThat(row.getCallerIdentity()).isNotBlank();
            });
  }
}

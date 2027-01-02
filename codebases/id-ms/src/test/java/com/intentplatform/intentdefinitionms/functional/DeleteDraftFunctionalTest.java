package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRepository;
import com.intentplatform.intentdefinitionms.persistence.WebhookDeliveryOutboxRepository;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * Functional coverage for {@code DELETE /intentManagement/v5/intentSpecification/draft/{draftId}}
 * (delete draft), restricted to {@code devops}. Only a {@code DRAFT} can be deleted; an {@code
 * ACTIVE} or {@code RETIRED} specification is refused by the lifecycle check alone.
 */
class DeleteDraftFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private IntentSpecificationRecordRepository repository;

  @Autowired private IdMsAuditRepository auditRepository;

  @Autowired private WebhookDeliveryOutboxRepository outboxRepository;

  @Autowired private IntentSpecificationSubscriptionRepository subscriptionRepository;

  @Test
  void devopsCallerDeletesUnusedDraftSuccessfully() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-delete-draft-ok");

    HttpEntity<Void> request =
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), draft.etag());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.DELETE, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

    HttpEntity<Void> retrieve = withAuth(FunctionalTestJwtSupport.devopsToken());
    ResponseEntity<String> retrieved =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.GET, retrieve, String.class);
    assertThat(retrieved.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void busopsCallerIsRejected() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-delete-draft-busops");

    HttpEntity<Void> request =
        withAuthAndIfMatch(FunctionalTestJwtSupport.busopsToken(), draft.etag());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.DELETE, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void deleteDraftRejectsActiveResourceWithImmutableContract() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-delete-draft-active");
    activateDraft(
        FunctionalTestJwtSupport.devopsToken(),
        draft.draftId(),
        draft.etag(),
        "functional-delete-draft-active");
    IntentSpecificationRecord active = repository.findByDraftId(draft.draftId()).orElseThrow();

    HttpEntity<Void> request =
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), active.getEtag());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.DELETE, request, String.class);

    // id_ms_specification.md #10.4: DELETE against an ACTIVE (or RETIRED) draft route resource
    // reports code RESOURCE_IMMUTABLE / reason SPECIFICATION_DELETE_NOT_ALLOWED, not a lifecycle
    // transition conflict.
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(response.getBody()).contains("\"code\":\"RESOURCE_IMMUTABLE\"");
    assertThat(response.getBody()).contains("\"reason\":\"SPECIFICATION_DELETE_NOT_ALLOWED\"");

    assertThat(repository.findByDraftId(draft.draftId())).isPresent();
  }

  // A refused delete leaves a FAILURE audit row and, with a subscription that matches every event
  // present, no outbox row.
  @Test
  void deleteOfAnActiveSpecificationWritesAFailureAuditAndNoDeleteEvent() {
    String specKey = "functional-delete-draft-active-audit";
    String devops = FunctionalTestJwtSupport.devopsToken();
    CreatedDraft draft = createDraft(devops, specKey);
    ActivatedSpecification active = activateDraft(devops, draft.draftId(), draft.etag(), specKey);

    assertDeleteIsRefusedAsNotAllowed(draft.draftId(), active.etag());
  }

  @Test
  void deleteOfARetiredSpecificationWritesAFailureAuditAndNoDeleteEvent() {
    String specKey = "functional-delete-draft-retired-audit";
    String devops = FunctionalTestJwtSupport.devopsToken();
    CreatedDraft draft = createDraft(devops, specKey);
    ActivatedSpecification active = activateDraft(devops, draft.draftId(), draft.etag(), specKey);
    ResponseEntity<String> retired =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + active.specId()),
            HttpMethod.DELETE,
            withAuthAndIfMatch(devops, active.etag()),
            String.class);
    assertThat(retired.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    // Retirement answers 204 without an ETag; the retired record carries the one to send.
    String retiredEtag = repository.findByDraftId(draft.draftId()).orElseThrow().getEtag();

    assertDeleteIsRefusedAsNotAllowed(draft.draftId(), retiredEtag);
  }

  @Test
  void deleteOfADraftWritesASuccessAuditAndADeleteEvent() {
    CreatedDraft draft =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-delete-draft-audit-ok");
    IntentSpecificationSubscriptionRecord matchAll =
        subscriptionRepository.save(
            new IntentSpecificationSubscriptionRecord(
                "sub-delete-audit-" + UUID.randomUUID(),
                "https://consumer.example.com/listener/delete-audit",
                "",
                "subscription-delete-audit-v1",
                "{\"id\":\"delete-audit\"}"));
    try {
      ResponseEntity<String> response =
          restTemplate.exchange(
              url(SPEC_BASE + "/draft/" + draft.draftId()),
              HttpMethod.DELETE,
              withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), draft.etag()),
              String.class);

      assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
      assertThat(
              outboxRepository.findAll().stream()
                  .filter(row -> matchAll.getSubscriptionId().equals(row.getSubscriptionId()))
                  .map(row -> row.getEventType()))
          .as("an allowed delete writes its delete event")
          .containsExactly("IntentSpecificationDeleteEvent");
      assertThat(
              auditRepository.findAll().stream()
                  .filter(row -> draft.draftId().equals(row.getResourceId()))
                  .filter(row -> "DELETE_DRAFT_SPECIFICATION".equals(row.getOperation())))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.getResult()).isEqualTo("SUCCESS");
                assertThat(row.getReasonCode()).isEqualTo("DRAFT_SPECIFICATION_DELETED");
                assertThat(row.getPreviousLifecycleStatus()).isEqualTo("DRAFT");
              });
    } finally {
      subscriptionRepository.delete(matchAll);
    }
  }

  /**
   * Sends the draft-route delete and asserts the lifecycle refusal: {@code 409 RESOURCE_IMMUTABLE}
   * with reason {@code SPECIFICATION_DELETE_NOT_ALLOWED}, the record kept, one FAILURE audit row
   * with that reason, and no outbox row for a subscription that matches every event.
   */
  private void assertDeleteIsRefusedAsNotAllowed(String draftId, String ifMatch) {
    IntentSpecificationSubscriptionRecord matchAll =
        subscriptionRepository.save(
            new IntentSpecificationSubscriptionRecord(
                "sub-refused-delete-" + UUID.randomUUID(),
                "https://consumer.example.com/listener/refused-delete",
                "",
                "subscription-refused-delete-v1",
                "{\"id\":\"refused-delete\"}"));
    try {
      ResponseEntity<String> response =
          restTemplate.exchange(
              url(SPEC_BASE + "/draft/" + draftId),
              HttpMethod.DELETE,
              withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), ifMatch),
              String.class);

      assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
      assertThat(response.getBody()).contains("\"code\":\"RESOURCE_IMMUTABLE\"");
      assertThat(response.getBody()).contains("\"reason\":\"SPECIFICATION_DELETE_NOT_ALLOWED\"");
      assertThat(repository.findByDraftId(draftId)).isPresent();
      assertThat(
              auditRepository.findAll().stream()
                  .filter(row -> draftId.equals(row.getResourceId()))
                  .filter(row -> "DELETE_DRAFT_SPECIFICATION".equals(row.getOperation())))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row.getResult()).isEqualTo("FAILURE");
                assertThat(row.getReasonCode()).isEqualTo("SPECIFICATION_DELETE_NOT_ALLOWED");
              });
      assertThat(
              outboxRepository.findAll().stream()
                  .filter(row -> matchAll.getSubscriptionId().equals(row.getSubscriptionId())))
          .as("no IntentSpecificationDeleteEvent or other outbox row for the refused delete")
          .isEmpty();
    } finally {
      subscriptionRepository.delete(matchAll);
    }
  }
}

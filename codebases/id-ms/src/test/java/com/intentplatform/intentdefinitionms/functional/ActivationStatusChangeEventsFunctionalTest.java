package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRepository;
import com.intentplatform.intentdefinitionms.persistence.WebhookDeliveryOutboxRecord;
import com.intentplatform.intentdefinitionms.persistence.WebhookDeliveryOutboxRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Specification 11.5 and 16: an activation emits one {@code IntentSpecificationStatusChangeEvent}
 * for the version that became ACTIVE and, only when it retired a previous ACTIVE version, a second
 * one for that version with {@code lifecycleStatus} RETIRED. A subscription that matches every
 * event is placed directly in the store (no callback is contacted: delivery only follows outbox
 * rows) and marked deleted again when the test ends.
 */
class ActivationStatusChangeEventsFunctionalTest extends FunctionalTestBase {

  private static final String STATUS_CHANGE = "IntentSpecificationStatusChangeEvent";

  @Autowired private IntentSpecificationSubscriptionRepository subscriptionRepository;
  @Autowired private WebhookDeliveryOutboxRepository outboxRepository;
  @Autowired private IntentSpecificationRecordRepository specRepository;

  @Test
  void activationWithNoPreviousActiveVersionEmitsExactlyOneStatusChangeEvent() {
    String specKey = "functional-events-first-activation";
    String devops = FunctionalTestJwtSupport.devopsToken();
    IntentSpecificationSubscriptionRecord matchAll = matchAllSubscription();
    try {
      CreatedDraft draft = createDraft(devops, specKey);
      activateDraft(devops, draft.draftId(), draft.etag(), specKey);
      String storedVersion = storedVersion(draft);

      assertThat(statusChangeEvents(matchAll, specKey))
          .extracting(
              event ->
                  event.path("event").path("intentSpecification").path("lifecycleStatus").asText(),
              event -> event.path("event").path("intentSpecification").path("version").asText())
          .containsExactly(tuple("ACTIVE", storedVersion));
    } finally {
      remove(matchAll);
    }
  }

  @Test
  void activationThatRetiresThePreviousActiveVersionEmitsExactlyTwoStatusChangeEvents() {
    String specKey = "functional-events-retiring-activation";
    String devops = FunctionalTestJwtSupport.devopsToken();
    CreatedDraft first = createDraft(devops, specKey);
    activateDraft(devops, first.draftId(), first.etag(), specKey);
    CreatedDraft second = createDraft(devops, specKey);
    String firstVersion = storedVersion(first);
    String secondVersion = storedVersion(second);
    IntentSpecificationSubscriptionRecord matchAll = matchAllSubscription();
    try {
      activateDraft(devops, second.draftId(), second.etag(), specKey);

      assertThat(statusChangeEvents(matchAll, specKey))
          .extracting(
              event ->
                  event.path("event").path("intentSpecification").path("lifecycleStatus").asText(),
              event -> event.path("event").path("intentSpecification").path("version").asText())
          .containsExactlyInAnyOrder(
              tuple("ACTIVE", secondVersion), tuple("RETIRED", firstVersion));
    } finally {
      remove(matchAll);
    }
  }

  /** The version the author sent at create; activation keeps it. */
  private String storedVersion(CreatedDraft draft) {
    return specRepository.findByDraftId(draft.draftId()).orElseThrow().getVersion();
  }

  private IntentSpecificationSubscriptionRecord matchAllSubscription() {
    return subscriptionRepository.save(
        new IntentSpecificationSubscriptionRecord(
            "sub-events-" + UUID.randomUUID(),
            "https://consumer.example.com/listener/status-change-events",
            "",
            "subscription-events-v1",
            "{\"id\":\"events\"}"));
  }

  private void remove(IntentSpecificationSubscriptionRecord subscription) {
    subscriptionRepository.delete(subscription);
  }

  /** The status-change envelopes queued for this subscription about this specKey. */
  private List<JsonNode> statusChangeEvents(
      IntentSpecificationSubscriptionRecord subscription, String specKey) {
    return outboxRepository.findAll().stream()
        .filter(row -> subscription.getSubscriptionId().equals(row.getSubscriptionId()))
        .filter(row -> STATUS_CHANGE.equals(row.getEventType()))
        .map(WebhookDeliveryOutboxRecord::getPayloadBody)
        .map(this::readTree)
        .filter(
            event ->
                specKey.equals(
                    event.path("event").path("intentSpecification").path("specKey").asText()))
        .toList();
  }
}

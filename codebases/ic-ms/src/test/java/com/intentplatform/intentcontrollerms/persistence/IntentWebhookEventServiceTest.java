package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.web.CorrelationIdFilter;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;

@ExtendWith(MockitoExtension.class)
class IntentWebhookEventServiceTest {

  @Mock private EventSubscriptionRecordRepository subscriptionRepository;
  @Mock private WebhookDeliveryOutboxRecordRepository outboxRepository;

  private final ObjectMapper objectMapper = new ObjectMapper();
  private IntentWebhookEventService service;

  @BeforeEach
  void setUp() {
    service = new IntentWebhookEventService(subscriptionRepository, outboxRepository, objectMapper);
  }

  private IntentRecord acknowledgedIntent() {
    return new IntentRecord(
        "INT-HOSP-2026-001",
        IntentLifecycleStatus.ACKNOWLEDGED,
        false,
        "Intent request accepted for semantic validation and fulfilment.",
        "ispec-hss-001",
        """
        {"id":"INT-HOSP-2026-001","name":"Sydney Hospital Surgical Connection Intent",
         "version":"v1","lifecycleStatus":"Acknowledged",
         "intentSpecification":{"id":"ispec-hss-001","specKey":"hospital-surgical-slice-spec"}}
        """);
  }

  @Test
  void recordIntentCreateEventCreatesPayloadForMatchingSubscription() {
    MDC.put(CorrelationIdFilter.MDC_KEY, "corr-test-001");
    try {
      EventSubscriptionRecord subscription =
          new EventSubscriptionRecord(
              "sub-intent-001",
              "https://consumer.example.com/listener/intent/events",
              "eventType=IntentCreateEvent",
              EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB);
      when(subscriptionRepository.findAll()).thenReturn(List.of(subscription));
      when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

      service.recordIntentCreateEvent(acknowledgedIntent());

      ArgumentCaptor<WebhookDeliveryOutboxRecord> captor =
          ArgumentCaptor.forClass(WebhookDeliveryOutboxRecord.class);
      verify(outboxRepository).save(captor.capture());

      WebhookDeliveryOutboxRecord saved = captor.getValue();
      assertThat(saved.getSubscriptionId()).isEqualTo("sub-intent-001");
      assertThat(saved.getEventType()).isEqualTo("IntentCreateEvent");
      assertThat(saved.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.PENDING);
      assertThat(saved.getCorrelationId()).isEqualTo("corr-test-001");
      assertThat(saved.getPayloadBody()).contains("\"correlationId\":\"corr-test-001\"");
      assertThat(saved.getPayloadBody()).contains("\"eventType\":\"IntentCreateEvent\"");
      assertThat(saved.getPayloadBody()).contains("\"timeOccurred\"");
      assertThat(saved.getPayloadBody()).contains("\"lifecycleStatus\":\"Acknowledged\"");
      assertThat(saved.getPayloadBody()).contains("\"intentSpecification\"");
      assertThat(saved.getPayloadBody()).contains("\"specKey\":\"hospital-surgical-slice-spec\"");
    } finally {
      MDC.remove(CorrelationIdFilter.MDC_KEY);
    }
  }

  @Test
  void recordIntentStatusChangeEventSkipsNonMatchingSubscriptions() {
    EventSubscriptionRecord subscription =
        new EventSubscriptionRecord(
            "sub-intent-002",
            "https://consumer.example.com/listener/intent/events",
            "eventType=IntentDeleteEvent",
            EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB);
    when(subscriptionRepository.findAll()).thenReturn(List.of(subscription));

    service.recordIntentStatusChangeEvent(acknowledgedIntent());

    verify(outboxRepository, never()).save(any());
  }

  @Test
  void blankSubscriptionFilterMatchesEverySupportedEvent() {
    EventSubscriptionRecord subscription =
        new EventSubscriptionRecord(
            "sub-intent-all",
            "https://consumer.example.com/listener/intent/events",
            "",
            EventSubscriptionRouteFamily.STRICT_HUB);
    when(subscriptionRepository.findAll()).thenReturn(List.of(subscription));
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.recordIntentDeleteEvent(acknowledgedIntent());

    verify(outboxRepository).save(any(WebhookDeliveryOutboxRecord.class));
  }

  @Test
  void deletedSubscriptionsAreExcluded() {
    EventSubscriptionRecord subscription =
        new EventSubscriptionRecord(
            "sub-intent-deleted",
            "https://consumer.example.com/listener/intent/events",
            "",
            EventSubscriptionRouteFamily.STRICT_HUB);
    subscription.markDeleted(java.time.Instant.now());
    when(subscriptionRepository.findAll()).thenReturn(List.of(subscription));

    service.recordIntentCreateEvent(acknowledgedIntent());

    verify(outboxRepository, never()).save(any());
  }

  @Test
  void recordIntentAttributeValueChangeEventIncludesChangedAttributes() throws Exception {
    EventSubscriptionRecord subscription =
        new EventSubscriptionRecord(
            "sub-intent-003",
            "https://consumer.example.com/listener/intent/events",
            "eventType=IntentAttributeValueChangeEvent",
            EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB);
    when(subscriptionRepository.findAll()).thenReturn(List.of(subscription));
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    ObjectNode previousBody =
        (ObjectNode)
            objectMapper.readTree(
                """
            {"name":"Old Name","humanExpression":"Old expression"}
            """);
    ObjectNode currentBody =
        (ObjectNode)
            objectMapper.readTree(
                """
            {"name":"New Name","humanExpression":"Old expression"}
            """);

    IntentRecord draftIntent =
        new IntentRecord(
            "INT-HOSP-2026-002",
            IntentLifecycleStatus.DRAFT,
            false,
            "Draft intent updated and not submitted for admission.",
            null,
            currentBody.toString());

    service.recordIntentAttributeValueChangeEvent(draftIntent, previousBody, currentBody);

    ArgumentCaptor<WebhookDeliveryOutboxRecord> captor =
        ArgumentCaptor.forClass(WebhookDeliveryOutboxRecord.class);
    verify(outboxRepository).save(captor.capture());

    assertThat(captor.getValue().getPayloadBody()).contains("\"changedAttributes\"");
    assertThat(captor.getValue().getPayloadBody()).contains("\"name\":\"name\"");
    assertThat(captor.getValue().getPayloadBody()).doesNotContain("\"name\":\"humanExpression\"");
  }

  @Test
  void recordIntentReportCreateEventCreatesCuratedPayloadForMatchingSubscription()
      throws Exception {
    // CR-016/CR-017: IntentReportCreateEvent was already in the subscription vocabulary but
    // nothing ever enqueued it. Per ic-ms/ic_ms_specification.md section 22's authoritative
    // example, the event snapshot puts version/lifecycleStatus directly on event.intentReport
    // (not nested under an expression.expressionValue wrapper the way the read API's toResponse
    // shape does), the intent reference carries only id (no href), and there's no
    // creationDate/name field in the event snapshot.
    EventSubscriptionRecord subscription =
        new EventSubscriptionRecord(
            "sub-report-001",
            "https://consumer.example.com/listener/report/events",
            "eventType=IntentReportCreateEvent",
            EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB);
    when(subscriptionRepository.findAll()).thenReturn(List.of(subscription));
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    IntentReportRecord report =
        new IntentReportRecord(
            "rep-abc123",
            "INT-HOSP-2026-001",
            "{\"version\":\"v1\",\"lifecycleStatus\":\"Active\",\"summary\":\"Assurance outcome"
                + " for Intent version v1: Active.\"}");
    report.prePersist();

    service.recordIntentReportCreateEvent(report);

    ArgumentCaptor<WebhookDeliveryOutboxRecord> captor =
        ArgumentCaptor.forClass(WebhookDeliveryOutboxRecord.class);
    verify(outboxRepository).save(captor.capture());

    WebhookDeliveryOutboxRecord saved = captor.getValue();
    assertThat(saved.getSubscriptionId()).isEqualTo("sub-report-001");
    assertThat(saved.getEventType()).isEqualTo("IntentReportCreateEvent");
    assertThat(saved.getPayloadBody()).contains("\"eventType\":\"IntentReportCreateEvent\"");

    ObjectNode intentReport =
        (ObjectNode)
            objectMapper.readTree(saved.getPayloadBody()).path("event").path("intentReport");
    assertThat(intentReport.path("id").asText()).isEqualTo("rep-abc123");
    assertThat(intentReport.path("href").asText())
        .isEqualTo("/intentManagement/v5/intent/INT-HOSP-2026-001/intentReport/rep-abc123");
    assertThat(intentReport.path("intent").path("id").asText()).isEqualTo("INT-HOSP-2026-001");
    assertThat(intentReport.path("intent").has("href")).isFalse();
    assertThat(intentReport.path("version").asText()).isEqualTo("v1");
    assertThat(intentReport.path("lifecycleStatus").asText()).isEqualTo("Active");
    assertThat(intentReport.has("creationDate")).isFalse();
    assertThat(intentReport.has("name")).isFalse();
    assertThat(intentReport.has("expression")).isFalse();
  }

  @Test
  void recordIntentReportCreateEventSkipsNonMatchingSubscriptions() {
    EventSubscriptionRecord subscription =
        new EventSubscriptionRecord(
            "sub-report-002",
            "https://consumer.example.com/listener/intent/events",
            "eventType=IntentDeleteEvent",
            EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB);
    when(subscriptionRepository.findAll()).thenReturn(List.of(subscription));

    IntentReportRecord report = new IntentReportRecord("rep-def456", "INT-HOSP-2026-002", "{}");
    report.prePersist();

    service.recordIntentReportCreateEvent(report);

    verify(outboxRepository, never()).save(any());
  }

  private WebhookDeliveryOutboxRecord captureMatchAllOutboxFor(Runnable recording) {
    EventSubscriptionRecord subscription =
        new EventSubscriptionRecord(
            "sub-all-001",
            "https://consumer.example.com/listener/intent/events",
            "",
            EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB);
    when(subscriptionRepository.findAll()).thenReturn(List.of(subscription));
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
    recording.run();
    ArgumentCaptor<WebhookDeliveryOutboxRecord> captor =
        ArgumentCaptor.forClass(WebhookDeliveryOutboxRecord.class);
    verify(outboxRepository).save(captor.capture());
    return captor.getValue();
  }

  private static final Set<String> GOVERNED_TOP_LEVEL_KEYS =
      Set.of(
          "eventId",
          "eventTime",
          "timeOccurred",
          "eventType",
          "correlationId",
          "description",
          "priority",
          "title",
          "event",
          "reportingSystem",
          "source",
          "@type");

  /**
   * IC-AC-030: the webhook body is the curated event envelope only. Its top-level keys are exactly
   * the governed set, and no transport or internal-envelope keys (ce-*, body, envelope,
   * payloadJson) appear. Positive: the governed keys are all present. Negative: nothing else is.
   */
  @Test
  void webhookPayloadCarriesOnlyGovernedTopLevelKeys() throws Exception {
    WebhookDeliveryOutboxRecord createRow =
        captureMatchAllOutboxFor(() -> service.recordIntentCreateEvent(acknowledgedIntent()));

    var payload = objectMapper.readTree(createRow.getPayloadBody());
    assertThat(payload.fieldNames())
        .toIterable()
        .containsExactlyInAnyOrderElementsOf(GOVERNED_TOP_LEVEL_KEYS);
    assertThat(payload.fieldNames())
        .toIterable()
        .noneMatch(
            name ->
                name.startsWith("ce-")
                    || name.equals("body")
                    || name.equals("envelope")
                    || name.equals("payloadJson"));
    assertThat(payload.path("event").fieldNames()).toIterable().containsExactly("intent");
    assertThat(payload.path("event").path("intent").fieldNames())
        .toIterable()
        .containsExactlyInAnyOrder(
            "id",
            "href",
            "name",
            "version",
            "lifecycleStatus",
            "@type",
            "@baseType",
            "intentSpecification");
  }

  /** IC-AC-030: the delete and status-change envelopes carry the same governed top-level keys. */
  @Test
  void deleteAndStatusChangePayloadsCarryOnlyGovernedTopLevelKeys() throws Exception {
    WebhookDeliveryOutboxRecord deleteRow =
        captureMatchAllOutboxFor(() -> service.recordIntentDeleteEvent(acknowledgedIntent()));

    var payload = objectMapper.readTree(deleteRow.getPayloadBody());
    assertThat(payload.fieldNames())
        .toIterable()
        .containsExactlyInAnyOrderElementsOf(GOVERNED_TOP_LEVEL_KEYS);
    assertThat(payload.path("event").path("intent").has("intentSpecification")).isFalse();
  }

  /**
   * IC-AC-030: IntentAttributeValueChangeEvent copies only the changed top-level attribute of the
   * caller's own Intent, so changedAttributes names the changed field and not the unchanged one.
   */
  @Test
  void attributeValueChangePayloadAddsOnlyTheChangedAttributesKeyToTheEvent() throws Exception {
    ObjectNode previousBody = (ObjectNode) objectMapper.readTree("{\"name\":\"Old\",\"x\":\"1\"}");
    ObjectNode currentBody = (ObjectNode) objectMapper.readTree("{\"name\":\"New\",\"x\":\"1\"}");
    IntentRecord draft =
        new IntentRecord(
            "INT-HOSP-2026-003",
            IntentLifecycleStatus.DRAFT,
            false,
            "Draft intent updated and not submitted for admission.",
            null,
            currentBody.toString());

    WebhookDeliveryOutboxRecord row =
        captureMatchAllOutboxFor(
            () -> service.recordIntentAttributeValueChangeEvent(draft, previousBody, currentBody));

    var payload = objectMapper.readTree(row.getPayloadBody());
    assertThat(payload.fieldNames())
        .toIterable()
        .containsExactlyInAnyOrderElementsOf(GOVERNED_TOP_LEVEL_KEYS);
    assertThat(payload.path("event").fieldNames())
        .toIterable()
        .containsExactlyInAnyOrder("intent", "changedAttributes");
  }

  @Test
  void recordIntentDeleteEventOmitsIntentSpecificationBlock() {
    EventSubscriptionRecord subscription =
        new EventSubscriptionRecord(
            "sub-intent-004",
            "https://consumer.example.com/listener/intent/events",
            "eventType=IntentDeleteEvent",
            EventSubscriptionRouteFamily.STRICT_HUB);
    when(subscriptionRepository.findAll()).thenReturn(List.of(subscription));
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.recordIntentDeleteEvent(acknowledgedIntent());

    ArgumentCaptor<WebhookDeliveryOutboxRecord> captor =
        ArgumentCaptor.forClass(WebhookDeliveryOutboxRecord.class);
    verify(outboxRepository).save(captor.capture());
    assertThat(captor.getValue().getPayloadBody()).doesNotContain("\"intentSpecification\"");
    assertThat(captor.getValue().getPayloadBody()).contains("\"eventType\":\"IntentDeleteEvent\"");
  }
}

package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.web.CorrelationIdFilter;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;

@ExtendWith(MockitoExtension.class)
class IntentSpecificationWebhookEventServiceTest {

  @Mock private IntentSpecificationSubscriptionRepository subscriptionRepository;

  @Mock private WebhookDeliveryOutboxRepository outboxRepository;

  private final ObjectMapper objectMapper = new ObjectMapper();
  private final IdMsMetricsService metricsService =
      org.mockito.Mockito.mock(IdMsMetricsService.class);

  private IntentSpecificationWebhookEventService service;

  @BeforeEach
  void setUp() {
    service =
        new IntentSpecificationWebhookEventService(
            subscriptionRepository, outboxRepository, metricsService, objectMapper);
  }

  @Test
  void recordStatusChangeEventCreatesPayloadForMatchingSubscription() {
    MDC.put(CorrelationIdFilter.MDC_KEY, "corr-test-001");
    try {
      IntentSpecificationSubscriptionRecord subscription =
          new IntentSpecificationSubscriptionRecord(
              "sub-001",
              "https://consumer.example.com/listener/intentSpecification/events",
              "eventType=IntentSpecificationStatusChangeEvent",
              "subscription-sub-001-v1",
              "{\"id\":\"sub-001\"}");
      when(subscriptionRepository.findAll()).thenReturn(List.of(subscription));
      when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

      IntentSpecificationRecord record =
          new IntentSpecificationRecord(
              "ispec-hss-001",
              "hospital-surgical-slice-spec",
              "draft-001",
              "1.20",
              SpecificationLifecycleStatus.ACTIVE,
              "ispec-hss-001",
              "etag-1",
              "{\"id\":\"ispec-hss-001\",\"specKey\":\"hospital-surgical-slice-spec\",\"draftId\":\"draft-001\",\"version\":\"1.20\",\"lifecycleStatus\":\"ACTIVE\"}",
              Instant.parse("2026-07-12T00:00:00Z"),
              null);

      service.recordStatusChangeEvent(record);

      ArgumentCaptor<WebhookDeliveryOutboxRecord> captor =
          ArgumentCaptor.forClass(WebhookDeliveryOutboxRecord.class);
      verify(outboxRepository).save(captor.capture());

      WebhookDeliveryOutboxRecord saved = captor.getValue();
      assertThat(saved.getSubscriptionId()).isEqualTo("sub-001");
      assertThat(saved.getEventType()).isEqualTo("IntentSpecificationStatusChangeEvent");
      assertThat(saved.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.PENDING);
      assertThat(saved.getCorrelationId()).isEqualTo("corr-test-001");
      assertThat(saved.getPayloadBody()).contains("\"correlationId\":\"corr-test-001\"");
      assertThat(saved.getPayloadBody())
          .contains("\"eventType\":\"IntentSpecificationStatusChangeEvent\"");
      assertThat(saved.getPayloadBody()).contains("\"timeOccurred\"");
      assertThat(saved.getPayloadBody()).contains("\"intentSpecification\"");
      assertThat(saved.getPayloadBody()).contains("\"lifecycleStatus\":\"ACTIVE\"");
    } finally {
      MDC.remove(CorrelationIdFilter.MDC_KEY);
    }
  }

  @Test
  void recordCreateEventSkipsNonMatchingSubscriptions() {
    IntentSpecificationSubscriptionRecord subscription =
        new IntentSpecificationSubscriptionRecord(
            "sub-002",
            "https://consumer.example.com/listener/intentSpecification/events",
            "eventType=IntentSpecificationStatusChangeEvent",
            "subscription-sub-002-v1",
            "{\"id\":\"sub-002\"}");
    when(subscriptionRepository.findAll()).thenReturn(List.of(subscription));

    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-hss-002",
            "another-spec",
            "draft-002",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-hss-002",
            "etag-2",
            "{\"id\":\"ispec-hss-002\",\"specKey\":\"another-spec\",\"draftId\":\"draft-002\",\"lifecycleStatus\":\"DRAFT\"}",
            Instant.parse("2026-07-12T00:00:00Z"),
            null);

    service.recordCreateEvent(record);

    verify(outboxRepository, never()).save(any());
  }

  @Test
  void blankSubscriptionFilterMatchesEverySupportedEvent() {
    IntentSpecificationSubscriptionRecord subscription =
        new IntentSpecificationSubscriptionRecord(
            "sub-all",
            "https://consumer.example.com/listener/events",
            "",
            "subscription-sub-all-v1",
            "{\"id\":\"sub-all\"}");
    when(subscriptionRepository.findAll()).thenReturn(List.of(subscription));
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-all",
            "all-spec",
            "draft-all",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-all",
            "etag-all",
            "{\"name\":\"All\"}",
            Instant.now(),
            null);

    service.recordCreateEvent(record);

    verify(outboxRepository).save(any(WebhookDeliveryOutboxRecord.class));
  }

  @Test
  void recordAttributeChangeEventIncludesChangedAttributes() throws Exception {
    IntentSpecificationSubscriptionRecord subscription =
        new IntentSpecificationSubscriptionRecord(
            "sub-003",
            "https://consumer.example.com/listener/intentSpecification/events",
            "eventType=IntentSpecificationAttributeValueChangeEvent",
            "subscription-sub-003-v1",
            "{\"id\":\"sub-003\"}");
    when(subscriptionRepository.findAll()).thenReturn(List.of(subscription));
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-hss-003",
            "attribute-spec",
            "draft-003",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-hss-003",
            "etag-3",
            "{\"id\":\"ispec-hss-003\",\"specKey\":\"attribute-spec\",\"draftId\":\"draft-003\",\"name\":\"New Name\",\"description\":\"Updated description\"}",
            Instant.parse("2026-07-12T00:00:00Z"),
            null);

    service.recordAttributeChangeEvent(
        record,
        (com.fasterxml.jackson.databind.node.ObjectNode)
            objectMapper.readTree(
                """
                        {"name":"Old Name","description":"Original description"}
                        """),
        (com.fasterxml.jackson.databind.node.ObjectNode)
            objectMapper.readTree(
                """
                        {"name":"New Name","description":"Updated description"}
                        """));

    ArgumentCaptor<WebhookDeliveryOutboxRecord> captor =
        ArgumentCaptor.forClass(WebhookDeliveryOutboxRecord.class);
    verify(outboxRepository).save(captor.capture());

    assertThat(captor.getValue().getPayloadBody()).contains("\"changedAttributes\"");
    assertThat(captor.getValue().getPayloadBody()).contains("\"name\":\"name\"");
    assertThat(captor.getValue().getPayloadBody()).contains("\"name\":\"description\"");
  }

  @Test
  void eventTimeEqualsTimeOccurredInTheEnvelopeForEveryEventType() throws Exception {
    // Specification 23.6: eventTime and timeOccurred are the one instant the event was raised.
    IntentSpecificationSubscriptionRecord matchAll =
        new IntentSpecificationSubscriptionRecord(
            "sub-time",
            "https://consumer.example.com/listener/events",
            "",
            "subscription-sub-time-v1",
            "{\"id\":\"sub-time\"}");
    when(subscriptionRepository.findAll()).thenReturn(List.of(matchAll));
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-time",
            "time-spec",
            "draft-time",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-time",
            "etag-time",
            "{\"name\":\"Time\"}",
            Instant.now(),
            null);
    ObjectNode before = (ObjectNode) objectMapper.readTree("{\"name\":\"Old\"}");
    ObjectNode after = (ObjectNode) objectMapper.readTree("{\"name\":\"New\"}");

    service.recordCreateEvent(record);
    service.recordAttributeChangeEvent(record, before, after);
    service.recordStatusChangeEvent(record);
    service.recordDeleteEvent(record);

    ArgumentCaptor<WebhookDeliveryOutboxRecord> captor =
        ArgumentCaptor.forClass(WebhookDeliveryOutboxRecord.class);
    verify(outboxRepository, times(4)).save(captor.capture());
    assertThat(captor.getAllValues())
        .extracting(WebhookDeliveryOutboxRecord::getEventType)
        .containsExactly(
            "IntentSpecificationCreateEvent",
            "IntentSpecificationAttributeValueChangeEvent",
            "IntentSpecificationStatusChangeEvent",
            "IntentSpecificationDeleteEvent");
    for (WebhookDeliveryOutboxRecord saved : captor.getAllValues()) {
      JsonNode envelope = objectMapper.readTree(saved.getPayloadBody());
      assertThat(envelope.path("eventTime").asText())
          .as("eventTime of %s", saved.getEventType())
          .isNotBlank()
          .isEqualTo(envelope.path("timeOccurred").asText());
      assertThat(Instant.parse(envelope.path("eventTime").asText()))
          .as("eventTime of %s is a parseable instant", saved.getEventType())
          .isNotNull();
    }
  }
}

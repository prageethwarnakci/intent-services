package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class WebhookDeliveryAttemptServiceTest {

  @Mock private WebhookDeliveryOutboxRepository outboxRepository;

  @Mock private WebhookDeliverySender deliverySender;

  @Mock private IdMsMetricsService metricsService;

  private WebhookDeliveryAttemptService service;

  @BeforeEach
  void setUp() {
    service = new WebhookDeliveryAttemptService(outboxRepository, deliverySender, metricsService);
  }

  @Test
  void attemptDeliveryMarksSuccessfulDeliveryAsDelivered() {
    Instant now = Instant.parse("2026-07-13T00:00:00Z");
    WebhookDeliveryOutboxRecord record =
        new WebhookDeliveryOutboxRecord(
            "sub-001",
            "evt-001",
            "IntentSpecificationStatusChangeEvent",
            "https://consumer.example.com/webhook",
            "corr-001",
            "{\"eventType\":\"IntentSpecificationStatusChangeEvent\"}");
    when(deliverySender.send(any(), any())).thenReturn(new WebhookDeliveryResult(204, ""));
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.attemptDelivery(record, now);

    ArgumentCaptor<WebhookDeliveryOutboxRecord> captor =
        ArgumentCaptor.forClass(WebhookDeliveryOutboxRecord.class);
    org.mockito.Mockito.verify(outboxRepository).save(captor.capture());

    WebhookDeliveryOutboxRecord saved = captor.getValue();
    assertThat(saved.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.DELIVERED);
    assertThat(saved.getDeliveredAt()).isEqualTo(now);
    assertThat(saved.getAttemptCount()).isZero();
    assertThat(saved.getNextAttemptAt()).isNull();
  }

  @Test
  void attemptDeliverySchedulesRetryAfterFailure() {
    Instant now = Instant.parse("2026-07-13T00:00:00Z");
    WebhookDeliveryOutboxRecord record =
        new WebhookDeliveryOutboxRecord(
            "sub-002",
            "evt-002",
            "IntentSpecificationCreateEvent",
            "https://consumer.example.com/webhook",
            "corr-002",
            "{\"eventType\":\"IntentSpecificationCreateEvent\"}");
    doThrow(new WebhookDeliveryFailedException("Callback returned HTTP 500"))
        .when(deliverySender)
        .send(any(), any());
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.attemptDelivery(record, now);

    ArgumentCaptor<WebhookDeliveryOutboxRecord> captor =
        ArgumentCaptor.forClass(WebhookDeliveryOutboxRecord.class);
    org.mockito.Mockito.verify(outboxRepository).save(captor.capture());

    WebhookDeliveryOutboxRecord saved = captor.getValue();
    assertThat(saved.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.FAILED);
    assertThat(saved.getAttemptCount()).isEqualTo(1);
    assertThat(saved.getLastError()).contains("HTTP 500");
    assertThat(saved.getNextAttemptAt()).isEqualTo(now.plusSeconds(30));
  }

  @Test
  void attemptDeliveryDoesNotRetryAValidatedClientFailure() {
    Instant now = Instant.parse("2026-07-13T00:00:00Z");
    WebhookDeliveryOutboxRecord record =
        new WebhookDeliveryOutboxRecord(
            "sub-004",
            "evt-004",
            "IntentSpecificationCreateEvent",
            "https://consumer.example.com/webhook",
            "corr-004",
            "{\"eventType\":\"IntentSpecificationCreateEvent\"}");
    when(deliverySender.send(any(), any())).thenReturn(new WebhookDeliveryResult(404, "gone"));
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.attemptDelivery(record, now);

    assertThat(record.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.FAILED);
    assertThat(record.getAttemptCount()).isEqualTo(1);
    assertThat(record.getLastError()).contains("HTTP 404");
    // ADR-001: a validated client/business failure (4xx other than 429) must not be retried.
    assertThat(record.getNextAttemptAt()).isNull();
  }

  @Test
  void attemptDeliveryStopsSchedulingAfterTheGovernedRetryLimit() {
    Instant now = Instant.parse("2026-07-13T00:00:00Z");
    WebhookDeliveryOutboxRecord record =
        new WebhookDeliveryOutboxRecord(
            "sub-003",
            "evt-003",
            "IntentSpecificationDeleteEvent",
            "https://consumer.example.com/webhook",
            "corr-003",
            "{\"eventType\":\"IntentSpecificationDeleteEvent\"}");
    doThrow(new WebhookDeliveryFailedException("Callback returned HTTP 503"))
        .when(deliverySender)
        .send(any(), any());
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.attemptDelivery(record, now);
    service.attemptDelivery(record, now);
    service.attemptDelivery(record, now);

    assertThat(record.getAttemptCount()).isEqualTo(3);
    assertThat(record.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.FAILED);
    assertThat(record.getNextAttemptAt()).isNull();
  }
}

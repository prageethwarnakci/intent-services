package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WebhookDeliveryAttemptServiceTest {

  @Mock private WebhookDeliveryOutboxRecordRepository outboxRepository;
  @Mock private WebhookDeliverySender deliverySender;

  private WebhookDeliveryAttemptService service;

  @BeforeEach
  void setUp() {
    service = new WebhookDeliveryAttemptService(outboxRepository, deliverySender);
    // CR-013: attemptDelivery now claims the record before doing anything else; stub every test's
    // claim as won, since these tests are exercising delivery/retry behaviour, not the claim race
    // itself (see WebhookDeliveryRelayServiceTest for that).
    when(outboxRepository.claim(any(), any(), any(), any(), any(), any())).thenReturn(1);
  }

  private WebhookDeliveryOutboxRecord record(
      String subscriptionId, String eventId, String eventType) {
    WebhookDeliveryOutboxRecord record =
        new WebhookDeliveryOutboxRecord(
            subscriptionId,
            eventId,
            eventType,
            "https://consumer.example.com/listener/intent/events",
            "corr-" + eventId,
            "{\"eventType\":\"" + eventType + "\"}");
    record.prePersist();
    when(outboxRepository.findById(record.getRecordId())).thenReturn(Optional.of(record));
    return record;
  }

  @Test
  void attemptDeliveryMarksSuccessfulDeliveryAsDelivered() {
    Instant now = Instant.parse("2026-07-13T00:00:00Z");
    WebhookDeliveryOutboxRecord record =
        record("sub-intent-001", "evt-001", "IntentStatusChangeEvent");
    when(deliverySender.send(any(), any())).thenReturn(new WebhookDeliveryResult(204, ""));
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.attemptDelivery(record, now, now.minusSeconds(120));

    ArgumentCaptor<WebhookDeliveryOutboxRecord> captor =
        ArgumentCaptor.forClass(WebhookDeliveryOutboxRecord.class);
    verify(outboxRepository).save(captor.capture());

    WebhookDeliveryOutboxRecord saved = captor.getValue();
    assertThat(saved.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.DELIVERED);
    assertThat(saved.getDeliveredAt()).isEqualTo(now);
    assertThat(saved.getAttemptCount()).isZero();
    assertThat(saved.getNextAttemptAt()).isNull();
  }

  @Test
  void attemptDeliverySchedulesRetryAfterFailure() {
    Instant now = Instant.parse("2026-07-13T00:00:00Z");
    WebhookDeliveryOutboxRecord record = record("sub-intent-002", "evt-002", "IntentCreateEvent");
    when(deliverySender.send(any(), any())).thenReturn(new WebhookDeliveryResult(500, "boom"));
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.attemptDelivery(record, now, now.minusSeconds(120));

    ArgumentCaptor<WebhookDeliveryOutboxRecord> captor =
        ArgumentCaptor.forClass(WebhookDeliveryOutboxRecord.class);
    verify(outboxRepository).save(captor.capture());

    WebhookDeliveryOutboxRecord saved = captor.getValue();
    assertThat(saved.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.FAILED);
    assertThat(saved.getAttemptCount()).isEqualTo(1);
    assertThat(saved.getLastError()).contains("HTTP 500");
    assertThat(saved.getNextAttemptAt()).isEqualTo(now.plusSeconds(30));
  }

  @Test
  void attemptDeliveryStopsSchedulingAfterTheGovernedRetryLimit() {
    Instant now = Instant.parse("2026-07-13T00:00:00Z");
    WebhookDeliveryOutboxRecord record = record("sub-intent-003", "evt-003", "IntentDeleteEvent");
    when(deliverySender.send(any(), any()))
        .thenReturn(new WebhookDeliveryResult(503, "unavailable"));
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.attemptDelivery(record, now, now.minusSeconds(120));
    service.attemptDelivery(record, now, now.minusSeconds(120));
    service.attemptDelivery(record, now, now.minusSeconds(120));

    assertThat(record.getAttemptCount()).isEqualTo(3);
    assertThat(record.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.FAILED);
    assertThat(record.getNextAttemptAt()).isNull();
  }

  @Test
  void attemptDeliveryRecoversAfterASubsequentSuccess() {
    Instant now = Instant.parse("2026-07-13T00:00:00Z");
    WebhookDeliveryOutboxRecord record =
        record("sub-intent-004", "evt-004", "IntentAttributeValueChangeEvent");
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
    when(deliverySender.send(any(), any()))
        .thenReturn(new WebhookDeliveryResult(500, "boom"))
        .thenReturn(new WebhookDeliveryResult(204, ""));

    service.attemptDelivery(record, now, now.minusSeconds(120));
    service.attemptDelivery(record, now, now.minusSeconds(120));

    assertThat(record.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.DELIVERED);
    assertThat(record.getNextAttemptAt()).isNull();
  }
}

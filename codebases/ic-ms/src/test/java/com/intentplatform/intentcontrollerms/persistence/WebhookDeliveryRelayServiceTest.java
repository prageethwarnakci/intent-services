package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class WebhookDeliveryRelayServiceTest {

  private static final Duration CLAIM_STALENESS = Duration.ofMinutes(2);

  @Mock private WebhookDeliveryOutboxRecordRepository outboxRepository;

  @Mock private WebhookDeliveryAttemptService attemptService;

  private WebhookDeliveryRelayService service;

  @BeforeEach
  void setUp() {
    service = new WebhookDeliveryRelayService(outboxRepository, attemptService);
  }

  private WebhookDeliveryOutboxRecord record(
      String subscriptionId, String eventId, String eventType) {
    return new WebhookDeliveryOutboxRecord(
        subscriptionId,
        eventId,
        eventType,
        "https://consumer.example.com/listener/intent/events",
        "corr-" + eventId,
        "{\"eventType\":\"" + eventType + "\"}");
  }

  @Test
  void relayDueDeliveriesAttemptsEveryDueRecordThroughTheAttemptService() {
    Instant now = Instant.parse("2026-07-13T00:00:00Z");
    Instant staleClaimCutoff = now.minus(CLAIM_STALENESS);
    WebhookDeliveryOutboxRecord record1 = record("sub-intent-001", "evt-001", "IntentCreateEvent");
    WebhookDeliveryOutboxRecord record2 = record("sub-intent-002", "evt-002", "IntentDeleteEvent");
    when(outboxRepository.findDueDeliveries(
            eq(WebhookDeliveryStatus.PENDING),
            eq(WebhookDeliveryStatus.FAILED),
            eq(WebhookDeliveryStatus.IN_PROGRESS),
            eq(now),
            eq(staleClaimCutoff)))
        .thenReturn(List.of(record1, record2));

    service.relayDueDeliveries(now);

    verify(attemptService).attemptDelivery(record1, now, staleClaimCutoff);
    verify(attemptService).attemptDelivery(record2, now, staleClaimCutoff);
  }

  @Test
  void relayDueDeliveriesContinuesTheBatchWhenOneRecordsAttemptFailsToPersist() {
    Instant now = Instant.parse("2026-07-13T00:00:00Z");
    Instant staleClaimCutoff = now.minus(CLAIM_STALENESS);
    WebhookDeliveryOutboxRecord record1 = record("sub-intent-001", "evt-001", "IntentCreateEvent");
    WebhookDeliveryOutboxRecord record2 = record("sub-intent-002", "evt-002", "IntentDeleteEvent");
    WebhookDeliveryOutboxRecord record3 =
        record("sub-intent-003", "evt-003", "IntentStatusChangeEvent");
    when(outboxRepository.findDueDeliveries(
            eq(WebhookDeliveryStatus.PENDING),
            eq(WebhookDeliveryStatus.FAILED),
            eq(WebhookDeliveryStatus.IN_PROGRESS),
            eq(now),
            eq(staleClaimCutoff)))
        .thenReturn(List.of(record1, record2, record3));
    lenient()
        .doThrow(new RuntimeException("transient database error"))
        .when(attemptService)
        .attemptDelivery(record2, now, staleClaimCutoff);

    service.relayDueDeliveries(now);

    // record2's own (isolated) transaction failing must not stop record3 from being attempted
    // in the same batch, and must not prevent record1 (already attempted) from having been
    // attempted independently.
    verify(attemptService).attemptDelivery(record1, now, staleClaimCutoff);
    verify(attemptService).attemptDelivery(record2, now, staleClaimCutoff);
    verify(attemptService).attemptDelivery(record3, now, staleClaimCutoff);
  }

  @Test
  void relayDueDeliveriesDoesNothingWhenNoDeliveriesAreDue() {
    Instant now = Instant.parse("2026-07-13T00:00:00Z");
    Instant staleClaimCutoff = now.minus(CLAIM_STALENESS);
    when(outboxRepository.findDueDeliveries(
            eq(WebhookDeliveryStatus.PENDING),
            eq(WebhookDeliveryStatus.FAILED),
            eq(WebhookDeliveryStatus.IN_PROGRESS),
            eq(now),
            eq(staleClaimCutoff)))
        .thenReturn(List.of());

    service.relayDueDeliveries(now);

    verifyNoInteractions(attemptService);
  }

  @Test
  void relayDueDeliveriesUsesCurrentInstantWhenScheduledEntryPointRuns() {
    when(outboxRepository.findDueDeliveries(any(), any(), any(), any(), any()))
        .thenReturn(List.of());

    assertThat(service).isNotNull();
    service.relayDueDeliveries();

    verify(outboxRepository).findDueDeliveries(any(), any(), any(), any(), any());
  }
}

package com.intentplatform.intentdefinitionms.persistence;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class WebhookDeliveryRelayServiceTest {

  @Mock private WebhookDeliveryClaimService claimService;

  @Mock private WebhookDeliveryAttemptService attemptService;

  private WebhookDeliveryRelayService service;

  @BeforeEach
  void setUp() {
    service = new WebhookDeliveryRelayService(claimService, attemptService);
  }

  private WebhookDeliveryOutboxRecord recordFor(String subscriptionId, String eventId) {
    return new WebhookDeliveryOutboxRecord(
        subscriptionId,
        eventId,
        "IntentSpecificationStatusChangeEvent",
        "https://consumer.example.com/webhook",
        "corr-" + eventId,
        "{\"eventType\":\"IntentSpecificationStatusChangeEvent\"}");
  }

  @Test
  void relayDueDeliveriesAttemptsEveryClaimedRecordThroughTheAttemptService() {
    Instant now = Instant.parse("2026-07-13T00:00:00Z");
    WebhookDeliveryOutboxRecord record1 = recordFor("sub-001", "evt-001");
    WebhookDeliveryOutboxRecord record2 = recordFor("sub-002", "evt-002");
    when(claimService.claimDueDeliveries(now)).thenReturn(List.of(record1, record2));

    service.relayDueDeliveries(now);

    verify(attemptService).attemptDelivery(record1, now);
    verify(attemptService).attemptDelivery(record2, now);
  }

  @Test
  void relayDueDeliveriesContinuesTheBatchWhenOneRecordsAttemptFailsToPersist() {
    Instant now = Instant.parse("2026-07-13T00:00:00Z");
    WebhookDeliveryOutboxRecord record1 = recordFor("sub-001", "evt-001");
    WebhookDeliveryOutboxRecord record2 = recordFor("sub-002", "evt-002");
    WebhookDeliveryOutboxRecord record3 = recordFor("sub-003", "evt-003");
    when(claimService.claimDueDeliveries(now)).thenReturn(List.of(record1, record2, record3));
    lenient()
        .doThrow(new RuntimeException("transient database error"))
        .when(attemptService)
        .attemptDelivery(record2, now);

    service.relayDueDeliveries(now);

    // record2's own (isolated) transaction failing must not stop record3 from being attempted
    // in the same batch, and must not prevent record1 (already attempted) from having been
    // attempted independently.
    verify(attemptService).attemptDelivery(record1, now);
    verify(attemptService).attemptDelivery(record2, now);
    verify(attemptService).attemptDelivery(record3, now);
  }

  @Test
  void relayDueDeliveriesDoesNothingWhenNoDeliveriesAreDue() {
    Instant now = Instant.parse("2026-07-13T00:00:00Z");
    when(claimService.claimDueDeliveries(now)).thenReturn(List.of());

    service.relayDueDeliveries(now);

    org.mockito.Mockito.verifyNoInteractions(attemptService);
  }

  @Test
  void relayDueDeliveriesUsesCurrentInstantWhenScheduledEntryPointRuns() {
    when(claimService.claimDueDeliveries(any())).thenReturn(List.of());

    service.relayDueDeliveries();

    verify(claimService).claimDueDeliveries(any());
  }
}

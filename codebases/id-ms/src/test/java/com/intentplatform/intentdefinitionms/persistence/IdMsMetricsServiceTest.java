package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class IdMsMetricsServiceTest {

  @Test
  void pendingAndInFlightGaugesReadIndependentlyFromTheRepository() {
    WebhookDeliveryOutboxRepository outboxRepository = mock(WebhookDeliveryOutboxRepository.class);
    when(outboxRepository.countByDeliveryStatus(WebhookDeliveryStatus.PENDING)).thenReturn(3L);
    when(outboxRepository.countByDeliveryStatus(WebhookDeliveryStatus.IN_FLIGHT)).thenReturn(5L);
    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    new IdMsMetricsService(meterRegistry, outboxRepository);

    assertThat(meterRegistry.get("id_ms_webhook_delivery_pending_count").gauge().value())
        .isEqualTo(3.0);
    assertThat(meterRegistry.get("id_ms_webhook_delivery_in_flight_count").gauge().value())
        .isEqualTo(5.0);
  }
}

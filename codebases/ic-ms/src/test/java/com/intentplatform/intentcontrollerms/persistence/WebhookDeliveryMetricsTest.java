package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * CR-011: ic_ms/ic_ms_specification.md:2357 requires tracking webhook delivery attempts, retries
 * and failures; today {@link WebhookDeliveryAttemptService#attemptDelivery} records the outcome
 * only on the outbox row, with no MeterRegistry counter behind either outcome. Uses the real
 * Spring-wired {@link WebhookDeliveryAttemptService} bean (not a plain-Mockito construction, as in
 * {@code WebhookDeliveryAttemptServiceTest}) so this proves the metric is actually wired into the
 * bean the platform runs, not just reachable through a hand-built instance.
 */
@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icwebhookdeliverymetrics;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WebhookDeliveryMetricsTest {

  @Autowired private WebhookDeliveryAttemptService attemptService;
  @Autowired private WebhookDeliveryOutboxRecordRepository repository;
  @Autowired private MeterRegistry meterRegistry;
  @MockitoBean private WebhookDeliverySender deliverySender;

  private WebhookDeliveryOutboxRecord record(String eventId) {
    return repository.save(
        new WebhookDeliveryOutboxRecord(
            "sub-intent-metrics",
            eventId,
            "IntentCreateEvent",
            "https://consumer.example.com/listener/intent/events",
            "corr-" + eventId,
            "{\"eventType\":\"IntentCreateEvent\"}"));
  }

  @Test
  void successfulDeliveryIncrementsWebhookDeliverySuccessCounter() {
    WebhookDeliveryOutboxRecord record = record("evt-webhook-metric-success-1");
    when(deliverySender.send(any(), any())).thenReturn(new WebhookDeliveryResult(204, ""));
    Instant now = Instant.now();

    attemptService.attemptDelivery(record, now, now.minusSeconds(120));

    assertThat(repository.findById(record.getRecordId()).orElseThrow().getDeliveryStatus())
        .isEqualTo(WebhookDeliveryStatus.DELIVERED);
    Counter successCounter = meterRegistry.find("ic_ms_webhook_delivery_success_count").counter();
    assertThat(successCounter).isNotNull();
    assertThat(successCounter.count()).isGreaterThanOrEqualTo(1.0);
  }

  @Test
  void failedDeliveryIncrementsWebhookDeliveryFailureCounter() {
    WebhookDeliveryOutboxRecord record = record("evt-webhook-metric-failure-1");
    when(deliverySender.send(any(), any())).thenReturn(new WebhookDeliveryResult(500, "boom"));
    Instant now = Instant.now();

    attemptService.attemptDelivery(record, now, now.minusSeconds(120));

    assertThat(repository.findById(record.getRecordId()).orElseThrow().getDeliveryStatus())
        .isEqualTo(WebhookDeliveryStatus.FAILED);
    Counter failureCounter = meterRegistry.find("ic_ms_webhook_delivery_failure_count").counter();
    assertThat(failureCounter).isNotNull();
    assertThat(failureCounter.count()).isGreaterThanOrEqualTo(1.0);
  }
}

package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * CR-013: a real-DB regression proving {@link WebhookDeliveryAttemptService#attemptDelivery}'s
 * claim actually arbitrates between concurrent workers, the way {@code
 * InternalEventOutboxRelayServiceTest}'s equivalent test does for the Kafka relay path. A
 * plain-Mockito test (as in {@code WebhookDeliveryAttemptServiceTest}) can't exercise this: the
 * claim's row-level lock is a real database mechanism, not something a mocked repository can
 * reproduce.
 */
@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icwebhookclaimconcurrency;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WebhookDeliveryClaimConcurrencyTest {

  @Autowired private WebhookDeliveryAttemptService attemptService;
  @Autowired private WebhookDeliveryOutboxRecordRepository repository;
  @MockitoBean private WebhookDeliverySender deliverySender;

  @Test
  void concurrentAttemptsOnTheSameRecordOnlyCallTheDeliverySenderOnce() throws Exception {
    WebhookDeliveryOutboxRecord record =
        repository.save(
            new WebhookDeliveryOutboxRecord(
                "sub-intent-001",
                "evt-concurrent-001",
                "IntentCreateEvent",
                "https://consumer.example.com/listener/intent/events",
                "corr-evt-concurrent-001",
                "{\"eventType\":\"IntentCreateEvent\"}"));
    when(deliverySender.send(any(), any())).thenReturn(new WebhookDeliveryResult(204, ""));
    Instant now = Instant.now();
    Instant staleClaimCutoff = now.minusSeconds(120);
    int concurrency = 8;
    ExecutorService executor = Executors.newFixedThreadPool(concurrency);
    CountDownLatch ready = new CountDownLatch(concurrency);
    CountDownLatch start = new CountDownLatch(1);

    try {
      var futures =
          IntStream.range(0, concurrency)
              .<Future<?>>mapToObj(
                  ignored ->
                      executor.submit(
                          () -> {
                            ready.countDown();
                            start.await();
                            attemptService.attemptDelivery(record, now, staleClaimCutoff);
                            return null;
                          }))
              .toList();
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        future.get(10, TimeUnit.SECONDS);
      }
    } finally {
      executor.shutdown();
    }

    verify(deliverySender, times(1)).send(any(), any());
    assertThat(repository.findById(record.getRecordId()).orElseThrow().getDeliveryStatus())
        .isEqualTo(WebhookDeliveryStatus.DELIVERED);
  }
}

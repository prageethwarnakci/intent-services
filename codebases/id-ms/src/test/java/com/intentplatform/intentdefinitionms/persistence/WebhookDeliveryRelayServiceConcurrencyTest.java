package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * CR-004 follow-up review finding: two Helm replicas' scheduled relays could both select and
 * deliver the same due outbox row, since the original {@code findDueDeliveries} was a plain select
 * with no row locking. Proves the {@code FOR UPDATE SKIP LOCKED}-based claim in {@link
 * WebhookDeliveryClaimService#claimDueDeliveries} means concurrent "workers" (simulating separate
 * replicas' scheduled relay firing at the same time) never claim the same row twice, using a real
 * database transaction per worker -- this is exactly the property a Mockito-based test of the
 * repository interface cannot prove.
 *
 * <p>CR-008 follow-up: the first version of this fix called {@code claimDueDeliveries()} from
 * {@code relayDueDeliveries()} in the same class (self-invocation), which silently bypasses
 * Spring's {@code @Transactional} proxy -- the claim's row locks and status/lease mutations were
 * never actually persisted on the real scheduled path, only on the direct-call path this class's
 * concurrency test exercised. {@link #relayingThroughTheRealScheduledEntryPointPersistsTheClaim} is
 * the regression test for that: it drives the actual {@code relayDueDeliveries()} entry point, not
 * a direct call to the claim bean, and re-reads the row from the database afterward.
 */
@SpringBootTest(
    classes = com.intentplatform.intentdefinitionms.IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-relay-concurrency;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      // The scheduled relay's first tick is immediate; this only keeps the second one out of the
      // test window (see awaitFirstScheduledRelayTick).
      "webhook.delivery.relay-delay-ms=600000"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WebhookDeliveryRelayServiceConcurrencyTest {

  private static final int RECORD_COUNT = 40;
  private static final int WORKER_COUNT = 8;

  @Autowired private WebhookDeliveryClaimService claimService;

  @Autowired private WebhookDeliveryRelayService relayService;

  @Autowired private ThreadPoolTaskScheduler taskScheduler;

  @Autowired private WebhookDeliveryOutboxRepository outboxRepository;

  // Replaces the real HTTP-calling attempt service so relayDueDeliveries() can be driven through
  // its actual entry point without making a real outbound call; this isolates the assertion to
  // "did the claim step persist," which is exactly what CR-008 broke.
  @MockitoBean private WebhookDeliveryAttemptService attemptService;

  // The context's own @Scheduled relay fires its first tick immediately on startup, on another
  // thread and against the same database. If that tick's claim transaction locks a row this test
  // just inserted, the test's own FOR UPDATE SKIP LOCKED claim skips it and the persisted status
  // is still PENDING. Waiting for the tick to finish (not merely start) before inserting any row
  // keeps the real tick out of the test while the tests still call the real relay methods.
  @BeforeEach
  void awaitFirstScheduledRelayTick() {
    ThreadPoolExecutor executor = taskScheduler.getScheduledThreadPoolExecutor();
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> executor.getCompletedTaskCount() >= 1 && executor.getActiveCount() == 0);
  }

  private WebhookDeliveryOutboxRecord saveDueRecord(String suffix) {
    WebhookDeliveryOutboxRecord record =
        new WebhookDeliveryOutboxRecord(
            "sub-relay-concurrency",
            "evt-relay-concurrency-" + suffix,
            "IntentSpecificationStatusChangeEvent",
            "https://consumer.example.com/webhook",
            "corr-" + suffix,
            "{}");
    outboxRepository.save(record);
    return record;
  }

  @Test
  void relayingThroughTheRealScheduledEntryPointPersistsTheClaim() {
    doNothing().when(attemptService).attemptDelivery(any(), any());
    Instant now = Instant.now();
    WebhookDeliveryOutboxRecord record = saveDueRecord("scheduled-entry-point");

    relayService.relayDueDeliveries(now);

    WebhookDeliveryOutboxRecord persisted =
        outboxRepository.findById(record.getRecordId()).orElseThrow();
    assertThat(persisted.getDeliveryStatus())
        .as("persisted status of outbox record %s", record.getRecordId())
        .isEqualTo(WebhookDeliveryStatus.IN_FLIGHT);
    assertThat(persisted.getClaimExpiresAt()).isAfter(now);
  }

  @Test
  void concurrentRelayWorkersNeverClaimTheSameRecordTwice() throws Exception {
    Instant now = Instant.now();
    Set<String> allRecordIds = new HashSet<>();
    for (int i = 0; i < RECORD_COUNT; i++) {
      allRecordIds.add(saveDueRecord(String.valueOf(i)).getRecordId());
    }

    ExecutorService executor = Executors.newFixedThreadPool(WORKER_COUNT);
    CountDownLatch ready = new CountDownLatch(WORKER_COUNT);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<List<String>>> futures = new ArrayList<>();

    try {
      for (int i = 0; i < WORKER_COUNT; i++) {
        futures.add(
            executor.submit(
                () -> {
                  ready.countDown();
                  start.await();
                  return claimService.claimDueDeliveries(now).stream()
                      .map(WebhookDeliveryOutboxRecord::getRecordId)
                      .collect(Collectors.toList());
                }));
      }
      ready.await();
      start.countDown();

      List<String> claimedAcrossAllWorkers = new ArrayList<>();
      for (Future<List<String>> future : futures) {
        claimedAcrossAllWorkers.addAll(future.get(10, TimeUnit.SECONDS));
      }

      assertThat(claimedAcrossAllWorkers)
          .as("every record must be claimed exactly once across all concurrent workers combined")
          .hasSize(RECORD_COUNT);
      assertThat(new HashSet<>(claimedAcrossAllWorkers))
          .as("no record was claimed by more than one worker")
          .hasSize(RECORD_COUNT)
          .isEqualTo(allRecordIds);

      for (String recordId : allRecordIds) {
        WebhookDeliveryOutboxRecord persisted = outboxRepository.findById(recordId).orElseThrow();
        assertThat(persisted.getDeliveryStatus())
            .as("persisted status of outbox record %s", recordId)
            .isEqualTo(WebhookDeliveryStatus.IN_FLIGHT);
        assertThat(persisted.getClaimExpiresAt()).isAfter(now);
      }
    } finally {
      executor.shutdown();
    }
  }
}

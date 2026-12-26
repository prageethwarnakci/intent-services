package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iceventrelay;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.external.kafka.enabled=true",
      "intent.external.kafka.topic-prefix=intent-events-test",
      // Disable the real @Scheduled trigger for this test; each test drives the relay
      // explicitly so it isn't racing a background firing of the same method.
      "intent.kafka.relay.fixed-delay-ms=3600000"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class InternalEventOutboxRelayServiceTest {

  @Autowired private InternalEventOutboxRelayService relayService;
  @Autowired private InternalEventOutboxRecordRepository repository;
  @Autowired private MeterRegistry meterRegistry;
  @MockitoBean private KafkaTemplate<String, String> kafkaTemplate;

  @BeforeEach
  void resetFixtures() {
    // CR-013: claim() commits in its own REQUIRES_NEW transaction, on a separate connection from
    // whatever called it -- a class-level @Transactional test wrapper (this class's previous
    // approach) would leave the record this test just saved uncommitted and invisible to that
    // separate connection, so the claim would never see it. Use real commits and explicit
    // cleanup instead, matching how the rest of this codebase's integration tests are isolated.
    repository.deleteAll();
    Mockito.reset(kafkaTemplate);
  }

  private InternalEventOutboxRecord pendingRecord(String aggregateId) {
    InternalEventOutboxRecord record =
        new InternalEventOutboxRecord(
            "IntentValidatedEvent",
            aggregateId,
            "corr-" + aggregateId,
            "{\"body\":{\"intentId\":\"" + aggregateId + "\"}}");
    return repository.save(record);
  }

  @SuppressWarnings("unchecked")
  private CompletableFuture<SendResult<String, String>> successfulSend() {
    return CompletableFuture.completedFuture(mock(SendResult.class));
  }

  private CompletableFuture<SendResult<String, String>> failedSend(String message) {
    CompletableFuture<SendResult<String, String>> future = new CompletableFuture<>();
    future.completeExceptionally(new RuntimeException(message));
    return future;
  }

  @Test
  void relayPublishesPendingEventWithCloudEventsHeadersAndMarksPublished() {
    InternalEventOutboxRecord record = pendingRecord("INT-RELAY-001");
    when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(successfulSend());

    relayService.relayPendingEvents();

    @SuppressWarnings("unchecked")
    org.mockito.ArgumentCaptor<ProducerRecord<String, String>> captor =
        org.mockito.ArgumentCaptor.forClass(ProducerRecord.class);
    verify(kafkaTemplate).send(captor.capture());
    ProducerRecord<String, String> sent = captor.getValue();

    assertThat(sent.topic()).isEqualTo("intent-events-test");
    assertThat(sent.key()).isEqualTo("INT-RELAY-001");
    assertThat(headerValue(sent, "ce-specversion")).isEqualTo("1.0");
    assertThat(headerValue(sent, "ce-source")).isEqualTo("intent-controller-ms");
    assertThat(headerValue(sent, "ce-type")).isEqualTo("IntentValidatedEvent");
    assertThat(headerValue(sent, "ce-id")).isEqualTo(record.getRecordId());
    assertThat(headerValue(sent, "ce-subject")).isEqualTo("INT-RELAY-001");
    assertThat(headerValue(sent, "ce-correlationid")).isEqualTo("corr-INT-RELAY-001");
    assertThat(headerValue(sent, "content-type")).isEqualTo("application/json");

    InternalEventOutboxRecord reloaded = repository.findById(record.getRecordId()).orElseThrow();
    assertThat(reloaded.getPublishStatus()).isEqualTo(InternalEventOutboxStatus.PUBLISHED);
    assertThat(reloaded.getPublishedAt()).isNotNull();
  }

  @Test
  void relayMarksFailedAndRetainsRowWhenKafkaUnavailable() {
    InternalEventOutboxRecord record = pendingRecord("INT-RELAY-002");
    when(kafkaTemplate.send(any(ProducerRecord.class)))
        .thenReturn(failedSend("Kafka broker unavailable"));

    relayService.relayPendingEvents();

    InternalEventOutboxRecord reloaded = repository.findById(record.getRecordId()).orElseThrow();
    assertThat(reloaded.getPublishStatus()).isEqualTo(InternalEventOutboxStatus.FAILED);
    assertThat(reloaded.getAttemptCount()).isEqualTo(1);
    assertThat(reloaded.getLastError()).contains("Kafka broker unavailable");
  }

  @Test
  void relayRetriesAPreviouslyFailedRowOnTheNextPass() {
    InternalEventOutboxRecord record = pendingRecord("INT-RELAY-003");
    when(kafkaTemplate.send(any(ProducerRecord.class)))
        .thenReturn(failedSend("still down"))
        .thenReturn(successfulSend());

    relayService.relayPendingEvents();
    assertThat(repository.findById(record.getRecordId()).orElseThrow().getPublishStatus())
        .isEqualTo(InternalEventOutboxStatus.FAILED);

    relayService.relayPendingEvents();

    InternalEventOutboxRecord reloaded = repository.findById(record.getRecordId()).orElseThrow();
    assertThat(reloaded.getPublishStatus()).isEqualTo(InternalEventOutboxStatus.PUBLISHED);
  }

  @Test
  void relayDoesNotResendAnAlreadyPublishedEvent() {
    InternalEventOutboxRecord record = pendingRecord("INT-RELAY-004");
    record.markPublished(java.time.Instant.now());
    repository.save(record);

    relayService.relayPendingEvents();

    verifyNoInteractions(kafkaTemplate);
  }

  @Test
  void relayOnlySendsPendingOrFailedRowsAmongMixedState() {
    pendingRecord("INT-RELAY-005A");
    InternalEventOutboxRecord published = pendingRecord("INT-RELAY-005B");
    published.markPublished(java.time.Instant.now());
    repository.save(published);
    when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(successfulSend());

    relayService.relayPendingEvents();

    verify(kafkaTemplate, never())
        .send(
            org.mockito.ArgumentMatchers.argThat(
                (ProducerRecord<String, String> pr) -> "INT-RELAY-005B".equals(pr.key())));
  }

  @Test
  void concurrentRelayAttemptsOnTheSameRecordOnlyPublishOnce() throws Exception {
    // CR-013: simulates two IC MS replicas' relay workers both picking up the same due record in
    // the same polling window. Without the claim (an atomic conditional UPDATE to IN_PROGRESS
    // before ever calling Kafka), both would race to send; the claim's row-level lock means only
    // one caller's UPDATE can match, so only one ever reaches kafkaTemplate.send at all.
    InternalEventOutboxRecord record = pendingRecord("INT-RELAY-CONCURRENT-001");
    when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(successfulSend());
    java.time.Instant now = java.time.Instant.now();
    java.time.Instant staleClaimCutoff = now.minusSeconds(120);
    int concurrency = 8;
    java.util.concurrent.ExecutorService executor =
        java.util.concurrent.Executors.newFixedThreadPool(concurrency);
    java.util.concurrent.CountDownLatch ready =
        new java.util.concurrent.CountDownLatch(concurrency);
    java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);

    try {
      var futures =
          java.util.stream.IntStream.range(0, concurrency)
              .<java.util.concurrent.Future<?>>mapToObj(
                  ignored ->
                      executor.submit(
                          () -> {
                            ready.countDown();
                            start.await();
                            relayService.relayOne(record, now, staleClaimCutoff);
                            return null;
                          }))
              .toList();
      ready.await();
      start.countDown();
      for (var future : futures) {
        future.get(10, java.util.concurrent.TimeUnit.SECONDS);
      }
    } finally {
      executor.shutdown();
    }

    verify(kafkaTemplate, org.mockito.Mockito.times(1)).send(any(ProducerRecord.class));
    assertThat(repository.findById(record.getRecordId()).orElseThrow().getPublishStatus())
        .isEqualTo(InternalEventOutboxStatus.PUBLISHED);
  }

  @Test
  void internalEventOutboxBacklogGaugesReflectPendingAndFailedRowCounts() {
    // CR-011: ic_ms/ic_ms_specification.md:2356 requires tracking outbox backlog and relay
    // failures; today no MeterRegistry gauge is bound to this repository's PENDING/FAILED counts,
    // so an operator cannot alert on a growing internal-event outbox backlog.
    pendingRecord("INT-BACKLOG-PENDING-001");
    pendingRecord("INT-BACKLOG-PENDING-002");
    InternalEventOutboxRecord failed = pendingRecord("INT-BACKLOG-FAILED-001");
    failed.markFailed("Kafka broker unavailable");
    repository.save(failed);

    Gauge pendingGauge = meterRegistry.find("ic_ms_internal_event_outbox_pending_count").gauge();
    Gauge failedGauge = meterRegistry.find("ic_ms_internal_event_outbox_failed_count").gauge();

    assertThat(pendingGauge).isNotNull();
    assertThat(pendingGauge.value()).isEqualTo(2.0);
    assertThat(failedGauge).isNotNull();
    assertThat(failedGauge.value()).isEqualTo(1.0);
  }

  private String headerValue(ProducerRecord<String, String> record, String key) {
    var header = record.headers().lastHeader(key);
    return header == null
        ? null
        : new String(header.value(), java.nio.charset.StandardCharsets.UTF_8);
  }
}

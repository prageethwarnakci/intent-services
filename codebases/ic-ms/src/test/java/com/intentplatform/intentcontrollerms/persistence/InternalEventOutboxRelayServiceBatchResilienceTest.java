package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.intentplatform.intentcontrollerms.config.ExternalDependencyProperties;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

/**
 * Plain-Mockito unit tests (no Spring context, no shared JPA persistence context) for {@link
 * InternalEventOutboxRelayService}'s per-record failure isolation. A Spring-context test with a
 * spied repository cannot exercise this: within a single ambient transaction Hibernate's automatic
 * dirty checking flushes a mutated managed entity regardless of whether {@code save()} was stubbed
 * to throw, masking the very failure this test needs to simulate.
 */
class InternalEventOutboxRelayServiceBatchResilienceTest {

  @SuppressWarnings("unchecked")
  private static KafkaTemplate<String, String> newKafkaTemplateMock() {
    return mock(KafkaTemplate.class);
  }

  private static InternalEventOutboxRelayService newRelayService(
      InternalEventOutboxRecordRepository repository, KafkaTemplate<String, String> kafkaTemplate) {
    return new InternalEventOutboxRelayService(
        repository,
        kafkaTemplate,
        new ExternalDependencyProperties(
            null,
            null,
            new ExternalDependencyProperties.Kafka(true, "localhost:9092", "intent-events-test"),
            null));
  }

  private static InternalEventOutboxRecord pendingRecord(String aggregateId) {
    InternalEventOutboxRecord record =
        new InternalEventOutboxRecord(
            "IntentValidatedEvent",
            aggregateId,
            "corr-" + aggregateId,
            "{\"body\":{\"intentId\":\"" + aggregateId + "\"}}");
    // Normally populated by JPA's @PrePersist on save(); invoked directly here because this test
    // uses a mocked repository, so no real persistence ever occurs.
    record.prePersist();
    return record;
  }

  @SuppressWarnings("unchecked")
  private static CompletableFuture<SendResult<String, String>> successfulSend() {
    return CompletableFuture.completedFuture(mock(SendResult.class));
  }

  @Test
  void oneRecordsPersistenceFailureDoesNotAbortTheRestOfTheBatch() {
    InternalEventOutboxRecordRepository repository =
        mock(InternalEventOutboxRecordRepository.class);
    KafkaTemplate<String, String> kafkaTemplate = newKafkaTemplateMock();
    InternalEventOutboxRelayService relayService = newRelayService(repository, kafkaTemplate);

    InternalEventOutboxRecord poison = pendingRecord("INT-RELAY-006A");
    InternalEventOutboxRecord healthy = pendingRecord("INT-RELAY-006B");
    when(repository.findDuePublications(any(), any(), any(), any()))
        .thenReturn(List.of(poison, healthy));
    // CR-013: relayOne now claims each record (an atomic conditional UPDATE) before ever calling
    // Kafka; stub both as successfully claimed so this mocked repository behaves like the winning
    // worker in a real claim race, matching what this test is actually exercising.
    when(repository.claim(eq(poison.getRecordId()), any(), any(), any(), any(), any()))
        .thenReturn(1);
    when(repository.claim(eq(healthy.getRecordId()), any(), any(), any(), any(), any()))
        .thenReturn(1);
    when(repository.findById(poison.getRecordId())).thenReturn(java.util.Optional.of(poison));
    when(repository.findById(healthy.getRecordId())).thenReturn(java.util.Optional.of(healthy));
    when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(successfulSend());
    doThrow(new DataAccessResourceFailureException("simulated database outage"))
        .when(repository)
        .save(poison);

    relayService.relayPendingEvents();

    verify(kafkaTemplate, times(2)).send(any(ProducerRecord.class));
    verify(repository).save(poison);
    verify(repository).save(healthy);
    assertThat(healthy.getPublishStatus()).isEqualTo(InternalEventOutboxStatus.PUBLISHED);
  }

  @Test
  void relayOnePropagatesThePersistenceFailureSoTheCallerCanLogAndMoveOn() {
    InternalEventOutboxRecordRepository repository =
        mock(InternalEventOutboxRecordRepository.class);
    KafkaTemplate<String, String> kafkaTemplate = newKafkaTemplateMock();
    InternalEventOutboxRelayService relayService = newRelayService(repository, kafkaTemplate);

    InternalEventOutboxRecord outboxRecord = pendingRecord("INT-RELAY-007");
    when(repository.claim(eq(outboxRecord.getRecordId()), any(), any(), any(), any(), any()))
        .thenReturn(1);
    when(repository.findById(outboxRecord.getRecordId()))
        .thenReturn(java.util.Optional.of(outboxRecord));
    when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(successfulSend());
    doThrow(new DataAccessResourceFailureException("simulated database outage"))
        .when(repository)
        .save(outboxRecord);

    java.time.Instant now = java.time.Instant.now();
    assertThatThrownBy(() -> relayService.relayOne(outboxRecord, now, now.minusSeconds(120)))
        .isInstanceOf(DataAccessResourceFailureException.class);
  }

  @Test
  void relayOneSkipsWithoutCallingKafkaWhenAnotherWorkerAlreadyClaimedTheRecord() {
    InternalEventOutboxRecordRepository repository =
        mock(InternalEventOutboxRecordRepository.class);
    KafkaTemplate<String, String> kafkaTemplate = newKafkaTemplateMock();
    InternalEventOutboxRelayService relayService = newRelayService(repository, kafkaTemplate);

    InternalEventOutboxRecord outboxRecord = pendingRecord("INT-RELAY-008");
    when(repository.claim(eq(outboxRecord.getRecordId()), any(), any(), any(), any(), any()))
        .thenReturn(0);

    java.time.Instant now = java.time.Instant.now();
    relayService.relayOne(outboxRecord, now, now.minusSeconds(120));

    verify(kafkaTemplate, times(0)).send(any(ProducerRecord.class));
    verify(repository, times(0)).save(any());
  }
}

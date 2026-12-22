package com.intentplatform.intentcontrollerms.persistence;

import com.intentplatform.intentcontrollerms.config.ExternalDependencyProperties;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * CR-013: two IC MS replicas (or overlapping scheduler invocations) polling the same due-event set
 * could previously both send the same event to Kafka before either persisted its outcome, since
 * neither claimed the row first. {@link #relayOne} now claims a record (atomic conditional UPDATE
 * to {@code IN_PROGRESS}, see {@link InternalEventOutboxRecordRepository#claim}) before ever
 * calling {@link KafkaTemplate#send}; a worker that loses the claim never sends at all, rather than
 * racing to persist afterwards.
 */
@Service
@ConditionalOnProperty(prefix = "intent.external.kafka", name = "enabled", havingValue = "true")
public class InternalEventOutboxRelayService {

  private static final Logger LOG = LoggerFactory.getLogger(InternalEventOutboxRelayService.class);

  /**
   * How long a claim may remain {@code IN_PROGRESS} before another worker is allowed to reclaim it.
   * Must comfortably exceed how long a single publish attempt can realistically take, so a
   * still-in-flight attempt is never reclaimed out from under itself; exists so a worker that
   * claimed a record and then crashed doesn't leave it stuck forever.
   */
  private static final Duration CLAIM_STALENESS = Duration.ofMinutes(2);

  static final String CE_SPECVERSION = "1.0";
  static final String CE_SOURCE = "intent-controller-ms";

  private final InternalEventOutboxRecordRepository repository;
  private final KafkaTemplate<String, String> kafkaTemplate;
  private final String topic;

  public InternalEventOutboxRelayService(
      InternalEventOutboxRecordRepository repository,
      KafkaTemplate<String, String> kafkaTemplate,
      ExternalDependencyProperties externalDependencyProperties) {
    this.repository = repository;
    this.kafkaTemplate = kafkaTemplate;
    this.topic = externalDependencyProperties.kafka().topicPrefix();
  }

  // fixedDelayString alone only bounds the gap between the end of one execution and the start of
  // the next; Spring still runs the first execution at startup with its default zero initial
  // delay regardless of that value. An explicit initialDelayString tied to the same property is
  // required so raising fixed-delay-ms also pushes out the very first firing.
  @Scheduled(
      fixedDelayString = "${intent.kafka.relay.fixed-delay-ms:5000}",
      initialDelayString = "${intent.kafka.relay.fixed-delay-ms:5000}")
  public void relayPendingEvents() {
    Instant now = Instant.now();
    Instant staleClaimCutoff = now.minus(CLAIM_STALENESS);
    List<InternalEventOutboxRecord> due =
        repository.findDuePublications(
            InternalEventOutboxStatus.PENDING,
            InternalEventOutboxStatus.FAILED,
            InternalEventOutboxStatus.IN_PROGRESS,
            staleClaimCutoff);
    for (InternalEventOutboxRecord candidate : due) {
      try {
        relayOne(candidate, now, staleClaimCutoff);
      } catch (RuntimeException exception) {
        // A failure processing one record (Kafka or persistence) must not abort the rest of
        // this batch; the record is simply reconsidered on the next scheduled cycle.
        LOG.warn(
            "Failed to relay outbox record {}; it will be reconsidered on the next relay cycle",
            candidate.getRecordId(),
            exception);
      }
    }
  }

  void relayOne(InternalEventOutboxRecord candidate, Instant now, Instant staleClaimCutoff) {
    int claimed =
        repository.claim(
            candidate.getRecordId(),
            InternalEventOutboxStatus.PENDING,
            InternalEventOutboxStatus.FAILED,
            InternalEventOutboxStatus.IN_PROGRESS,
            now,
            staleClaimCutoff);
    if (claimed == 0) {
      // Another worker already claimed (or has already published/failed) this record since the
      // due-set was read; skip without ever calling Kafka, rather than racing to persist an
      // outcome afterwards.
      return;
    }
    InternalEventOutboxRecord record = repository.findById(candidate.getRecordId()).orElseThrow();
    try {
      kafkaTemplate.send(toProducerRecord(record)).get();
      record.markPublished(Instant.now());
    } catch (Exception exception) {
      record.markFailed(exception.getMessage());
    }
    try {
      repository.save(record);
    } catch (RuntimeException persistenceFailure) {
      // The Kafka send outcome above (success or failure) could not be durably recorded. If the
      // send actually succeeded, the record remains IN_PROGRESS in the database until the claim
      // staleness window elapses, and the next eligible relay cycle will resend it -- a duplicate
      // publish on the downstream topic. This is surfaced loudly rather than silently swallowed
      // because it is the one failure mode this service cannot fully prevent (no distributed
      // transaction spans Kafka and the database).
      LOG.error(
          "Failed to persist relay outcome for outbox record {}; a Kafka send that already "
              + "succeeded may be re-published once its claim goes stale",
          record.getRecordId(),
          persistenceFailure);
      throw persistenceFailure;
    }
  }

  private ProducerRecord<String, String> toProducerRecord(InternalEventOutboxRecord record) {
    ProducerRecord<String, String> producerRecord =
        new ProducerRecord<>(topic, record.getAggregateId(), record.getPayloadBody());
    header(producerRecord, "ce-specversion", CE_SPECVERSION);
    header(producerRecord, "ce-id", record.getRecordId());
    header(producerRecord, "ce-source", CE_SOURCE);
    header(producerRecord, "ce-type", record.getEventType());
    header(producerRecord, "ce-time", record.getCreatedAt().toString());
    header(producerRecord, "ce-subject", record.getAggregateId());
    header(producerRecord, "ce-correlationid", record.getCorrelationId());
    header(producerRecord, "content-type", "application/json");
    return producerRecord;
  }

  private void header(ProducerRecord<String, String> producerRecord, String key, String value) {
    if (value != null) {
      producerRecord.headers().add(key, value.getBytes(StandardCharsets.UTF_8));
    }
  }
}

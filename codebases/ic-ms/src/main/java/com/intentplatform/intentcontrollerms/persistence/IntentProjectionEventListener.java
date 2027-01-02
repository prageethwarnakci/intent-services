package com.intentplatform.intentcontrollerms.persistence;

import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Consumes the shared internal intent-management events topic and delegates recognised event types
 * to {@link IntentProjectionService}. Other event types on the same topic (for example {@code
 * IntentValidatedEvent}, which IC MS itself produces, or {@code IntentCallbackEvent}, which IC MS
 * does not consume) are ignored by the service layer rather than filtered here, so the ce-type
 * routing rule lives in one place.
 *
 * <p>{@link IntentProjectionService#project} records its inbox receipt and applies its projection
 * atomically, so a genuine concurrent-redelivery race surfaces here as a {@link
 * DataIntegrityViolationException} -- this listener treats that specific exception as a safe,
 * expected duplicate and acknowledges the record. Any other exception is left to propagate: this
 * container relies on offset commits being tied to successful listener completion (see {@code
 * spring.kafka.consumer.enable-auto-commit: false}), so an uncaught exception here prevents the
 * offset from committing and the broker redelivers the record for a retry.
 */
@Component
@ConditionalOnProperty(prefix = "intent.external.kafka", name = "enabled", havingValue = "true")
public class IntentProjectionEventListener {

  private static final Logger LOG = LoggerFactory.getLogger(IntentProjectionEventListener.class);

  private final IntentProjectionService projectionService;

  public IntentProjectionEventListener(IntentProjectionService projectionService) {
    this.projectionService = projectionService;
  }

  @KafkaListener(
      topics = "${intent.external.kafka.topic-prefix}",
      groupId = "${spring.kafka.consumer.group-id:intent-controller-ms}")
  public void onMessage(ConsumerRecord<String, String> record) {
    String eventType = headerValue(record, "ce-type");
    String eventId = headerValue(record, "ce-id");
    try {
      projectionService.project(eventType, eventId, record.value());
    } catch (DataIntegrityViolationException alreadyRecorded) {
      LOG.debug(
          "Ignoring {} (eventId={}); already recorded by a concurrent delivery",
          eventType,
          eventId);
    }
  }

  private String headerValue(ConsumerRecord<String, String> record, String key) {
    Header header = record.headers().lastHeader(key);
    return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
  }
}

package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

class IntentProjectionEventListenerTest {

  private final IntentProjectionService projectionService = mock(IntentProjectionService.class);
  private final IntentProjectionEventListener listener =
      new IntentProjectionEventListener(projectionService);

  private ConsumerRecord<String, String> recordWithHeaders(
      String ceType, String ceId, String payload) {
    ConsumerRecord<String, String> record =
        new ConsumerRecord<>("intent-events-test", 0, 0L, "INT-HOSP-2026-001", payload);
    if (ceType != null) {
      record.headers().add(new RecordHeader("ce-type", ceType.getBytes(StandardCharsets.UTF_8)));
    }
    if (ceId != null) {
      record.headers().add(new RecordHeader("ce-id", ceId.getBytes(StandardCharsets.UTF_8)));
    }
    return record;
  }

  @Test
  void onMessageExtractsCeTypeAndCeIdHeadersAndDelegatesToProjectionService() {
    String payload = "{\"body\":{\"intentId\":\"INT-HOSP-2026-001\"}}";
    ConsumerRecord<String, String> record =
        recordWithHeaders("IntentAssuranceEvent", "evt-assurance-1", payload);

    listener.onMessage(record);

    verify(projectionService).project("IntentAssuranceEvent", "evt-assurance-1", payload);
  }

  @Test
  void onMessageWithoutCeTypeHeaderPassesNullThrough() {
    String payload = "{\"body\":{}}";
    ConsumerRecord<String, String> record = recordWithHeaders(null, "evt-1", payload);

    listener.onMessage(record);

    verify(projectionService).project(isNull(), eq("evt-1"), eq(payload));
  }

  @Test
  void listenerDoesNotFilterEventTypesItDelegatesEverythingToTheProjectionService() {
    String payload = "{\"body\":{}}";
    listener.onMessage(recordWithHeaders("IntentCallbackEvent", "evt-callback-1", payload));

    verify(projectionService).project("IntentCallbackEvent", "evt-callback-1", payload);
  }

  @Test
  void aDataIntegrityViolationFromTheProjectionServiceIsSwallowedAsASafeDuplicateAck() {
    String payload = "{\"body\":{}}";
    ConsumerRecord<String, String> record =
        recordWithHeaders("IntentAssuranceEvent", "evt-duplicate-1", payload);
    doThrow(new DataIntegrityViolationException("duplicate event_id"))
        .when(projectionService)
        .project(any(), any(), any());

    assertThatCode(() -> listener.onMessage(record)).doesNotThrowAnyException();
  }

  @Test
  void anyOtherExceptionFromTheProjectionServicePropagatesSoKafkaRedelivers() {
    String payload = "{\"body\":{}}";
    ConsumerRecord<String, String> record =
        recordWithHeaders("IntentAssuranceEvent", "evt-real-failure-1", payload);
    doThrow(new IllegalStateException("simulated processing failure"))
        .when(projectionService)
        .project(any(), any(), any());

    assertThatThrownBy(() -> listener.onMessage(record)).isInstanceOf(IllegalStateException.class);
  }
}

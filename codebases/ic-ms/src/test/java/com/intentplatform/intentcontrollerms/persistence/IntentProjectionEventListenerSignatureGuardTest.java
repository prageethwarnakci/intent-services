package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;

/**
 * Pins {@link IntentProjectionEventListener#onMessage}'s method signature.
 *
 * <p>The owasp-suppressions.xml entry for CVE-2026-59278 relies on this exact signature: a single
 * {@link ConsumerRecord} parameter with a {@code void} return causes Spring Kafka's listener
 * adapter to resolve {@code conversionNeeded=false} at construction time, so the vulnerable {@code
 * DefaultKafkaHeaderMapper.toHeaders()} inbound path is never invoked. Changing the parameter type
 * (for example to {@code @Payload String}, {@code Message<?>}, or adding an {@code @Header}
 * parameter) or the return type would silently make that suppression's premise false. This test
 * fails loudly if that ever happens, instead of the suppression staying silently invalid.
 */
class IntentProjectionEventListenerSignatureGuardTest {

  @Test
  void onMessageSignatureStaysNonConvertibleForCve202659278Suppression()
      throws NoSuchMethodException {
    Method onMessage =
        IntentProjectionEventListener.class.getDeclaredMethod("onMessage", ConsumerRecord.class);

    assertThat(onMessage.getParameterCount()).isEqualTo(1);
    assertThat(onMessage.getParameterTypes()).containsExactly(ConsumerRecord.class);
    assertThat(onMessage.getReturnType()).isEqualTo(void.class);
  }
}

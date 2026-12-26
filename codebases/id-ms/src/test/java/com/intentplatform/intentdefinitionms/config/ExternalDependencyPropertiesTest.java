package com.intentplatform.intentdefinitionms.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * RESIL-07 (sdd/core/resilience/policy.md §1) requires every synchronous outbound call, including
 * Redis, to have a finite connection and request/response timeout. Mirrors {@link
 * WebhookDeliveryTimeoutProperties}'s default-when-null pattern for the same rule.
 */
class ExternalDependencyPropertiesTest {

  @Test
  void redisDefaultsConnectAndCommandTimeoutWhenOmitted() {
    ExternalDependencyProperties.Redis redis =
        new ExternalDependencyProperties.Redis(true, "localhost", 6379, "intent", null, null);

    assertThat(redis.connectTimeout()).isEqualTo(Duration.ofSeconds(2));
    assertThat(redis.commandTimeout()).isEqualTo(Duration.ofSeconds(10));
  }
}

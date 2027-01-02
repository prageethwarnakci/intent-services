package com.intentplatform.intentdefinitionms.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * RESIL-07's timeout budget for the id-ms-webhook-callback dependency: the HTTP client's connection
 * timeout and its request/response timeout. Bound from the same {@code intent.hub} namespace as
 * {@link HubDeliveryProperties}, which already governs this dependency's other settings, so the two
 * connect/request timeout values are environment-overridable configuration rather than hard-coded
 * in {@link com.intentplatform.intentdefinitionms.persistence.JdkWebhookDeliverySender} per {@code
 * sdd/core/resilience/policy.md} §1.
 */
@ConfigurationProperties(prefix = "intent.hub")
public record WebhookDeliveryTimeoutProperties(Duration connectTimeout, Duration requestTimeout) {

  public WebhookDeliveryTimeoutProperties {
    connectTimeout = connectTimeout == null ? Duration.ofSeconds(2) : connectTimeout;
    requestTimeout = requestTimeout == null ? Duration.ofSeconds(10) : requestTimeout;
  }
}

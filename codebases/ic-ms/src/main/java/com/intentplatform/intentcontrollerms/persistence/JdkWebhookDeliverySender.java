package com.intentplatform.intentcontrollerms.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentcontrollerms.config.HubDeliveryProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class JdkWebhookDeliverySender implements WebhookDeliverySender {

  /**
   * Named per ADR-001's {@code <service-name>-<dependency-name>} convention. One shared instance
   * covers every subscriber callback: ADR-001 defines one named configuration instance per logical
   * remote dependency, not per target host.
   */
  static final String CIRCUIT_BREAKER_NAME = "ic-ms-webhook-callback";

  private final ObjectMapper objectMapper;
  private final HttpClient httpClient;
  private final HubDeliveryProperties hubProperties;
  private final CallbackUrlValidator callbackUrlValidator;
  private final CircuitBreaker circuitBreaker;

  @Autowired
  public JdkWebhookDeliverySender(
      HubDeliveryProperties hubProperties,
      CallbackUrlValidator callbackUrlValidator,
      CircuitBreakerRegistry circuitBreakerRegistry) {
    this(
        hubProperties,
        callbackUrlValidator,
        new ObjectMapper(),
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
        circuitBreakerRegistry.circuitBreaker(CIRCUIT_BREAKER_NAME));
  }

  JdkWebhookDeliverySender(
      HubDeliveryProperties hubProperties,
      CallbackUrlValidator callbackUrlValidator,
      ObjectMapper objectMapper,
      HttpClient httpClient,
      CircuitBreaker circuitBreaker) {
    this.hubProperties = hubProperties;
    this.callbackUrlValidator = callbackUrlValidator;
    this.objectMapper = objectMapper;
    this.httpClient = httpClient;
    this.circuitBreaker = circuitBreaker;
  }

  /**
   * Guarded by a circuit breaker per ADR-001: connection failures, timeouts, HTTP 429, and HTTP 5xx
   * responses are thrown as {@link WebhookDeliveryFailedException} so the breaker records them as
   * remote failures. A validated client/business failure (HTTP 4xx other than 429) is returned as
   * an ordinary result instead, so it does not open the breaker and is not retried. Retry itself is
   * handled by the durable webhook outbox (see {@link WebhookDeliveryAttemptService}), not a
   * synchronous Resilience4j Retry aspect, per ADR-001's carve-out for asynchronous deliveries
   * already recorded in an outbox.
   */
  @Override
  public WebhookDeliveryResult send(String callbackUrl, String payloadBody) {
    Supplier<WebhookDeliveryResult> decorated =
        CircuitBreaker.decorateSupplier(
            circuitBreaker, () -> sendInternal(callbackUrl, payloadBody));
    return decorated.get();
  }

  private WebhookDeliveryResult sendInternal(String callbackUrl, String payloadBody) {
    try {
      callbackUrlValidator.validate(callbackUrl);
    } catch (IllegalArgumentException exception) {
      throw new WebhookDeliveryFailedException(
          "Webhook callback host failed delivery-time validation: " + exception.getMessage());
    }
    try {
      HttpRequest.Builder requestBuilder =
          HttpRequest.newBuilder(URI.create(callbackUrl))
              .timeout(Duration.ofSeconds(10))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(payloadBody, StandardCharsets.UTF_8));
      String correlationId = correlationIdFrom(payloadBody);
      if (correlationId != null && !correlationId.isBlank()) {
        requestBuilder.header("X-Correlation-Id", correlationId);
      }
      if (!hubProperties.authorizationHeader().isBlank()) {
        requestBuilder.header("Authorization", hubProperties.authorizationHeader());
      }
      HttpRequest request = requestBuilder.build();
      HttpResponse<String> response =
          httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      int statusCode = response.statusCode();
      if (statusCode == 429 || statusCode >= 500) {
        throw new WebhookDeliveryFailedException("Callback returned HTTP " + statusCode);
      }
      return new WebhookDeliveryResult(statusCode, response.body());
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new WebhookDeliveryFailedException("Webhook delivery was interrupted", exception);
    } catch (IOException exception) {
      throw new WebhookDeliveryFailedException("Unable to deliver webhook", exception);
    }
  }

  private String correlationIdFrom(String payloadBody) {
    try {
      return objectMapper.readTree(payloadBody).path("correlationId").asText(null);
    } catch (Exception exception) {
      return null;
    }
  }
}

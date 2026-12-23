package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentdefinitionms.config.HubDeliveryProperties;
import com.intentplatform.intentdefinitionms.config.WebhookDeliveryTimeoutProperties;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class JdkWebhookDeliverySender implements WebhookDeliverySender {

  /**
   * Named per ADR-001's {@code <service-name>-<dependency-name>} convention. One shared instance
   * covers every subscriber callback: ADR-001 defines one named configuration instance per logical
   * remote dependency, not per target host.
   */
  static final String CIRCUIT_BREAKER_NAME = "id-ms-webhook-callback";

  private final ObjectMapper objectMapper;
  private final HttpClient httpClient;

  private final HubDeliveryProperties hubProperties;
  private final CallbackUrlValidator callbackUrlValidator;

  /**
   * RESIL-07's request/response timeout leg for this dependency. The connection-timeout leg is
   * bound into {@link #httpClient} itself at construction time; this one is applied per-request in
   * {@link #send}, since {@link HttpClient} has no client-wide request timeout of its own.
   */
  private final Duration requestTimeout;

  @Autowired
  public JdkWebhookDeliverySender(
      HubDeliveryProperties hubProperties,
      CallbackUrlValidator callbackUrlValidator,
      WebhookDeliveryTimeoutProperties timeoutProperties) {
    this(
        hubProperties,
        callbackUrlValidator,
        new ObjectMapper(),
        HttpClient.newBuilder().connectTimeout(timeoutProperties.connectTimeout()).build(),
        timeoutProperties.requestTimeout());
  }

  JdkWebhookDeliverySender(
      HubDeliveryProperties hubProperties,
      CallbackUrlValidator callbackUrlValidator,
      ObjectMapper objectMapper,
      HttpClient httpClient) {
    this(hubProperties, callbackUrlValidator, objectMapper, httpClient, Duration.ofSeconds(10));
  }

  private JdkWebhookDeliverySender(
      HubDeliveryProperties hubProperties,
      CallbackUrlValidator callbackUrlValidator,
      ObjectMapper objectMapper,
      HttpClient httpClient,
      Duration requestTimeout) {
    this.hubProperties = hubProperties;
    this.callbackUrlValidator = callbackUrlValidator;
    this.objectMapper = objectMapper;
    this.httpClient = httpClient;
    this.requestTimeout = requestTimeout;
  }

  /**
   * Guarded by a circuit breaker per ADR-001: connection failures, timeouts, HTTP 429, and HTTP 5xx
   * responses are thrown as {@link WebhookDeliveryFailedException} so the breaker records them as
   * remote failures. A validated client/business failure (HTTP 4xx other than 429) is returned as
   * an ordinary result instead, so it does not open the breaker and is not retried.
   */
  @Override
  @CircuitBreaker(name = CIRCUIT_BREAKER_NAME)
  public WebhookDeliveryResult send(String callbackUrl, String payloadBody) {
    String host = URI.create(callbackUrl).getHost();
    InetAddress[] approvedAddresses;
    try {
      approvedAddresses = callbackUrlValidator.validate(callbackUrl);
    } catch (IllegalArgumentException exception) {
      throw new WebhookDeliveryFailedException(
          "Webhook callback host failed delivery-time validation: " + exception.getMessage());
    }
    // Pin the exact addresses just validated so HttpClient's own internal DNS resolution below
    // reuses them instead of re-resolving -- otherwise a hostile resolver could still answer
    // differently between the validate() call above and the connection this makes, reopening the
    // DNS-rebinding window CallbackUrlValidator exists to close. See PinnedHostnameResolution.
    boolean pinned = approvedAddresses.length > 0;
    if (pinned) {
      PinnedHostnameResolution.pin(host, approvedAddresses);
    }
    try {
      HttpRequest.Builder requestBuilder =
          HttpRequest.newBuilder(URI.create(callbackUrl))
              .timeout(requestTimeout)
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
    } finally {
      if (pinned) {
        PinnedHostnameResolution.unpin(host);
      }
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

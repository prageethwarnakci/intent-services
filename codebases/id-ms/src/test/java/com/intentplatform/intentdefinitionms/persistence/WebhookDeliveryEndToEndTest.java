package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentdefinitionms.config.HubDeliveryProperties;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises webhook delivery over a real loopback HTTP connection instead of mocking {@link
 * java.net.http.HttpClient}. Every layer below {@link WebhookDeliveryAttemptService} is real: the
 * real {@link JdkWebhookDeliverySender}, the real JDK {@code HttpClient}, and a real socket to an
 * embedded stub listener. Only the JPA outbox repository is mocked, since persistence itself is
 * covered elsewhere; this test proves the wire-level request (headers, exact body bytes) rather
 * than the Java call shape. Automates the "manual webhook delivery review" step the Slice 02
 * evidence pack's known-gaps section previously called out as needing a human-run listener.
 */
class WebhookDeliveryEndToEndTest {

  private HttpServer stubServer;
  private BlockingQueue<CapturedRequest> received;
  private volatile int stubResponseStatus;

  @BeforeEach
  void startStubServer() throws IOException {
    received = new LinkedBlockingQueue<>();
    stubResponseStatus = 204;
    stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    stubServer.createContext(
        "/webhook",
        exchange -> {
          try (InputStream body = exchange.getRequestBody()) {
            byte[] bytes = body.readAllBytes();
            received.add(
                new CapturedRequest(
                    exchange.getRequestMethod(),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    exchange.getRequestHeaders().getFirst("X-Correlation-Id"),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    new String(bytes, StandardCharsets.UTF_8)));
          }
          exchange.sendResponseHeaders(stubResponseStatus, -1);
          exchange.close();
        });
    stubServer.start();
  }

  @AfterEach
  void stopStubServer() {
    stubServer.stop(0);
  }

  private String callbackUrl() {
    return "http://127.0.0.1:" + stubServer.getAddress().getPort() + "/webhook";
  }

  private WebhookDeliveryAttemptService attemptServiceWithRealSender(
      WebhookDeliveryOutboxRepository outboxRepository, String authorizationHeader) {
    HubDeliveryProperties hubProperties =
        new HubDeliveryProperties(
            /* allowHttpCallbacks= */ true,
            /* allowPrivateNetworkCallbacks= */ true,
            authorizationHeader);
    JdkWebhookDeliverySender sender =
        new JdkWebhookDeliverySender(
            hubProperties,
            new CallbackUrlValidator(hubProperties),
            new ObjectMapper(),
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
    return new WebhookDeliveryAttemptService(
        outboxRepository, sender, mock(IdMsMetricsService.class));
  }

  @Test
  void deliversTheExactPayloadBytesAndHeadersOverARealHttpConnection() throws Exception {
    stubResponseStatus = 204;
    WebhookDeliveryOutboxRepository outboxRepository = mock(WebhookDeliveryOutboxRepository.class);
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
    WebhookDeliveryAttemptService attemptService =
        attemptServiceWithRealSender(outboxRepository, "Bearer callback-secret");
    String payload =
        "{\"eventId\":\"evt-e2e-001\",\"eventType\":\"IntentSpecificationStatusChangeEvent\","
            + "\"correlationId\":\"corr-e2e-001\"}";
    WebhookDeliveryOutboxRecord record =
        new WebhookDeliveryOutboxRecord(
            "sub-e2e-001",
            "evt-e2e-001",
            "IntentSpecificationStatusChangeEvent",
            callbackUrl(),
            "corr-e2e-001",
            payload);

    attemptService.attemptDelivery(record, Instant.now());

    CapturedRequest captured = received.poll(5, TimeUnit.SECONDS);
    assertThat(captured).as("stub listener should have received the webhook POST").isNotNull();
    assertThat(captured.method()).isEqualTo("POST");
    assertThat(captured.contentType()).isEqualTo("application/json");
    assertThat(captured.correlationId()).isEqualTo("corr-e2e-001");
    assertThat(captured.authorization()).isEqualTo("Bearer callback-secret");
    assertThat(captured.body()).isEqualTo(payload);
    assertThat(record.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.DELIVERED);
  }

  @Test
  void aFailingListenerLeavesTheRecordRetryableAfterStillReceivingTheRequest() throws Exception {
    stubResponseStatus = 500;
    WebhookDeliveryOutboxRepository outboxRepository = mock(WebhookDeliveryOutboxRepository.class);
    when(outboxRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
    WebhookDeliveryAttemptService attemptService =
        attemptServiceWithRealSender(outboxRepository, "");
    String payload =
        "{\"eventId\":\"evt-e2e-002\",\"eventType\":\"IntentSpecificationDeleteEvent\"}";
    WebhookDeliveryOutboxRecord record =
        new WebhookDeliveryOutboxRecord(
            "sub-e2e-002",
            "evt-e2e-002",
            "IntentSpecificationDeleteEvent",
            callbackUrl(),
            "corr-e2e-002",
            payload);

    attemptService.attemptDelivery(record, Instant.now());

    CapturedRequest captured = received.poll(5, TimeUnit.SECONDS);
    assertThat(captured)
        .as("the listener must still receive the request before failing")
        .isNotNull();
    assertThat(record.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.FAILED);
    assertThat(record.getNextAttemptAt()).isNotNull();
  }

  private record CapturedRequest(
      String method, String contentType, String correlationId, String authorization, String body) {}
}

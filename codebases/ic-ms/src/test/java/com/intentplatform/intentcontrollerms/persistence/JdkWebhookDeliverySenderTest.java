package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentcontrollerms.config.HubDeliveryProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.net.InetAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class JdkWebhookDeliverySenderTest {

  private static final CallbackUrlValidator.HostnameResolver PUBLIC_RESOLVER =
      hostname -> new InetAddress[] {InetAddress.getByName("203.0.113.10")};

  private static CircuitBreaker newCircuitBreaker() {
    return CircuitBreaker.ofDefaults(JdkWebhookDeliverySender.CIRCUIT_BREAKER_NAME);
  }

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void sendsConfiguredAuthorizationAndCorrelationHeaders() throws Exception {
    HttpClient httpClient = mock(HttpClient.class);
    HttpResponse<String> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(204);
    when(response.body()).thenReturn("");
    ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
    when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
        .thenReturn(response);
    HubDeliveryProperties hubProperties =
        new HubDeliveryProperties(false, false, "Bearer callback-secret");
    JdkWebhookDeliverySender sender =
        new JdkWebhookDeliverySender(
            hubProperties,
            new CallbackUrlValidator(hubProperties, PUBLIC_RESOLVER),
            new ObjectMapper(),
            httpClient,
            newCircuitBreaker());

    WebhookDeliveryResult result =
        sender.send(
            "https://consumer.example.com/listener/intent/events",
            "{\"correlationId\":\"corr-123\"}");

    assertThat(result.statusCode()).isEqualTo(204);
    assertThat(requestCaptor.getValue().headers().firstValue("Authorization"))
        .contains("Bearer callback-secret");
    assertThat(requestCaptor.getValue().headers().firstValue("X-Correlation-Id"))
        .contains("corr-123");
  }

  /**
   * IC-AC-030: the webhook is a plain HTTP POST carrying only the governed headers. No Kafka or
   * CloudEvents (ce-*) headers leak onto the webhook request.
   */
  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void deliversByPostWithOnlyGovernedHeaders() throws Exception {
    HttpClient httpClient = mock(HttpClient.class);
    HttpResponse<String> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(204);
    when(response.body()).thenReturn("");
    ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
    when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
        .thenReturn(response);
    HubDeliveryProperties hubProperties =
        new HubDeliveryProperties(false, false, "Bearer callback-secret");
    JdkWebhookDeliverySender sender =
        new JdkWebhookDeliverySender(
            hubProperties,
            new CallbackUrlValidator(hubProperties, PUBLIC_RESOLVER),
            new ObjectMapper(),
            httpClient,
            newCircuitBreaker());

    sender.send(
        "https://consumer.example.com/listener/intent/events", "{\"correlationId\":\"corr-123\"}");

    HttpRequest request = requestCaptor.getValue();
    assertThat(request.method()).isEqualTo("POST");
    assertThat(request.headers().map().keySet())
        .map(String::toLowerCase)
        .isSubsetOf(Set.of("content-type", "x-correlation-id", "authorization"))
        .noneMatch(name -> name.startsWith("ce-"));
    assertThat(request.headers().firstValue("Content-Type")).contains("application/json");
  }

  /** IC-AC-030 negative control: with no configured credential, no Authorization header is sent. */
  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void sendsNoAuthorizationHeaderWhenNoneIsConfigured() throws Exception {
    HttpClient httpClient = mock(HttpClient.class);
    HttpResponse<String> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(204);
    when(response.body()).thenReturn("");
    ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
    when(httpClient.send(requestCaptor.capture(), any(HttpResponse.BodyHandler.class)))
        .thenReturn(response);
    HubDeliveryProperties hubProperties = new HubDeliveryProperties(false, false, "");
    JdkWebhookDeliverySender sender =
        new JdkWebhookDeliverySender(
            hubProperties,
            new CallbackUrlValidator(hubProperties, PUBLIC_RESOLVER),
            new ObjectMapper(),
            httpClient,
            newCircuitBreaker());

    sender.send("https://consumer.example.com/listener/intent/events", "{}");

    HttpRequest request = requestCaptor.getValue();
    assertThat(request.method()).isEqualTo("POST");
    assertThat(request.headers().firstValue("Authorization")).isEmpty();
  }

  @Test
  void rejectsDeliveryWhenCallbackHostNowResolvesToAPrivateAddress() throws Exception {
    HttpClient httpClient = mock(HttpClient.class);
    HubDeliveryProperties hubProperties = new HubDeliveryProperties(false, false, "");
    CallbackUrlValidator.HostnameResolver rebindingResolver =
        hostname -> new InetAddress[] {InetAddress.getByName("127.0.0.1")};
    JdkWebhookDeliverySender sender =
        new JdkWebhookDeliverySender(
            hubProperties,
            new CallbackUrlValidator(hubProperties, rebindingResolver),
            new ObjectMapper(),
            httpClient,
            newCircuitBreaker());

    assertThatThrownBy(
            () ->
                sender.send(
                    "https://consumer.example.com/listener/intent/events",
                    "{\"correlationId\":\"corr-999\"}"))
        .isInstanceOf(WebhookDeliveryFailedException.class)
        .hasMessageContaining("delivery-time validation");
    verifyNoInteractions(httpClient);
  }

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void treatsHttp5xxAsARemoteFailureEligibleForTheCircuitBreaker() throws Exception {
    HttpClient httpClient = mock(HttpClient.class);
    HttpResponse<String> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(503);
    when(httpClient.send(any(), any(HttpResponse.BodyHandler.class))).thenReturn(response);
    HubDeliveryProperties hubProperties = new HubDeliveryProperties(false, false, "");
    JdkWebhookDeliverySender sender =
        new JdkWebhookDeliverySender(
            hubProperties,
            new CallbackUrlValidator(hubProperties, PUBLIC_RESOLVER),
            new ObjectMapper(),
            httpClient,
            newCircuitBreaker());

    assertThatThrownBy(
            () -> sender.send("https://consumer.example.com/listener/intent/events", "{}"))
        .isInstanceOf(WebhookDeliveryFailedException.class)
        .hasMessageContaining("503");
  }

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void treatsHttp429AsARemoteFailureEligibleForTheCircuitBreaker() throws Exception {
    HttpClient httpClient = mock(HttpClient.class);
    HttpResponse<String> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(429);
    when(httpClient.send(any(), any(HttpResponse.BodyHandler.class))).thenReturn(response);
    HubDeliveryProperties hubProperties = new HubDeliveryProperties(false, false, "");
    JdkWebhookDeliverySender sender =
        new JdkWebhookDeliverySender(
            hubProperties,
            new CallbackUrlValidator(hubProperties, PUBLIC_RESOLVER),
            new ObjectMapper(),
            httpClient,
            newCircuitBreaker());

    assertThatThrownBy(
            () -> sender.send("https://consumer.example.com/listener/intent/events", "{}"))
        .isInstanceOf(WebhookDeliveryFailedException.class)
        .hasMessageContaining("429");
  }

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void treatsValidatedClientFailureAsAnOrdinaryResultNotAFailure() throws Exception {
    HttpClient httpClient = mock(HttpClient.class);
    HttpResponse<String> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(404);
    when(response.body()).thenReturn("not found");
    when(httpClient.send(any(), any(HttpResponse.BodyHandler.class))).thenReturn(response);
    HubDeliveryProperties hubProperties = new HubDeliveryProperties(false, false, "");
    JdkWebhookDeliverySender sender =
        new JdkWebhookDeliverySender(
            hubProperties,
            new CallbackUrlValidator(hubProperties, PUBLIC_RESOLVER),
            new ObjectMapper(),
            httpClient,
            newCircuitBreaker());

    WebhookDeliveryResult result =
        sender.send("https://consumer.example.com/listener/intent/events", "{}");

    assertThat(result.statusCode()).isEqualTo(404);
    assertThat(result.isSuccessful()).isFalse();
  }
}

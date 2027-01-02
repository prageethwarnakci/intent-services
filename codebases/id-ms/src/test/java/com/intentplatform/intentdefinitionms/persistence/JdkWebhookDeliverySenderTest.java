package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentdefinitionms.config.HubDeliveryProperties;
import java.net.InetAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class JdkWebhookDeliverySenderTest {

  private static final CallbackUrlValidator.HostnameResolver PUBLIC_RESOLVER =
      hostname -> new InetAddress[] {InetAddress.getByName("203.0.113.10")};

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
            httpClient);

    WebhookDeliveryResult result =
        sender.send(
            "https://consumer.example.com/listener/events", "{\"correlationId\":\"corr-123\"}");

    assertThat(result.statusCode()).isEqualTo(204);
    assertThat(requestCaptor.getValue().headers().firstValue("Authorization"))
        .contains("Bearer callback-secret");
    assertThat(requestCaptor.getValue().headers().firstValue("X-Correlation-Id"))
        .contains("corr-123");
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
            httpClient);

    assertThatThrownBy(
            () ->
                sender.send(
                    "https://consumer.example.com/listener/events",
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
            httpClient);

    assertThatThrownBy(() -> sender.send("https://consumer.example.com/listener/events", "{}"))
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
            httpClient);

    assertThatThrownBy(() -> sender.send("https://consumer.example.com/listener/events", "{}"))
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
            httpClient);

    WebhookDeliveryResult result =
        sender.send("https://consumer.example.com/listener/events", "{}");

    assertThat(result.statusCode()).isEqualTo(404);
    assertThat(result.isSuccessful()).isFalse();
  }

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void pinsTheValidatedAddressDuringTheCallAndUnpinsItAfterwards() throws Exception {
    HttpClient httpClient = mock(HttpClient.class);
    HttpResponse<String> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(204);
    when(response.body()).thenReturn("");
    InetAddress[] pinnedDuringCall = new InetAddress[1];
    when(httpClient.send(any(), any(HttpResponse.BodyHandler.class)))
        .thenAnswer(
            invocation -> {
              pinnedDuringCall[0] =
                  singleAddressOrNull(PinnedHostnameResolution.lookup("consumer.example.com"));
              return response;
            });
    HubDeliveryProperties hubProperties = new HubDeliveryProperties(false, false, "");
    JdkWebhookDeliverySender sender =
        new JdkWebhookDeliverySender(
            hubProperties,
            new CallbackUrlValidator(hubProperties, PUBLIC_RESOLVER),
            new ObjectMapper(),
            httpClient);

    sender.send("https://consumer.example.com/listener/events", "{}");

    assertThat(pinnedDuringCall[0]).isEqualTo(InetAddress.getByName("203.0.113.10"));
    assertThat(PinnedHostnameResolution.lookup("consumer.example.com"))
        .as("pin must be cleared once the call completes")
        .isNull();
  }

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void doesNotPinWhenPrivateNetworkCallbacksAreAllowedSinceNothingWasResolved() throws Exception {
    HttpClient httpClient = mock(HttpClient.class);
    HttpResponse<String> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(204);
    when(response.body()).thenReturn("");
    when(httpClient.send(any(), any(HttpResponse.BodyHandler.class))).thenReturn(response);
    HubDeliveryProperties hubProperties = new HubDeliveryProperties(false, true, "");
    JdkWebhookDeliverySender sender =
        new JdkWebhookDeliverySender(
            hubProperties,
            new CallbackUrlValidator(
                hubProperties,
                hostname -> {
                  throw new AssertionError("resolver must not be consulted");
                }),
            new ObjectMapper(),
            httpClient);

    sender.send("https://internal.example.com/listener/events", "{}");

    assertThat(PinnedHostnameResolution.lookup("internal.example.com")).isNull();
  }

  private static InetAddress singleAddressOrNull(InetAddress[] addresses) {
    return addresses == null || addresses.length == 0 ? null : addresses[0];
  }
}

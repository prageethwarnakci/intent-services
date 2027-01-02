package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentdefinitionms.config.HubDeliveryProperties;
import java.net.InetAddress;
import org.junit.jupiter.api.Test;

class CallbackUrlValidatorTest {

  private static final CallbackUrlValidator.HostnameResolver PUBLIC_RESOLVER =
      hostname -> new InetAddress[] {InetAddress.getByName("203.0.113.10")};

  @Test
  void allowsAPubliclyResolvingHttpsCallbackAndReturnsTheApprovedAddresses() throws Exception {
    HubDeliveryProperties hubProperties = new HubDeliveryProperties(false, false, "");
    CallbackUrlValidator validator = new CallbackUrlValidator(hubProperties, PUBLIC_RESOLVER);

    InetAddress[] approved = validator.validate("https://consumer.example.com/listener/events");

    assertThat(approved).containsExactly(InetAddress.getByName("203.0.113.10"));
  }

  @Test
  void skipsResolutionAndReturnsNoAddressesWhenPrivateNetworkCallbacksAreAllowed() {
    HubDeliveryProperties hubProperties = new HubDeliveryProperties(false, true, "");
    CallbackUrlValidator.HostnameResolver unusedResolver =
        hostname -> {
          throw new AssertionError(
              "resolver must not be consulted when private networks are allowed");
        };
    CallbackUrlValidator validator = new CallbackUrlValidator(hubProperties, unusedResolver);

    InetAddress[] approved = validator.validate("https://internal.example.com/listener/events");

    assertThat(approved).isEmpty();
  }

  @Test
  void rejectsAHostResolvingToAPrivateAddress() {
    HubDeliveryProperties hubProperties = new HubDeliveryProperties(false, false, "");
    CallbackUrlValidator.HostnameResolver privateResolver =
        hostname -> new InetAddress[] {InetAddress.getByName("10.0.0.5")};
    CallbackUrlValidator validator = new CallbackUrlValidator(hubProperties, privateResolver);

    assertThatThrownBy(() -> validator.validate("https://consumer.example.com/listener/events"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Private or local callback host is not allowed");
  }

  @Test
  void failsClosedWhenHostnameResolutionThrows() {
    HubDeliveryProperties hubProperties = new HubDeliveryProperties(false, false, "");
    CallbackUrlValidator.HostnameResolver failingResolver =
        hostname -> {
          throw new java.net.UnknownHostException(hostname);
        };
    CallbackUrlValidator validator = new CallbackUrlValidator(hubProperties, failingResolver);

    assertThatThrownBy(() -> validator.validate("https://consumer.example.com/listener/events"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Private or local callback host is not allowed");
  }

  @Test
  void rejectsAnHttpCallbackWhenHttpCallbacksAreNotAllowed() {
    HubDeliveryProperties hubProperties = new HubDeliveryProperties(false, false, "");
    CallbackUrlValidator validator = new CallbackUrlValidator(hubProperties, PUBLIC_RESOLVER);

    assertThatThrownBy(() -> validator.validate("http://consumer.example.com/listener/events"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Unsupported scheme");
  }

  @Test
  void allowsAnHttpCallbackOnlyWhenHttpCallbacksAreExplicitlyAllowed() throws Exception {
    HubDeliveryProperties hubProperties = new HubDeliveryProperties(true, false, "");
    CallbackUrlValidator validator = new CallbackUrlValidator(hubProperties, PUBLIC_RESOLVER);

    assertThat(validator.validate("http://consumer.example.com/listener/events"))
        .containsExactly(InetAddress.getByName("203.0.113.10"));
  }
}

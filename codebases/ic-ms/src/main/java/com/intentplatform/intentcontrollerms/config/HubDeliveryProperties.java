package com.intentplatform.intentcontrollerms.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "intent.hub")
public record HubDeliveryProperties(
    boolean allowHttpCallbacks, boolean allowPrivateNetworkCallbacks, String authorizationHeader) {

  public HubDeliveryProperties {
    authorizationHeader = authorizationHeader == null ? "" : authorizationHeader.trim();
  }
}

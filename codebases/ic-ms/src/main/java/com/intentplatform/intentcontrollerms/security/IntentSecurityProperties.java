package com.intentplatform.intentcontrollerms.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "intent.security")
public record IntentSecurityProperties(
    String jwtSecret, String issuer, String audience, String rolesClaim) {

  public IntentSecurityProperties {
    if (jwtSecret == null || jwtSecret.isBlank()) {
      throw new IllegalArgumentException(
          "intent.security.jwt-secret is required outside the local profile");
    }
    if (issuer == null || issuer.isBlank()) {
      throw new IllegalArgumentException(
          "intent.security.issuer is required outside the local profile");
    }
    if (audience == null || audience.isBlank()) {
      throw new IllegalArgumentException(
          "intent.security.audience is required outside the local profile");
    }
    rolesClaim = rolesClaim == null || rolesClaim.isBlank() ? "roles" : rolesClaim;
  }
}

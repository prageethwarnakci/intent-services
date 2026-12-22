package com.intentplatform.intentdefinitionms.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings of the service decoder. {@code audience} is the one value a service token's {@code aud}
 * must hold. It is separate from {@code intent.security.audience}, which keeps serving gateway and
 * human tokens, and defaults to {@code id-ms} on every tier.
 */
@ConfigurationProperties(prefix = "intent.security.service-jwt")
public record ServiceJwtProperties(String audience) {

  static final String DEFAULT_AUDIENCE = "id-ms";

  public ServiceJwtProperties {
    if (audience == null) {
      audience = DEFAULT_AUDIENCE;
    } else if (audience.isBlank()) {
      throw new IllegalArgumentException("intent.security.service-jwt.audience must not be blank");
    }
  }
}

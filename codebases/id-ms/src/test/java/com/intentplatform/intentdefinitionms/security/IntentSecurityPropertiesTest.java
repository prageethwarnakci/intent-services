package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class IntentSecurityPropertiesTest {

  @Test
  void nonLocalConfigurationCannotFallBackToEmbeddedSigningSecret() {
    assertThatThrownBy(
            () ->
                new IntentSecurityProperties(
                    null, "https://issuer.example", "intent-definition-ms", "roles"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("jwt-secret is required");
  }
}

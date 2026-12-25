package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The service decoder's own audience setting (OpenSpec change {@code kms-signed-service-jwt}, slice
 * S1, task 2.9): {@code intent.security.service-jwt.audience}, default {@code id-ms}. A blank value
 * stops start-up with the exception type, and the property name in the message, that {@link
 * IntentSecurityProperties} uses for its own blank values.
 */
class ServiceJwtPropertiesTest {

  @Test
  @DisplayName("Service JWT audience: an unset audience defaults to id-ms")
  void anUnsetAudienceDefaultsToIdMs() {
    assertThat(new ServiceJwtProperties(null).audience()).isEqualTo("id-ms");
  }

  @Test
  @DisplayName("Service JWT audience: an explicit audience is kept as given")
  void anExplicitAudienceIsKept() {
    assertThat(new ServiceJwtProperties("another-audience").audience())
        .isEqualTo("another-audience");
  }

  @ParameterizedTest(name = "the blank audience \"{0}\" is rejected")
  @ValueSource(strings = {"", " ", "\t"})
  @DisplayName("Service JWT audience: a blank audience stops start-up, naming the property")
  void aBlankAudienceIsRejected(String blank) {
    assertThatThrownBy(() -> new ServiceJwtProperties(blank))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("intent.security.service-jwt.audience");
  }
}

package com.intentplatform.intentcontrollerms.client;

import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class IdMsClientPropertiesTest {

  private static final String VALID_SECRET = "a".repeat(32);

  @Test
  void constructionSucceedsWithAValidSecretIssuerAndAudience() {
    assertThatNoException()
        .isThrownBy(
            () ->
                new IdMsClientProperties(
                    null, Duration.ofMinutes(5), VALID_SECRET, "issuer", "audience", null));
  }

  @Test
  void rejectsASecretShorterThanTheHs256Minimum() {
    String tooShort = "a".repeat(31);

    assertThatThrownBy(
            () ->
                new IdMsClientProperties(
                    null, Duration.ofMinutes(5), tooShort, "issuer", "audience", null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("32 bytes");
  }

  @Test
  void rejectsABlankSecret() {
    assertThatThrownBy(
            () ->
                new IdMsClientProperties(
                    null, Duration.ofMinutes(5), " ", "issuer", "audience", null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("service-jwt-secret is required");
  }

  @Test
  void rejectsAMissingIssuer() {
    assertThatThrownBy(
            () ->
                new IdMsClientProperties(
                    null, Duration.ofMinutes(5), VALID_SECRET, null, "audience", null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("service-jwt-issuer is required");
  }

  @Test
  void rejectsAMissingAudience() {
    assertThatThrownBy(
            () ->
                new IdMsClientProperties(
                    null, Duration.ofMinutes(5), VALID_SECRET, "issuer", null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("service-jwt-audience is required");
  }

  @Test
  void defaultsServiceJwtRoleToDevopsWhenBlank() {
    IdMsClientProperties properties =
        new IdMsClientProperties(
            null, Duration.ofMinutes(5), VALID_SECRET, "issuer", "audience", null);

    org.assertj.core.api.Assertions.assertThat(properties.serviceJwtRole()).isEqualTo("devops");
  }
}

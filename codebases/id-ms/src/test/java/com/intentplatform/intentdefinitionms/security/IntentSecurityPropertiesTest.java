package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The settings of the normal decoder and the local key (issue 1773; ID MS Specification section
 * 3.15, Service JWT): the secret, the issuer and the audience are settings of the local tier. A
 * deployed tier starts without them, so binding accepts them unset; the local tier's decoders
 * refuse to start when one is unset or blank, naming it, because only the {@code local} profile has
 * defaults.
 */
class IntentSecurityPropertiesTest {

  @Test
  void nonLocalConfigurationCannotFallBackToEmbeddedSigningSecret() {
    assertThatThrownBy(
            () ->
                new IntentSecurityProperties(
                        null, "https://issuer.example", "intent-definition-ms", "roles")
                    .requireLocalTierSettings())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("jwt-secret is required");
  }

  @Test
  @DisplayName("Binding: the deployed tier binds with no secret, issuer or audience")
  void theDeployedTierBindsWithoutTheLocalSettings() {
    IntentSecurityProperties properties = new IntentSecurityProperties(null, null, null, null);

    assertThat(properties.jwtSecret()).isNull();
    assertThat(properties.rolesClaim()).isEqualTo("roles");
  }

  @ParameterizedTest(name = "a secret of \"{0}\" stops the local tier")
  @NullAndEmptySource
  @ValueSource(strings = {" ", "\t"})
  @DisplayName("Local tier: an unset or blank secret stops start-up, naming the setting")
  void anUnsetOrBlankSecretStopsTheLocalTier(String secret) {
    assertThatThrownBy(
            () ->
                new IntentSecurityProperties(secret, "https://issuer.example", "aud", "roles")
                    .requireLocalTierSettings())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("intent.security.jwt-secret");
  }

  @ParameterizedTest(name = "an issuer of \"{0}\" stops the local tier")
  @NullAndEmptySource
  @ValueSource(strings = {" "})
  @DisplayName("Local tier: an unset or blank issuer stops start-up, naming the setting")
  void anUnsetOrBlankIssuerStopsTheLocalTier(String issuer) {
    assertThatThrownBy(
            () ->
                new IntentSecurityProperties("a-secret", issuer, "aud", "roles")
                    .requireLocalTierSettings())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("intent.security.issuer");
  }

  @ParameterizedTest(name = "an audience of \"{0}\" stops the local tier")
  @NullAndEmptySource
  @ValueSource(strings = {" "})
  @DisplayName("Local tier: an unset or blank audience stops start-up, naming the setting")
  void anUnsetOrBlankAudienceStopsTheLocalTier(String audience) {
    assertThatThrownBy(
            () ->
                new IntentSecurityProperties("a-secret", "https://issuer.example", audience, null)
                    .requireLocalTierSettings())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("intent.security.audience");
  }

  @Test
  @DisplayName("Local tier: complete settings pass")
  void completeSettingsPassTheLocalTier() {
    IntentSecurityProperties properties =
        new IntentSecurityProperties("a-secret", "https://issuer.example", "aud", "roles");

    assertThat(properties.requireLocalTierSettings()).isSameAs(properties);
  }
}

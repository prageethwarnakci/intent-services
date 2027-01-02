package com.intentplatform.intentdefinitionms.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The token settings. {@code rolesClaim} serves both decoders on every tier (default {@code
 * roles}). The secret, the issuer and the audience are settings of the local tier only (see {@link
 * SecurityTier}): the normal decoder and the local service key use them, a deployed tier starts
 * without them and never reads them, and only the {@code local} profile gives them defaults.
 */
@ConfigurationProperties(prefix = "intent.security")
public record IntentSecurityProperties(
    String jwtSecret, String issuer, String audience, String rolesClaim) {

  public IntentSecurityProperties {
    rolesClaim = rolesClaim == null || rolesClaim.isBlank() ? "roles" : rolesClaim;
  }

  /**
   * Returns these settings when the secret, the issuer and the audience are all set, for the
   * decoders of the local tier; otherwise stops start-up naming the first one that is unset or
   * blank. There is no built-in fallback for any of them.
   */
  public IntentSecurityProperties requireLocalTierSettings() {
    requireSet("intent.security.jwt-secret", jwtSecret);
    requireSet("intent.security.issuer", issuer);
    requireSet("intent.security.audience", audience);
    return this;
  }

  private static void requireSet(String name, String value) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(
          name + " is required in the local and kind profiles and has no default outside local");
    }
  }
}

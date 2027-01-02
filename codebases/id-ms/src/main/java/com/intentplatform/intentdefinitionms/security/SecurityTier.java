package com.intentplatform.intentdefinitionms.security;

/**
 * The two tiers of token verification, as Spring profile expressions (ID MS Specification section
 * 3.15, Service JWT). The tier is the active profile; there is no setting of its own.
 *
 * <p>The local tier is the local devbox ({@code local}), the local kind cluster ({@code kind}) and
 * a process started with no profile at all, which Spring runs under its {@code default} profile
 * (the test classpath does). It keeps the normal decoder and verifies a service token with the
 * locally configured HS256 key. Outside {@code local} that key has no default, so a process started
 * with no profile and no key stops at start-up.
 *
 * <p>Every other profile is a deployed tier ({@code prod}, which the non-production and production
 * tiers both use): a service token is verified ES256 with the public key its {@code kid} names, no
 * normal decoder exists, and no local key is read.
 *
 * <p>A local-tier profile must be the only active profile: with any other profile start-up stops
 * ({@link SecurityTierProfileGuard}), so {@code prod,local} can never select the local tier.
 */
final class SecurityTier {

  /** The local devbox, the local kind cluster, or no profile chosen. */
  static final String LOCAL = "local | kind | default";

  /** Every profile that is not the local tier. */
  static final String DEPLOYED = "!local & !kind & !default";

  private SecurityTier() {}
}

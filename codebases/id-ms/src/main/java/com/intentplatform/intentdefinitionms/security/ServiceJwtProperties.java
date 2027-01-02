package com.intentplatform.intentdefinitionms.security;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Settings of the service decoder. {@code audience} is the one value a service token's {@code aud}
 * must hold. It is separate from {@code intent.security.audience}, which keeps serving gateway and
 * human tokens, and defaults to {@code id-ms} on every tier.
 *
 * <p>{@code keyReconcileInterval} is the interval at which a deployed tier reads the three signing
 * aliases and evicts cached public keys that sit under none of them ({@code
 * INTENT_SERVICE_JWT_KEY_RECONCILE_INTERVAL}); it defaults to five minutes.
 *
 * <p>The bounds on the public key lookups of a deployed tier (see {@link ServiceKeyLookupGate}):
 * {@code keyLookupTimeout}, the longest a lookup is waited for ({@code
 * INTENT_SERVICE_JWT_KEY_LOOKUP_TIMEOUT}, 2 seconds); {@code keyLookupMaxConcurrent}, the most
 * lookups in flight at once ({@code INTENT_SERVICE_JWT_KEY_LOOKUP_MAX_CONCURRENT}, 4); {@code
 * keyLookupMaxPerSecond}, the most lookups started in any one second ({@code
 * INTENT_SERVICE_JWT_KEY_LOOKUP_MAX_PER_SECOND}, 10); {@code keyRejectedTtl}, how long a rejected
 * {@code kid} is remembered ({@code INTENT_SERVICE_JWT_KEY_REJECTED_TTL}, 5 minutes); and {@code
 * keyRejectedMaxEntries}, the most rejected {@code kid} values remembered at once ({@code
 * INTENT_SERVICE_JWT_KEY_REJECTED_MAX_ENTRIES}, 1024).
 *
 * <p>Every duration and number must be positive. An unparsable value is refused by the binder, a
 * non-positive one here; either stops start-up naming the setting.
 */
@ConfigurationProperties(prefix = "intent.security.service-jwt")
public record ServiceJwtProperties(
    String audience,
    Duration keyReconcileInterval,
    Duration keyLookupTimeout,
    Integer keyLookupMaxConcurrent,
    Integer keyLookupMaxPerSecond,
    Duration keyRejectedTtl,
    Integer keyRejectedMaxEntries) {

  static final String DEFAULT_AUDIENCE = "id-ms";

  static final Duration DEFAULT_KEY_RECONCILE_INTERVAL = Duration.ofMinutes(5);

  static final Duration DEFAULT_KEY_LOOKUP_TIMEOUT = Duration.ofSeconds(2);

  static final int DEFAULT_KEY_LOOKUP_MAX_CONCURRENT = 4;

  static final int DEFAULT_KEY_LOOKUP_MAX_PER_SECOND = 10;

  static final Duration DEFAULT_KEY_REJECTED_TTL = Duration.ofMinutes(5);

  static final int DEFAULT_KEY_REJECTED_MAX_ENTRIES = 1024;

  private static final String PREFIX = "intent.security.service-jwt.";

  @ConstructorBinding
  public ServiceJwtProperties {
    if (audience == null) {
      audience = DEFAULT_AUDIENCE;
    } else if (audience.isBlank()) {
      throw new IllegalArgumentException(PREFIX + "audience must not be blank");
    }
    keyReconcileInterval =
        positive(keyReconcileInterval, DEFAULT_KEY_RECONCILE_INTERVAL, "key-reconcile-interval");
    keyLookupTimeout = positive(keyLookupTimeout, DEFAULT_KEY_LOOKUP_TIMEOUT, "key-lookup-timeout");
    keyLookupMaxConcurrent =
        positive(
            keyLookupMaxConcurrent, DEFAULT_KEY_LOOKUP_MAX_CONCURRENT, "key-lookup-max-concurrent");
    keyLookupMaxPerSecond =
        positive(
            keyLookupMaxPerSecond, DEFAULT_KEY_LOOKUP_MAX_PER_SECOND, "key-lookup-max-per-second");
    keyRejectedTtl = positive(keyRejectedTtl, DEFAULT_KEY_REJECTED_TTL, "key-rejected-ttl");
    keyRejectedMaxEntries =
        positive(
            keyRejectedMaxEntries, DEFAULT_KEY_REJECTED_MAX_ENTRIES, "key-rejected-max-entries");
  }

  public ServiceJwtProperties(String audience) {
    this(audience, null, null, null, null, null, null);
  }

  private static Duration positive(Duration value, Duration fallback, String setting) {
    if (value == null) {
      return fallback;
    }
    if (value.isZero() || value.isNegative()) {
      throw new IllegalArgumentException(PREFIX + setting + " must be positive");
    }
    return value;
  }

  private static Integer positive(Integer value, int fallback, String setting) {
    if (value == null) {
      return fallback;
    }
    if (value <= 0) {
      throw new IllegalArgumentException(PREFIX + setting + " must be positive");
    }
    return value;
  }
}

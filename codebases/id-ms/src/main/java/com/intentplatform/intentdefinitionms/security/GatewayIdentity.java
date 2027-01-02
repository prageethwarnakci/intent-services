package com.intentplatform.intentdefinitionms.security;

import java.util.Optional;

/**
 * The configured gateway identity, checked once at start-up (ID MS Specification section 3.15,
 * Gateway call; ID-AC-142). A value is a mesh identity when it is {@code spiffe://} followed by a
 * non-empty path, holds no whitespace or control character and is at most 512 characters long; any
 * other value stops start-up, naming the setting. When the setting is required, the {@code kind}
 * profile and every deployed tier, an unset or blank value stops start-up too. The {@code local}
 * development profile, and a process with no profile, may run without it, and then no request is a
 * gateway call.
 */
public final class GatewayIdentity {

  /** The setting, as named in the specification and the chart. */
  static final String SETTING = "INTENT_SECURITY_GATEWAY_IDENTITY";

  /** The property that the setting binds to. */
  static final String PROPERTY = "intent.security.gateway.identity";

  /** The longest identity accepted, in characters. */
  static final int MAX_LENGTH = 512;

  private static final String SCHEME = "spiffe://";

  private static final GatewayIdentity NONE = new GatewayIdentity(null);

  private final String value;

  private GatewayIdentity(String value) {
    this.value = value;
  }

  /**
   * The identity of {@code configured}. A blank or unset value is no identity, allowed only when
   * {@code required} is false; a set value must be a mesh identity in every profile.
   *
   * @throws IllegalStateException naming the setting, when the value is missing but required or is
   *     not a mesh identity; the value itself is not repeated
   */
  static GatewayIdentity of(String configured, boolean required) {
    if (configured == null || configured.isBlank()) {
      if (required) {
        throw new IllegalStateException(
            SETTING
                + " ("
                + PROPERTY
                + ") is required outside the local development profile: it holds the mesh"
                + " identity of the gateway in front of ID MS");
      }
      return NONE;
    }
    if (!isMeshIdentity(configured)) {
      throw new IllegalStateException(
          SETTING
              + " ("
              + PROPERTY
              + ") must be a mesh identity: spiffe:// followed by a path, with no whitespace or"
              + " control character, at most "
              + MAX_LENGTH
              + " characters");
    }
    return new GatewayIdentity(configured);
  }

  static boolean isMeshIdentity(String candidate) {
    if (candidate.length() > MAX_LENGTH
        || !candidate.startsWith(SCHEME)
        || candidate.length() == SCHEME.length()) {
      return false;
    }
    return candidate
        .codePoints()
        .noneMatch(
            c ->
                Character.isWhitespace(c)
                    || Character.isSpaceChar(c)
                    || Character.getType(c) == Character.CONTROL);
  }

  /** The identity, or empty when none is configured. */
  public Optional<String> value() {
    return Optional.ofNullable(value);
  }

  /** Whether {@code uri} is exactly this identity; never when no identity is configured. */
  boolean isExactly(String uri) {
    return value != null && value.equals(uri);
  }
}

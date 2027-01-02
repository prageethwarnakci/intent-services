package com.intentplatform.intentdefinitionms.security;

import java.security.PublicKey;
import java.util.Objects;
import java.util.Optional;

/**
 * The answer of one public key lookup for a service token {@code kid}. The three outcomes are the
 * ones the service token rules tell apart: a key was found; the key store answered that the key
 * does not exist or may not be read, which the service may remember briefly; or the lookup did not
 * finish (time-out, throttle, server error), which is refused and never remembered.
 */
public record PublicKeyLookup(Outcome outcome, PublicKey key) {

  /** What a lookup came to. */
  public enum Outcome {
    /** The key store returned the public key. */
    FOUND,
    /** The key store answered that the key does not exist or may not be read with this role. */
    REJECTABLE,
    /** The lookup timed out, was throttled or met a server error: the answer is not known. */
    NOT_REMEMBERABLE
  }

  public PublicKeyLookup {
    Objects.requireNonNull(outcome, "outcome");
    if ((outcome == Outcome.FOUND) != (key != null)) {
      throw new IllegalArgumentException("a key is present exactly when the outcome is FOUND");
    }
  }

  public static PublicKeyLookup found(PublicKey key) {
    return new PublicKeyLookup(Outcome.FOUND, Objects.requireNonNull(key, "key"));
  }

  public static PublicKeyLookup rejectable() {
    return new PublicKeyLookup(Outcome.REJECTABLE, null);
  }

  public static PublicKeyLookup notRememberable() {
    return new PublicKeyLookup(Outcome.NOT_REMEMBERABLE, null);
  }

  /** The key of a {@link Outcome#FOUND} answer, otherwise empty. */
  public Optional<PublicKey> foundKey() {
    return Optional.ofNullable(key);
  }
}

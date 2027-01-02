package com.intentplatform.intentdefinitionms.security;

import java.security.PublicKey;
import java.util.Optional;

/**
 * The seam the deployed-tier service decoder takes a public key from. The decoder has already
 * checked the token's algorithm and the shape of its {@code kid} before it asks; what stands behind
 * this seam (the cache, its reconciliation and the bounds on key lookups) is invisible to it.
 */
public interface ServiceKeyProvider {

  /**
   * The public key that verifies a service token signed by the key {@code kid} names, or empty when
   * it cannot be obtained now, for any reason; the token is then refused.
   */
  Optional<PublicKey> keyFor(String kid);
}

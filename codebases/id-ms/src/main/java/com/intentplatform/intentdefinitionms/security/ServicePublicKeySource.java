package com.intentplatform.intentdefinitionms.security;

/**
 * Where ID MS obtains the public key that verifies a service token signed with the key {@code kid}
 * names. The implementation talks to the key store with ID MS's own role; it reports the outcome
 * and never throws for an answer of the store (see {@link PublicKeyLookup}).
 */
public interface ServicePublicKeySource {

  /** Looks the public key of {@code kid} up; {@code kid} has already passed the shape check. */
  PublicKeyLookup publicKeyFor(String kid);
}

package com.intentplatform.intentdefinitionms.functional.support;

import java.security.KeyPair;
import java.util.List;

/**
 * Service tokens of a platform caller for the platform-binding tests (OpenSpec change {@code
 * feat-1774-platform-binding-gateway-calls}): the service whose name a platform entry lists in its
 * peer identity, with {@code iss} and {@code sub} both that name. The builders are those of {@link
 * ServiceTestTokens} (HS256, the local tier) and {@link ServiceEs256Tokens} (ES256, a deployed
 * tier); this class fixes the service names and the roles and nothing else.
 */
public final class PlatformServiceTokens {

  /** The one peer identity of the platform entry of {@code PlatformRulesFixture}. */
  public static final String PLATFORM_PEER = "busops-svc";

  /** Another listed service, whose token must not reach the platform entry. */
  public static final String OTHER_LISTED_SERVICE = "other-svc";

  private PlatformServiceTokens() {}

  /** A token the local decoder accepts for the platform peer, holding the role busops. */
  public static ServiceTestTokens.Builder hs256() {
    return ServiceTestTokens.forService(PLATFORM_PEER);
  }

  /** The same token with the given roles claim. */
  public static ServiceTestTokens.Builder hs256(List<String> roles) {
    return ServiceTestTokens.forService(PLATFORM_PEER).roles(roles);
  }

  /** A token of another service, not the platform peer. */
  public static ServiceTestTokens.Builder hs256Of(String service) {
    return ServiceTestTokens.forService(service);
  }

  /** An ES256 token for the platform peer, signed by {@code key}, with the key id {@code kid}. */
  public static ServiceEs256Tokens.Builder es256(String kid, KeyPair key) {
    return ServiceEs256Tokens.forService(PLATFORM_PEER, kid, key);
  }
}

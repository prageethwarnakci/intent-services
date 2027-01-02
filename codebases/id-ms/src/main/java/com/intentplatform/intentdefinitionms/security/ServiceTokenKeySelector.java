package com.intentplatform.intentdefinitionms.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.proc.JWSKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import java.security.Key;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Chooses the key that verifies a service token on a deployed tier (ID MS Specification section
 * 3.15, Service JWT). It offers a key only for a header whose {@code alg} is exactly ES256 and
 * whose {@code kid} has the shape of a multi-Region key id, {@code mrk-} followed by 32 lower-case
 * hexadecimal characters; both are checked before the key provider is asked, so a token with any
 * other algorithm, without a {@code kid} or with a {@code kid} of another shape causes no key
 * lookup. A key the provider cannot give, or that is not a P-256 elliptic-curve key, offers
 * nothing: a key on another curve would make the ES256 check fail as an error rather than as an
 * invalid token. A provider that fails, although it should answer empty instead, offers nothing as
 * well, so the token is an invalid token and never a server error. With no key offered the token is
 * refused.
 */
final class ServiceTokenKeySelector implements JWSKeySelector<SecurityContext> {

  private static final Logger LOG = LoggerFactory.getLogger(ServiceTokenKeySelector.class);

  private static final Pattern MULTI_REGION_KEY_ID = Pattern.compile("mrk-[0-9a-f]{32}");

  private final ServiceKeyProvider keys;

  ServiceTokenKeySelector(ServiceKeyProvider keys) {
    this.keys = keys;
  }

  /** Whether {@code kid} is {@code mrk-} followed by exactly 32 lower-case hexadecimal digits. */
  static boolean hasMultiRegionKeyIdShape(String kid) {
    return kid != null && MULTI_REGION_KEY_ID.matcher(kid).matches();
  }

  private static boolean isP256Key(Key key) {
    return key instanceof ECPublicKey ecKey
        && Curve.P_256.equals(Curve.forECParameterSpec(ecKey.getParams()));
  }

  @Override
  public List<? extends Key> selectJWSKeys(JWSHeader header, SecurityContext context) {
    if (!JWSAlgorithm.ES256.equals(header.getAlgorithm())) {
      return List.of();
    }
    String kid = header.getKeyID();
    if (!hasMultiRegionKeyIdShape(kid)) {
      return List.of();
    }
    return keyFor(kid)
        .filter(ServiceTokenKeySelector::isP256Key)
        .<List<? extends Key>>map(List::of)
        .orElse(List.of());
  }

  private Optional<PublicKey> keyFor(String kid) {
    try {
      return keys.keyFor(kid);
    } catch (RuntimeException e) {
      LOG.warn(
          "service token refused: the public key of kid {} could not be obtained ({})",
          kid,
          e.getClass().getSimpleName());
      return Optional.empty();
    }
  }
}

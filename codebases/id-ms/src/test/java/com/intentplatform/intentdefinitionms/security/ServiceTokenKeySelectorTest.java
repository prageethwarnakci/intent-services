package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.ServiceEs256Tokens;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import java.security.PublicKey;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The key choice of the deployed-tier service decoder, below the HTTP tests of {@code
 * ServiceTokenKmsDecoderTest} (issue 1773; ID-AC-042 clauses c and d): a key is offered only for
 * ES256 with a well-shaped {@code kid}, and a provider that fails in any way offers none, so the
 * token is an invalid token and never a server error.
 */
class ServiceTokenKeySelectorTest {

  private static final String KID = ServiceEs256Tokens.KID_GREEN;
  private static final PublicKey KEY = ServiceEs256Tokens.newKeyPair().getPublic();

  private static JWSHeader es256(String kid) {
    return new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(kid).build();
  }

  @Test
  @DisplayName("Key choice: ES256 with a well-shaped kid offers the provider's key")
  void es256WithAWellShapedKidOffersTheKey() {
    ServiceTokenKeySelector selector = new ServiceTokenKeySelector(kid -> Optional.of(KEY));

    assertThat(List.<Object>copyOf(selector.selectJWSKeys(es256(KID), null))).containsExactly(KEY);
  }

  @Test
  @DisplayName("Key choice: a provider that throws offers no key, so the token is refused")
  void aProviderThatThrowsOffersNoKey() {
    ServiceTokenKeySelector selector =
        new ServiceTokenKeySelector(
            kid -> {
              throw new IllegalStateException("the key store could not be reached");
            });

    assertThat(selector.selectJWSKeys(es256(KID), null)).isEmpty();
  }

  @Test
  @DisplayName("Key choice: the multi-Region shape is mrk- and 32 lower-case hex digits exactly")
  void theMultiRegionShapeIsExact() {
    assertThat(ServiceTokenKeySelector.hasMultiRegionKeyIdShape(KID)).isTrue();
    assertThat(ServiceTokenKeySelector.hasMultiRegionKeyIdShape(ServiceEs256Tokens.KID_BLUE))
        .isTrue();
    assertThat(ServiceTokenKeySelector.hasMultiRegionKeyIdShape(null)).isFalse();
    assertThat(ServiceTokenKeySelector.hasMultiRegionKeyIdShape(KID + "\n")).isFalse();
    assertThat(ServiceTokenKeySelector.hasMultiRegionKeyIdShape(KID.toUpperCase(Locale.ROOT)))
        .isFalse();
  }
}

package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentdefinitionms.functional.support.FakeServiceKeyAliasSource;
import com.intentplatform.intentdefinitionms.functional.support.FakeServicePublicKeySource;
import com.intentplatform.intentdefinitionms.functional.support.ServiceEs256Tokens;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import java.security.KeyPair;
import java.security.interfaces.ECPublicKey;
import org.junit.jupiter.api.Test;

/** The lookup result type and the test support of the service token verifier steps. */
class ServiceKeySupportTest {

  @Test
  void aLookupCarriesAKeyExactlyWhenItWasFound() {
    KeyPair pair = ServiceEs256Tokens.newKeyPair();

    assertThat(PublicKeyLookup.found(pair.getPublic()).foundKey()).contains(pair.getPublic());
    assertThat(PublicKeyLookup.rejectable().foundKey()).isEmpty();
    assertThat(PublicKeyLookup.notRememberable().foundKey()).isEmpty();
    assertThat(PublicKeyLookup.rejectable().outcome())
        .isNotEqualTo(PublicKeyLookup.notRememberable().outcome());
    assertThatThrownBy(() -> new PublicKeyLookup(PublicKeyLookup.Outcome.FOUND, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> new PublicKeyLookup(PublicKeyLookup.Outcome.REJECTABLE, pair.getPublic()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theThreeAliasesAreTheGreenBlueAndPurpleKeys() {
    assertThat(ServiceKeyAliasSource.ALIASES)
        .containsExactly(
            "alias/ime-kms-green-key", "alias/ime-kms-blue-key", "alias/ime-kms-purple-key");
  }

  @Test
  void anEs256TokenVerifiesWithItsPublicKeyAndCarriesTheKid() throws Exception {
    KeyPair pair = ServiceEs256Tokens.newKeyPair();
    String token =
        ServiceEs256Tokens.forService("ic-ms", ServiceEs256Tokens.KID_GREEN, pair).build();

    JWSObject parsed = JWSObject.parse(token);

    assertThat(parsed.getHeader().getAlgorithm().getName()).isEqualTo("ES256");
    assertThat(parsed.getHeader().getKeyID()).isEqualTo(ServiceEs256Tokens.KID_GREEN);
    assertThat(parsed.verify(new ECDSAVerifier((ECPublicKey) pair.getPublic()))).isTrue();
    assertThat(parsed.getPayload().toJSONObject())
        .containsEntry("iss", "ic-ms")
        .containsEntry("sub", "ic-ms")
        .containsEntry("aud", "id-ms");
  }

  @Test
  void theBuilderCanLeaveOutTheKidAndSignWithHmacInstead() throws Exception {
    KeyPair pair = ServiceEs256Tokens.newKeyPair();

    JWSObject noKid =
        JWSObject.parse(
            ServiceEs256Tokens.forService("ic-ms", ServiceEs256Tokens.KID_GREEN, pair)
                .withoutKid()
                .build());
    JWSObject hmac =
        JWSObject.parse(
            ServiceEs256Tokens.forService("ic-ms", ServiceEs256Tokens.KID_GREEN, pair)
                .signedWithHmac("a-secret-of-at-least-32-bytes-long-0123456789")
                .build());

    assertThat(noKid.getHeader().getKeyID()).isNull();
    assertThat(hmac.getHeader().getAlgorithm().getName()).isEqualTo("HS256");
  }

  @Test
  void theFakeSourcesCountCallsAndAnswerAsScripted() throws Exception {
    KeyPair pair = ServiceEs256Tokens.newKeyPair();
    FakeServicePublicKeySource keys =
        new FakeServicePublicKeySource().key(ServiceEs256Tokens.KID_GREEN, pair.getPublic());
    FakeServiceKeyAliasSource aliases =
        new FakeServiceKeyAliasSource()
            .keyIdBehind("alias/ime-kms-green-key", ServiceEs256Tokens.KID_GREEN)
            .failRead("alias/ime-kms-blue-key", "throttled");

    assertThat(keys.publicKeyFor(ServiceEs256Tokens.KID_GREEN).foundKey())
        .contains(pair.getPublic());
    assertThat(keys.publicKeyFor(ServiceEs256Tokens.KID_BLUE).outcome())
        .isEqualTo(PublicKeyLookup.Outcome.REJECTABLE);
    assertThat(keys.callsFor(ServiceEs256Tokens.KID_GREEN)).isEqualTo(1);
    assertThat(keys.callsFor(ServiceEs256Tokens.KID_BLUE)).isEqualTo(1);
    assertThat(keys.totalCalls()).isEqualTo(2);
    assertThat(aliases.keyIdBehind("alias/ime-kms-green-key"))
        .isEqualTo(ServiceEs256Tokens.KID_GREEN);
    assertThatThrownBy(() -> aliases.keyIdBehind("alias/ime-kms-blue-key"))
        .isInstanceOf(ServiceKeyAliasReadException.class)
        .hasMessage("throttled");
    assertThat(aliases.readsOf("alias/ime-kms-blue-key")).isEqualTo(1);
  }
}

package com.intentplatform.intentdefinitionms.security;

import static com.intentplatform.intentdefinitionms.functional.support.ServiceTestTokens.MAX_LIFETIME_SECONDS;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTestTokens.SERVICE_AUDIENCE;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.assertAccepted;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.assertGovernedUnauthorized;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.callWith;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.intentplatform.intentdefinitionms.functional.support.FakeServiceKeyAliasSource;
import com.intentplatform.intentdefinitionms.functional.support.FakeServicePublicKeySource;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.ListedServiceIssuerNames;
import com.intentplatform.intentdefinitionms.functional.support.ServiceEs256Tokens;
import com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The service decoder of a deployed tier (issue 1773; ID-AC-042 clauses a, b, c, d, g and h; ID MS
 * Specification section 3.15, Service JWT). Every profile other than {@code local} and {@code kind}
 * is a deployed tier; this test runs under a profile of its own, {@value #DEPLOYED_PROFILE}, so the
 * deployed-tier decoders are active without the production guards of the {@code prod} profile,
 * which need a TLS database and a Redis cluster. {@code ServiceTokenTierWiringTest} loads the real
 * {@code prod} profile.
 *
 * <p>On a deployed tier a service token is accepted only when it is signed ES256 and its {@code
 * kid} names the key it was signed with, in the shape of a multi-Region key id; the public key
 * comes from the key source (here the in-process fake). The normal decoder does not exist, and the
 * local key settings are blank.
 *
 * <p>Each test uses a key id of its own, so the key cache that the context shares between tests
 * never serves one test a key that another scripted. Every refusal is paired with a control: the
 * same token without the defect is accepted first. So many new key ids are looked up in a second
 * that the default rate limit on key lookups would refuse some controls; the limit is raised here,
 * and {@code ServiceKeyLookupFloodHttpTest} checks the defaults.
 */
@SpringBootTest(
    properties = {
      "intent.security.jwt-secret=",
      "intent.security.issuer=",
      "intent.security.audience=",
      "intent.security.service-jwt.key-lookup-max-per-second=100000",
      // A deployed tier needs the gateway identity to start (ID-AC-142).
      "intent.security.gateway.identity=" + XForwardedClientCert.GATEWAY_IDENTITY
    })
@AutoConfigureMockMvc
@ActiveProfiles(ServiceTokenKmsDecoderTest.DEPLOYED_PROFILE)
@Import({
  SecurityConfigTest.PrivateController.class,
  ListedServiceIssuerNames.Config.class,
  ServiceTokenKmsDecoderTest.KeySource.class
})
class ServiceTokenKmsDecoderTest {

  /** A profile that is neither {@code local} nor {@code kind}: a deployed tier. */
  static final String DEPLOYED_PROFILE = "deployed-tier-test";

  private static final String LISTED = ListedServiceIssuerNames.LISTED_SERVICE;

  /** The HS256 key of the test classpath, which the local tier verifies with. */
  private static final String LOCAL_SECRET = localSecretOfTestClasspath();

  private static final FakeServicePublicKeySource SOURCE = new FakeServicePublicKeySource();

  @TestConfiguration(proxyBeanMethods = false)
  static class KeySource {
    @Bean
    @Primary
    ServicePublicKeySource servicePublicKeySource() {
      return SOURCE;
    }

    /** No alias is read in these tests: the reconciliation job is not driven here. */
    @Bean
    @Primary
    ServiceKeyAliasSource serviceKeyAliasSource() {
      return new FakeServiceKeyAliasSource();
    }
  }

  @Autowired private MockMvc mockMvc;
  @Autowired private ApplicationContext context;
  @Autowired private IntentSecurityProperties securityProperties;

  /** Reads the local key from the test classpath configuration, before this class blanks it. */
  private static String localSecretOfTestClasspath() {
    YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
    yaml.setResources(new ClassPathResource("application.yml"));
    String secret = yaml.getObject().getProperty("intent.security.jwt-secret");
    assertThat(secret).as("the test classpath configures a local key").isNotBlank();
    return secret;
  }

  /** A key id of the multi-Region shape that no other test uses. */
  private static String freshKid() {
    return "mrk-" + UUID.randomUUID().toString().replace("-", "");
  }

  /** A new key id whose public key the fake source holds; returns the signing key pair. */
  private static Signer scriptedSigner() {
    KeyPair keyPair = ServiceEs256Tokens.newKeyPair();
    String kid = freshKid();
    SOURCE.key(kid, keyPair.getPublic());
    return new Signer(kid, keyPair);
  }

  private record Signer(String kid, KeyPair keyPair) {
    ServiceEs256Tokens.Builder token() {
      return ServiceEs256Tokens.forService(LISTED, kid, keyPair);
    }
  }

  /** The control, then the same token with the one defect, as a governed 401. */
  private void assertRefusedBecauseOf(UnaryOperator<ServiceEs256Tokens.Builder> defect)
      throws Exception {
    Signer signer = scriptedSigner();
    assertAccepted(mockMvc, signer.token().build());
    assertGovernedUnauthorized(callWith(mockMvc, defect.apply(signer.token()).build()));
  }

  private static String base64Url(String json) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(json.getBytes(StandardCharsets.UTF_8));
  }

  /** {@code token} with its header replaced by {@code headerJson}; payload and signature kept. */
  private static String withHeader(String token, String headerJson) {
    return base64Url(headerJson) + token.substring(token.indexOf('.'));
  }

  // ---- clause a: verified with the public key for the kid, then the group and role checks -------

  @Test
  @DisplayName("Deployed tier: an ES256 token is verified with the public key for its kid")
  void anEs256TokenIsVerifiedWithThePublicKeyForItsKid() throws Exception {
    Signer green = scriptedSigner();

    assertAccepted(mockMvc, green.token().build());

    assertThat(SOURCE.callsFor(green.kid())).as("the key of the kid was looked up").isEqualTo(1);
  }

  @Test
  @DisplayName("Deployed tier: the key is fetched on first use and served from the cache after")
  void theKeyIsFetchedOnFirstUseAndServedFromTheCacheAfterwards() throws Exception {
    Signer green = scriptedSigner();
    assertThat(SOURCE.callsFor(green.kid())).as("nothing is fetched before first use").isZero();

    assertAccepted(mockMvc, green.token().build());
    assertAccepted(mockMvc, green.token().build());
    assertAccepted(mockMvc, green.token().claim("roles", List.of("devops")).build());

    assertThat(SOURCE.callsFor(green.kid())).isEqualTo(1);
  }

  @ParameterizedTest(name = "a verified service token holding only {0} is 403, not 401")
  @ValueSource(strings = {"hubops", "readonly"})
  @DisplayName("Deployed tier: a verified token proceeds to the role checks")
  void aVerifiedTokenProceedsToTheRoleChecks(String role) throws Exception {
    Signer green = scriptedSigner();
    assertAccepted(mockMvc, green.token().build());

    callWith(mockMvc, green.token().claim("roles", List.of(role)).build())
        .andExpect(status().isForbidden())
        .andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE));
  }

  // ---- clause b: the key now under the blue alias ----------------------------------------------

  @Test
  @DisplayName("Deployed tier: a token signed by the previous key, now under blue, is accepted")
  void aTokenSignedByThePreviousKeyIsAccepted() throws Exception {
    Signer green = scriptedSigner();
    Signer blue = scriptedSigner();

    assertAccepted(mockMvc, green.token().build());
    assertAccepted(mockMvc, blue.token().build());
    assertAccepted(mockMvc, green.token().build());
  }

  // ---- clause c: algorithm, kid, key and lifetime ----------------------------------------------

  @Test
  @DisplayName("Deployed tier: an HS256 token with a kid of the right shape is 401, no lookup")
  void anHs256TokenWithAWellShapedKidIsRefusedWithoutALookup() throws Exception {
    Signer green = scriptedSigner();
    assertAccepted(mockMvc, green.token().build());
    int calls = SOURCE.callsFor(green.kid());

    assertGovernedUnauthorized(
        callWith(mockMvc, green.token().signedWithHmac(LOCAL_SECRET).build()));

    assertThat(SOURCE.callsFor(green.kid())).isEqualTo(calls);
  }

  @Test
  @DisplayName("Deployed tier: an HS256 token signed with the local key and no kid is 401")
  void anHs256TokenSignedWithTheLocalKeyIsRefused() throws Exception {
    assertRefusedBecauseOf(token -> token.withoutKid().signedWithHmac(LOCAL_SECRET));
  }

  @ParameterizedTest(name = "header alg {0} is 401 and makes no lookup")
  @ValueSource(
      strings = {
        "HS256", "HS384", "HS512", "RS256", "PS256", "ES384", "ES512", "ES256K", "EdDSA", "none"
      })
  @DisplayName("Deployed tier: a header naming any algorithm other than ES256 is 401, no lookup")
  void aHeaderNamingAnotherAlgorithmIsRefusedWithoutALookup(String algorithm) throws Exception {
    Signer green = freshSignerNotYetLookedUp();
    String signed = green.token().build();

    assertGovernedUnauthorized(
        callWith(
            mockMvc,
            withHeader(signed, "{\"alg\":\"" + algorithm + "\",\"kid\":\"" + green.kid() + "\"}")));

    assertThat(SOURCE.callsFor(green.kid())).isZero();
    assertAccepted(mockMvc, signed);
  }

  @Test
  @DisplayName("Deployed tier: an unsigned token, alg none with a kid, is 401, no lookup")
  void anUnsignedTokenIsRefusedWithoutALookup() throws Exception {
    Signer green = freshSignerNotYetLookedUp();
    String signed = green.token().build();
    String payload = signed.substring(signed.indexOf('.') + 1, signed.lastIndexOf('.'));
    String unsigned =
        base64Url("{\"alg\":\"none\",\"kid\":\"" + green.kid() + "\"}") + "." + payload + ".";

    assertGovernedUnauthorized(callWith(mockMvc, unsigned));

    assertThat(SOURCE.callsFor(green.kid())).isZero();
    assertAccepted(mockMvc, signed);
  }

  @Test
  @DisplayName("Deployed tier: a token without kid is 401 and makes no lookup")
  void aTokenWithoutAKidIsRefusedWithoutALookup() throws Exception {
    int before = SOURCE.totalCalls();

    assertRefusedBecauseOf(ServiceEs256Tokens.Builder::withoutKid);

    assertThat(SOURCE.totalCalls()).as("only the control looked its key up").isEqualTo(before + 1);
  }

  @Test
  @DisplayName("Deployed tier: a kid the key store answers does not exist is 401")
  void aKidTheKeyStoreDoesNotKnowIsRefused() throws Exception {
    String kid = freshKid();
    SOURCE.answer(kid, PublicKeyLookup.rejectable());

    assertRefusedBecauseOf(token -> token.kid(kid));
    assertThat(SOURCE.callsFor(kid)).isEqualTo(1);
  }

  @Test
  @DisplayName("Deployed tier: a kid whose lookup did not finish (time-out, throttle) is 401")
  void aKidWhoseLookupDidNotFinishIsRefused() throws Exception {
    String kid = freshKid();
    SOURCE.answer(kid, PublicKeyLookup.notRememberable());

    assertRefusedBecauseOf(token -> token.kid(kid));
    assertThat(SOURCE.callsFor(kid)).isEqualTo(1);
  }

  @Test
  @DisplayName("Deployed tier: a token signed by a key other than the one its kid names is 401")
  void aSignatureByAnotherKeyIsRefused() throws Exception {
    Signer green = scriptedSigner();
    assertAccepted(mockMvc, green.token().build());

    KeyPair other = ServiceEs256Tokens.newKeyPair();
    assertGovernedUnauthorized(
        callWith(mockMvc, ServiceEs256Tokens.forService(LISTED, green.kid(), other).build()));
  }

  @Test
  @DisplayName("Deployed tier: a kid whose key is not a P-256 key is 401")
  void aKidWhoseKeyIsNotAP256KeyIsRefused() throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec("secp384r1"));
    String kid = freshKid();
    SOURCE.key(kid, generator.generateKeyPair().getPublic());

    assertRefusedBecauseOf(token -> token.kid(kid));
  }

  @Test
  @DisplayName("Deployed tier: exp more than one hour after iat is 401")
  void aLifetimeLongerThanOneHourIsRefused() throws Exception {
    long now = Instant.now().getEpochSecond();
    assertRefusedBecauseOf(token -> token.issuedAt(now).expiresAt(now + MAX_LIFETIME_SECONDS + 1));
  }

  @Test
  @DisplayName("Deployed tier: a lifetime of exactly one hour is accepted")
  void aLifetimeOfExactlyOneHourIsAccepted() throws Exception {
    long now = Instant.now().getEpochSecond();
    assertAccepted(mockMvc, scriptedSigner().token().issuedAtWithMaximumLifetime(now).build());
  }

  // ---- clause d: the shape of the kid ----------------------------------------------------------

  static Stream<String> kidsWithoutTheMultiRegionShape() {
    String hex = "0123456789abcdef0123456789abcdef";
    return Stream.of(
        "mrk-" + hex.toUpperCase(java.util.Locale.ROOT),
        "mrk-" + hex.substring(1),
        "mrk-" + hex + "0",
        "mrk-0123456789abcdef0123456789abcdeg",
        "MRK-" + hex,
        hex,
        "1234abcd-12ab-34cd-56ef-1234567890ab",
        "alias/ime-kms-green-key",
        "arn:aws:kms:ap-southeast-2:111122223333:key/mrk-" + hex,
        " mrk-" + hex,
        "mrk-" + hex + "\n",
        "mrk-" + hex + " ",
        "mrk_" + hex,
        "");
  }

  @ParameterizedTest(name = "kid \"{0}\" is 401 and makes no lookup")
  @MethodSource("kidsWithoutTheMultiRegionShape")
  @DisplayName("Deployed tier: a kid without the multi-Region key id shape is 401, no lookup")
  void aKidWithoutTheMultiRegionShapeIsRefusedWithoutALookup(String kid) throws Exception {
    // Even a key scripted for that kid is never asked for.
    SOURCE.key(kid, ServiceEs256Tokens.newKeyPair().getPublic());

    assertRefusedBecauseOf(token -> token.kid(kid));

    assertThat(SOURCE.callsFor(kid)).isZero();
  }

  // ---- clause g: iss, sub, aud, iat and exp ----------------------------------------------------

  @Test
  @DisplayName("Deployed tier: a listed iss equal to sub, aud the one value id-ms, is accepted")
  void aListedServiceTokenIsAccepted() throws Exception {
    assertAccepted(mockMvc, scriptedSigner().token().audience(SERVICE_AUDIENCE).build());
    assertAccepted(mockMvc, scriptedSigner().token().audiences(List.of(SERVICE_AUDIENCE)).build());
  }

  @Test
  @DisplayName("Deployed tier: a sub different from iss is 401")
  void aSubjectDifferentFromTheIssuerIsRefused() throws Exception {
    assertRefusedBecauseOf(token -> token.subject("another-service"));
  }

  static Stream<List<String>> audiencesOtherThanExactlyTheServiceAudience() {
    return Stream.of(
        List.of("intent-definition-ms"),
        List.of(SERVICE_AUDIENCE, "another-service"),
        List.of(SERVICE_AUDIENCE, SERVICE_AUDIENCE),
        List.of());
  }

  @ParameterizedTest(name = "aud {0} is 401")
  @MethodSource("audiencesOtherThanExactlyTheServiceAudience")
  @DisplayName("Deployed tier: an aud that is not exactly the one value id-ms is 401")
  void anAudienceOtherThanExactlyTheServiceAudienceIsRefused(List<String> audiences)
      throws Exception {
    assertRefusedBecauseOf(token -> token.audiences(audiences));
  }

  @Test
  @DisplayName("Deployed tier: a token with no aud is 401")
  void aTokenWithoutAnAudienceIsRefused() throws Exception {
    assertRefusedBecauseOf(token -> token.without("aud"));
  }

  @Test
  @DisplayName("Deployed tier: a token with no iat is 401")
  void aTokenWithoutAnIssuedAtIsRefused() throws Exception {
    assertRefusedBecauseOf(token -> token.without("iat"));
  }

  @Test
  @DisplayName("Deployed tier: a token with no exp is 401")
  void aTokenWithoutAnExpiryIsRefused() throws Exception {
    assertRefusedBecauseOf(token -> token.without("exp"));
  }

  @Test
  @DisplayName("Deployed tier: a token that expired 30 seconds ago is accepted, within the skew")
  void aTokenThatExpiredWithinTheClockSkewIsAccepted() throws Exception {
    long now = Instant.now().getEpochSecond();
    assertAccepted(
        mockMvc,
        scriptedSigner()
            .token()
            .issuedAt(now - MAX_LIFETIME_SECONDS - 30)
            .expiresAt(now - 30)
            .build());
  }

  @Test
  @DisplayName("Deployed tier: a token that expired 120 seconds ago is 401")
  void anExpiredTokenIsRefused() throws Exception {
    long now = Instant.now().getEpochSecond();
    assertRefusedBecauseOf(token -> token.issuedAt(now - 3700).expiresAt(now - 120));
  }

  @Test
  @DisplayName("Deployed tier: an iat 30 seconds ahead of the clock is accepted, within the skew")
  void anIssuedAtWithinTheClockSkewAheadIsAccepted() throws Exception {
    long ahead = Instant.now().getEpochSecond() + 30;
    assertAccepted(mockMvc, scriptedSigner().token().issuedAtWithMaximumLifetime(ahead).build());
  }

  @Test
  @DisplayName("Deployed tier: an iat more than 60 seconds ahead of the clock is 401")
  void anIssuedAtMoreThanTheClockSkewAheadIsRefused() throws Exception {
    // The lifetime stays exactly one hour, so the iat ahead of the clock is the only defect.
    long ahead = Instant.now().getEpochSecond() + 120;
    assertRefusedBecauseOf(token -> token.issuedAtWithMaximumLifetime(ahead));
  }

  // ---- clause h: no normal decoder on a deployed tier ------------------------------------------

  @Test
  @DisplayName("Deployed tier: no normal decoder bean exists and the local key settings are blank")
  void noNormalDecoderExistsAndTheLocalKeySettingsAreBlank() {
    assertThat(context.getBeansOfType(JwtDecoder.class)).isEmpty();
    assertThat(securityProperties.jwtSecret()).isNullOrEmpty();
    assertThat(securityProperties.issuer()).isNullOrEmpty();
    assertThat(securityProperties.audience()).isNullOrEmpty();
  }

  @Test
  @DisplayName("Deployed tier: a token whose iss is not a listed service name is 401")
  void aTokenWhoseIssuerIsNotListedIsRefused() throws Exception {
    // The token the normal decoder accepts on the local tier.
    assertGovernedUnauthorized(callWith(mockMvc, FunctionalTestJwtSupport.busopsToken()));
  }

  @ParameterizedTest(name = "an ES256 token issued by \"{0}\", which is not listed, is 401")
  @ValueSource(strings = {"ii-ms", "IC-MS", "ic-ms "})
  @DisplayName("Deployed tier: an ES256 token whose iss is not listed is 401")
  void anEs256TokenWhoseIssuerIsNotListedIsRefused(String name) throws Exception {
    Signer green = scriptedSigner();
    assertAccepted(mockMvc, green.token().build());

    assertGovernedUnauthorized(callWith(mockMvc, green.token().issuer(name).subject(name).build()));
  }

  /** A signer whose key the fake holds but has never been asked for. */
  private static Signer freshSignerNotYetLookedUp() {
    Signer signer = scriptedSigner();
    assertThat(SOURCE.callsFor(signer.kid())).isZero();
    return signer;
  }
}

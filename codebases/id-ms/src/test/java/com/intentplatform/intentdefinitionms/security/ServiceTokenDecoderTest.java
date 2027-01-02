package com.intentplatform.intentdefinitionms.security;

import static com.intentplatform.intentdefinitionms.functional.support.ServiceTestTokens.MAX_LIFETIME_SECONDS;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTestTokens.SERVICE_AUDIENCE;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.assertAccepted;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.assertGovernedUnauthorized;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.callWith;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.ListedServiceIssuerNames;
import com.intentplatform.intentdefinitionms.functional.support.ServiceTestTokens;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The service decoder of the local tier (OpenSpec change {@code kms-signed-service-jwt}, slice S1,
 * task 2.8; issue 1773; ID-AC-042, the clauses on the service decoder and clause f). The decoder is
 * chosen by the token's {@code iss}: a listed service name selects the service decoder, any other
 * {@code iss} selects the normal decoder. This test runs with no profile chosen, which is the local
 * tier like {@code local} and {@code kind}: the service decoder verifies HS256 with the local key
 * {@code intent.security.jwt-secret}, the key that the test tokens are signed with, and the normal
 * decoder exists. The deployed tier is tested by {@code ServiceTokenKmsDecoderTest}.
 *
 * <p>The service decoder accepts a token only if the signature verifies, {@code iss} equals {@code
 * sub}, {@code aud} is exactly the one value {@code id-ms}, {@code exp} is present and not past
 * (with a clock skew of 60 seconds), {@code iat} is present and not more than 60 seconds ahead of
 * the clock, and {@code exp} minus {@code iat} is at most 3600 seconds. Any failure is a governed
 * {@code 401} with reason {@code AUTHENTICATION_REQUIRED} and {@code WWW-Authenticate: Bearer}.
 *
 * <p>Every refusal is paired with a control. A refusal alone proves little, because a decoder that
 * refuses every service token also refuses this one. So each refusal test first asserts that the
 * listed service token, as {@link ServiceTestTokens} builds it, is accepted, and then that the same
 * token with exactly one defect is not.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({SecurityConfigTest.PrivateController.class, ListedServiceIssuerNames.Config.class})
class ServiceTokenDecoderTest {

  private static final String LISTED = ListedServiceIssuerNames.LISTED_SERVICE;
  private static final String NORMAL_ISSUER = "https://example-oex.test";

  @Autowired private MockMvc mockMvc;
  @Autowired private ApplicationContext context;
  @Autowired private IntentSecurityProperties securityProperties;

  /** A token that the service decoder accepts, for the one listed service name. */
  private static ServiceTestTokens.Builder listedService() {
    return ServiceTestTokens.forService(LISTED);
  }

  /** The control, then the same listed service token with the one defect, as a governed 401. */
  private void assertRefusedBecauseOf(UnaryOperator<ServiceTestTokens.Builder> defect)
      throws Exception {
    assertAccepted(mockMvc, listedService().build());
    assertGovernedUnauthorized(callWith(mockMvc, defect.apply(listedService()).build()));
  }

  // ---- accepted ---------------------------------------------------------------------------------

  @Test
  @DisplayName("Service token: a listed iss equal to sub, aud the string id-ms, is accepted")
  void aListedServiceTokenWithAStringAudienceIsAccepted() throws Exception {
    assertAccepted(mockMvc, listedService().audience(SERVICE_AUDIENCE).build());
  }

  @Test
  @DisplayName("Service token: aud as a list of the one value id-ms is accepted")
  void aListedServiceTokenWithAOneValueAudienceListIsAccepted() throws Exception {
    assertAccepted(mockMvc, listedService().audiences(List.of(SERVICE_AUDIENCE)).build());
  }

  @Test
  @DisplayName("Service token: a lifetime of exactly one hour is accepted")
  void aLifetimeOfExactlyOneHourIsAccepted() throws Exception {
    Instant issuedAt = Instant.now();
    assertAccepted(
        mockMvc,
        listedService()
            .issuedAt(issuedAt)
            .expiresAt(issuedAt.plusSeconds(MAX_LIFETIME_SECONDS))
            .build());
  }

  @Test
  @DisplayName("Service token: a token that expired 30 seconds ago is accepted, within the skew")
  void aTokenThatExpiredWithinTheClockSkewIsAccepted() throws Exception {
    Instant now = Instant.now();
    assertAccepted(
        mockMvc,
        listedService()
            .issuedAt(now.minusSeconds(MAX_LIFETIME_SECONDS + 30))
            .expiresAt(now.minusSeconds(30))
            .build());
  }

  // ---- the roles claim survives the decoder -----------------------------------------------------

  @ParameterizedTest(name = "a service token holding {0} may call a route that lists it")
  @ValueSource(strings = {"busops", "devops"})
  @DisplayName("Roles: the roles claim of a service token grants the role that the route lists")
  void theRolesClaimOfAServiceTokenGrantsAListedRole(String role) throws Exception {
    assertAccepted(mockMvc, listedService().roles(List.of(role)).build());
  }

  @ParameterizedTest(name = "a service token holding only {0} is 403, not 401")
  @ValueSource(strings = {"hubops", "readonly"})
  @DisplayName("Roles: a service token without a listed role is 403, so it authenticated")
  void aServiceTokenWithoutAListedRoleIsForbiddenNotUnauthorized(String role) throws Exception {
    assertAccepted(mockMvc, listedService().build());

    callWith(mockMvc, listedService().roles(List.of(role)).build())
        .andExpect(status().isForbidden())
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE));
  }

  @Test
  @DisplayName("Roles: a service token with an empty roles claim is 403, not 401")
  void aServiceTokenWithNoRolesIsForbiddenNotUnauthorized() throws Exception {
    assertAccepted(mockMvc, listedService().build());

    callWith(mockMvc, listedService().roles(List.of()).build())
        .andExpect(status().isForbidden())
        .andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE));
  }

  // ---- refused: iss and sub ---------------------------------------------------------------------

  @Test
  @DisplayName("Service token: a sub different from iss is 401")
  void aSubjectDifferentFromTheIssuerIsRefused() throws Exception {
    assertRefusedBecauseOf(token -> token.subject("another-service"));
  }

  @Test
  @DisplayName("Service token: a sub that differs from iss only in case is 401, the match is exact")
  void aSubjectThatDiffersOnlyInCaseIsRefused() throws Exception {
    assertRefusedBecauseOf(token -> token.subject(LISTED.toUpperCase(Locale.ROOT)));
  }

  @Test
  @DisplayName("Service token: a token with no sub is 401")
  void aTokenWithoutASubjectIsRefused() throws Exception {
    assertRefusedBecauseOf(ServiceTestTokens.Builder::withoutSubject);
  }

  // ---- refused: aud -----------------------------------------------------------------------------

  @Test
  @DisplayName("Service token: aud intent-definition-ms is 401")
  void anAudienceOfAnotherServiceIsRefused() throws Exception {
    assertRefusedBecauseOf(token -> token.audience("intent-definition-ms"));
  }

  @Test
  @DisplayName("Service token: aud of the configured normal audience is 401")
  void theConfiguredNormalAudienceIsRefused() throws Exception {
    // intent.security.audience keeps serving gateway and human tokens; it is not the audience of
    // a service token.
    assertThat(securityProperties.audience()).isNotEqualTo(SERVICE_AUDIENCE);

    assertRefusedBecauseOf(token -> token.audience(securityProperties.audience()));
  }

  static Stream<List<String>> audienceListsOtherThanExactlyTheServiceAudience() {
    return Stream.of(
        List.of(SERVICE_AUDIENCE, "another-service"),
        List.of("another-service", SERVICE_AUDIENCE),
        List.of());
  }

  @ParameterizedTest(name = "aud {0} is 401")
  @MethodSource("audienceListsOtherThanExactlyTheServiceAudience")
  @DisplayName("Service token: an aud list that is not exactly the one value id-ms is 401")
  void anAudienceListOtherThanExactlyTheServiceAudienceIsRefused(List<String> audiences)
      throws Exception {
    assertRefusedBecauseOf(token -> token.audiences(audiences));
  }

  @Test
  @DisplayName("Service token: a token with no aud is 401")
  void aTokenWithoutAnAudienceIsRefused() throws Exception {
    assertRefusedBecauseOf(ServiceTestTokens.Builder::withoutAudience);
  }

  @Test
  @DisplayName("Service token: aud that repeats id-ms, two values, is 401")
  void anAudienceListRepeatingTheServiceAudienceIsRefused() throws Exception {
    // Both values are the service audience, so the count is the only defect: aud must be exactly
    // one value, not one value of id-ms among others.
    assertRefusedBecauseOf(token -> token.audiences(List.of(SERVICE_AUDIENCE, SERVICE_AUDIENCE)));
  }

  // ---- refused: signature and lifetime ----------------------------------------------------------

  @Test
  @DisplayName("Service token: a signature that the platform key does not verify is 401")
  void aSignatureTheKeyDoesNotVerifyIsRefused() throws Exception {
    assertRefusedBecauseOf(ServiceTestTokens.Builder::signedWithWrongKey);
  }

  @Test
  @DisplayName("Service token: a token with no exp is 401")
  void aTokenWithoutAnExpiryIsRefused() throws Exception {
    assertRefusedBecauseOf(ServiceTestTokens.Builder::withoutExpiry);
  }

  @Test
  @DisplayName("Service token: a token with no iat is 401, its lifetime cannot be bounded")
  void aTokenWithoutAnIssuedAtIsRefused() throws Exception {
    // exp is present and in the future, so a missing iat is the only defect.
    assertRefusedBecauseOf(ServiceTestTokens.Builder::withoutIssuedAt);
  }

  @Test
  @DisplayName("Service token: an expired token, exp 120 seconds ago, is 401")
  void anExpiredTokenIsRefused() throws Exception {
    // iat is before exp and the lifetime is under an hour, so the expiry is the only defect.
    Instant now = Instant.now();
    assertRefusedBecauseOf(
        token -> token.issuedAt(now.minusSeconds(3700)).expiresAt(now.minusSeconds(120)));
  }

  @Test
  @DisplayName("Service token: exp more than one hour after iat is 401")
  void aLifetimeLongerThanOneHourIsRefused() throws Exception {
    // The control has a lifetime of exactly one hour; this one is a second longer.
    Instant now = Instant.now();
    assertRefusedBecauseOf(
        token -> token.issuedAt(now).expiresAt(now.plusSeconds(MAX_LIFETIME_SECONDS + 1)));
  }

  @Test
  @DisplayName("Service token: an iat 30 seconds ahead of the clock is accepted, within the skew")
  void anIssuedAtWithinTheClockSkewAheadIsAccepted() throws Exception {
    Instant ahead = Instant.now().plusSeconds(30);
    assertAccepted(
        mockMvc,
        listedService().issuedAt(ahead).expiresAt(ahead.plusSeconds(MAX_LIFETIME_SECONDS)).build());
  }

  @Test
  @DisplayName("Service token: an iat more than 60 seconds ahead of the clock is 401")
  void anIssuedAtMoreThanTheClockSkewAheadIsRefused() throws Exception {
    // The lifetime stays exactly one hour, so the iat ahead of the clock is the only defect.
    Instant ahead = Instant.now().plusSeconds(120);
    assertRefusedBecauseOf(
        token -> token.issuedAt(ahead).expiresAt(ahead.plusSeconds(MAX_LIFETIME_SECONDS)));
  }

  // ---- the normal decoder is unchanged ----------------------------------------------------------

  @Test
  @DisplayName("Normal decoder: a token whose iss is not listed is verified as today")
  void aTokenWhoseIssuerIsNotListedIsVerifiedByTheNormalDecoder() throws Exception {
    assertAccepted(mockMvc, FunctionalTestJwtSupport.busopsToken());
  }

  @Test
  @DisplayName("Normal decoder: the same token with a wrong normal audience is 401")
  void aNormalTokenWithAWrongAudienceIsRefused() throws Exception {
    assertAccepted(mockMvc, FunctionalTestJwtSupport.busopsToken());

    assertGovernedUnauthorized(
        callWith(
            mockMvc,
            FunctionalTestJwtSupport.token(
                List.of("busops"),
                NORMAL_ISSUER,
                "another-service",
                Instant.now().plusSeconds(3600))));
  }

  @ParameterizedTest(name = "a service token issued by \"{0}\", which is not listed, is 401")
  @ValueSource(strings = {"ii-ms", "IC-MS", "ic-ms ", " ic-ms"})
  @DisplayName("Normal decoder: a name that is not listed, even a near miss, is not a service")
  void aNameThatIsNotListedGetsNoServiceTreatment(String name) throws Exception {
    // The token is a complete service token in every respect but the name, so only an exact match
    // of the listed name keeps it from the service decoder. The normal decoder then refuses it
    // for its issuer.
    assertAccepted(mockMvc, listedService().build());

    assertGovernedUnauthorized(callWith(mockMvc, ServiceTestTokens.forService(name).build()));
  }

  // ---- one decoder bean -------------------------------------------------------------------------

  @Test
  @DisplayName("Decoder bean: exactly one JwtDecoder exists and it still decodes a normal token")
  void exactlyOneJwtDecoderBeanExistsAndItStillDecodesANormalToken() {
    assertThat(context.getBeansOfType(JwtDecoder.class)).hasSize(1);

    Jwt jwt = context.getBean(JwtDecoder.class).decode(FunctionalTestJwtSupport.busopsToken());

    assertThat(jwt.getClaimAsString("iss")).isEqualTo(NORMAL_ISSUER);
  }
}

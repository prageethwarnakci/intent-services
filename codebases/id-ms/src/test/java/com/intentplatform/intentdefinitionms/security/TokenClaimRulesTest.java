package com.intentplatform.intentdefinitionms.security;

import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.assertAccepted;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.assertGovernedUnauthorized;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.callWith;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.intentplatform.intentdefinitionms.functional.support.ListedServiceIssuerNames;
import com.intentplatform.intentdefinitionms.functional.support.ServiceTestTokens;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.MACSigner;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The rest of the token rules of ID-AC-020 (issue 1774, step 3; ID MS Specification section 3.15,
 * Service JWT). A token that is not a service token is accepted only with an {@code exp} that has
 * not passed by more than 60 seconds; role values are matched without regard to letter case; and
 * the roles claim is a JSON array of strings for both decoders: an absent claim, a {@code null} one
 * or an empty array holds no role, any other shape makes the token invalid.
 *
 * <p>The tokens are signed here with the key the running context is configured with, read from
 * {@link IntentSecurityProperties}, so no key is written in this class. Every refusal is paired
 * with a control that the same token without the defect is accepted.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({SecurityConfigTest.PrivateController.class, ListedServiceIssuerNames.Config.class})
class TokenClaimRulesTest {

  private static final String LISTED = ListedServiceIssuerNames.LISTED_SERVICE;

  @Autowired private MockMvc mockMvc;
  @Autowired private IntentSecurityProperties securityProperties;

  /** The claims of a token that the normal decoder accepts, holding {@code busops}. */
  private Map<String, Object> normalClaims() {
    Instant now = Instant.now();
    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put("iss", securityProperties.issuer());
    claims.put("aud", securityProperties.audience());
    claims.put("sub", "normal-caller");
    claims.put("roles", List.of("busops"));
    claims.put("iat", now.getEpochSecond());
    claims.put("exp", now.plusSeconds(600).getEpochSecond());
    return claims;
  }

  /** The claims of a token that the service decoder accepts, holding {@code busops}. */
  private static Map<String, Object> serviceClaims() {
    Instant now = Instant.now();
    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put("iss", LISTED);
    claims.put("sub", LISTED);
    claims.put("aud", ServiceTestTokens.SERVICE_AUDIENCE);
    claims.put("roles", List.of("busops"));
    claims.put("iat", now.getEpochSecond());
    claims.put("exp", now.plusSeconds(600).getEpochSecond());
    return claims;
  }

  /** Signs the claims HS256 with the key of the running context, the local tier's one key. */
  private String sign(Map<String, Object> claims) {
    JWSObject jws = new JWSObject(new JWSHeader(JWSAlgorithm.HS256), new Payload(claims));
    try {
      jws.sign(new MACSigner(securityProperties.jwtSecret().getBytes(StandardCharsets.UTF_8)));
    } catch (JOSEException e) {
      throw new IllegalStateException("Failed to sign the test token", e);
    }
    return jws.serialize();
  }

  private String normalWith(String claim, Object value) {
    Map<String, Object> claims = normalClaims();
    claims.put(claim, value);
    return sign(claims);
  }

  private String normalWithout(String claim) {
    Map<String, Object> claims = normalClaims();
    claims.remove(claim);
    return sign(claims);
  }

  private String serviceWith(String claim, Object value) {
    Map<String, Object> claims = serviceClaims();
    claims.put(claim, value);
    return sign(claims);
  }

  private String serviceWithout(String claim) {
    Map<String, Object> claims = serviceClaims();
    claims.remove(claim);
    return sign(claims);
  }

  private void assertInsufficientRole(String token) throws Exception {
    callWith(mockMvc, token)
        .andExpect(status().isForbidden())
        .andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE))
        .andExpect(jsonPath("$.reason").value("INSUFFICIENT_ROLE"));
  }

  // ---- exp of a normal token --------------------------------------------------------------------

  @Test
  @DisplayName("Normal token: a token with no exp is 401")
  void aNormalTokenWithNoExpIs401() throws Exception {
    assertAccepted(mockMvc, sign(normalClaims()));

    assertGovernedUnauthorized(callWith(mockMvc, normalWithout("exp")));
  }

  @ParameterizedTest(name = "expired {0} seconds ago")
  @ValueSource(longs = {61, 90, 3600})
  @DisplayName("Normal token: a token expired by more than 60 seconds is 401")
  void aNormalTokenExpiredByMoreThan60SecondsIs401(long secondsAgo) throws Exception {
    assertAccepted(mockMvc, sign(normalClaims()));

    Instant expiry = Instant.now().minusSeconds(secondsAgo + 1);
    assertGovernedUnauthorized(callWith(mockMvc, normalWith("exp", expiry.getEpochSecond())));
  }

  @ParameterizedTest(name = "expired {0} seconds ago")
  @ValueSource(longs = {1, 30, 50})
  @DisplayName("Normal token: a token expired by less than 60 seconds is accepted")
  void aNormalTokenExpiredByLessThan60SecondsIsAccepted(long secondsAgo) throws Exception {
    Map<String, Object> claims = normalClaims();
    Instant now = Instant.now();
    claims.put("iat", now.minusSeconds(600).getEpochSecond());
    claims.put("exp", now.minusSeconds(secondsAgo).getEpochSecond());

    assertAccepted(mockMvc, sign(claims));
  }

  // ---- role values ------------------------------------------------------------------------------

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"busops", "BUSOPS", "BusOps", "bUsOpS", "DEVOPS", "DevOps"})
  @DisplayName("Roles: role values are matched without regard to letter case, on both decoders")
  void roleValuesAreMatchedWithoutRegardToLetterCase(String role) throws Exception {
    assertAccepted(mockMvc, normalWith("roles", List.of(role)));
    assertAccepted(mockMvc, serviceWith("roles", List.of(role)));
  }

  /**
   * Letter case is that of the ASCII letters, as for the group header: a value that only becomes
   * {@code busops} under a Unicode case mapping (the long s, U+017F, upper-cases to {@code S})
   * names no role, so it is ignored by the route rules.
   */
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"bu\u017Fops", "de\u1E7Dops", "busops\u0000", " busops"})
  @DisplayName("Roles: a value that matches a role only outside ASCII letter case names no role")
  void aRoleValueThatMatchesOnlyUnderAUnicodeCaseMappingNamesNoRole(String role) throws Exception {
    assertAccepted(mockMvc, normalWith("roles", List.of("busops")));

    assertInsufficientRole(normalWith("roles", List.of(role)));
    assertInsufficientRole(serviceWith("roles", List.of(role)));
  }

  // ---- shape of the roles claim -----------------------------------------------------------------

  @Test
  @DisplayName("Roles: a roles claim that is a single string is 401, on both decoders")
  void aRolesClaimThatIsASingleStringIs401() throws Exception {
    assertAccepted(mockMvc, normalWith("roles", List.of("busops")));
    assertAccepted(mockMvc, serviceWith("roles", List.of("busops")));

    assertGovernedUnauthorized(callWith(mockMvc, normalWith("roles", "busops")));
    assertGovernedUnauthorized(callWith(mockMvc, serviceWith("roles", "busops")));
  }

  @Test
  @DisplayName("Roles: a roles claim that is an object is 401, on both decoders")
  void aRolesClaimThatIsAnObjectIs401() throws Exception {
    Map<String, Object> object = Map.of("busops", true);

    assertGovernedUnauthorized(callWith(mockMvc, normalWith("roles", object)));
    assertGovernedUnauthorized(callWith(mockMvc, serviceWith("roles", object)));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"number", "boolean"})
  @DisplayName("Roles: a roles claim that is a number or a boolean is 401, on both decoders")
  void aRolesClaimThatIsAScalarOtherThanAStringIs401(String shape) throws Exception {
    Object value = shape.equals("number") ? 1 : Boolean.TRUE;

    assertGovernedUnauthorized(callWith(mockMvc, normalWith("roles", value)));
    assertGovernedUnauthorized(callWith(mockMvc, serviceWith("roles", value)));
  }

  static Stream<Arguments> arraysWithANonStringMember() {
    List<Object> withNull = new ArrayList<>(Arrays.asList("busops", null));
    return Stream.of(
        Arguments.of("a number", List.of("busops", 1)),
        Arguments.of("a boolean", List.of("busops", true)),
        Arguments.of("null", withNull),
        Arguments.of("an array", List.of("busops", List.of("devops"))),
        Arguments.of("an object", List.of("busops", Map.of("role", "devops"))));
  }

  @ParameterizedTest(name = "a member that is {0}")
  @MethodSource("arraysWithANonStringMember")
  @DisplayName("Roles: a roles array with a member that is not a string is 401, on both decoders")
  void aRolesClaimWithANonStringMemberIs401(String member, List<Object> roles) throws Exception {
    assertGovernedUnauthorized(callWith(mockMvc, normalWith("roles", roles)));
    assertGovernedUnauthorized(callWith(mockMvc, serviceWith("roles", roles)));
  }

  @Test
  @DisplayName("Roles: an absent, null or empty roles claim holds no role, so the route is 403")
  void anAbsentNullOrEmptyRolesClaimHoldsNoRole() throws Exception {
    assertAccepted(mockMvc, sign(normalClaims()));

    assertInsufficientRole(normalWithout("roles"));
    assertInsufficientRole(normalWith("roles", null));
    assertInsufficientRole(normalWith("roles", List.of()));
    assertInsufficientRole(serviceWithout("roles"));
    assertInsufficientRole(serviceWith("roles", null));
    assertInsufficientRole(serviceWith("roles", List.of()));
  }
}

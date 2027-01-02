package com.intentplatform.intentcontrollerms.security;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Mirrors id-ms's SecurityConfigTest: verifies both the JWT decoder/validator machinery (issuer,
 * audience, expiry -- {@link
 * org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors#user}
 * bypasses that entirely, so those specific checks need real signed tokens) and the route-level
 * BUSOPS/DEVOPS authorization rules from {@link SecurityConfig}, exercised against real {@code
 * /intentManagement/v5/intent} routes rather than a synthetic controller, since IC MS's real
 * controllers are already registered in this full-context test and a same-path synthetic one would
 * collide.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(SecurityConfigTest.PrivateController.class)
class SecurityConfigTest {

  private static final String SECRET = "intent-controller-ms-test-secret-1234567890";
  private static final String ISSUER = "https://example-oex.test";
  private static final String AUDIENCE = "intent-controller-ms";
  private static final String INTENT_BASE = "/intentManagement/v5/intent";

  @Autowired private MockMvc mockMvc;

  @Test
  void nonOperationalEndpointsRequireAuthentication() throws Exception {
    mockMvc.perform(get("/private")).andExpect(status().isUnauthorized());
  }

  /** IC-AC-032 / D8: a 401 for a missing token carries X-Platform-Extension false. */
  @Test
  void missingTokenUnauthorizedResponseCarriesPlatformExtensionFalse() throws Exception {
    mockMvc
        .perform(get(INTENT_BASE))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string("X-Platform-Extension", "false"));
  }

  /** IC-AC-032 / D8: a 401 for an invalid token carries X-Platform-Extension false. */
  @Test
  void invalidTokenUnauthorizedResponseCarriesPlatformExtensionFalse() throws Exception {
    mockMvc
        .perform(get(INTENT_BASE).header(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt"))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string("X-Platform-Extension", "false"));
  }

  /**
   * CR-001 / RFC 6750 section 3: an invalid bearer token's 401 carries a Bearer challenge with
   * error="invalid_token", alongside the governed D8 body and X-Platform-Extension false.
   */
  @Test
  void invalidTokenUnauthorizedResponseCarriesBearerInvalidTokenChallenge() throws Exception {
    mockMvc
        .perform(get(INTENT_BASE).header(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt"))
        .andExpect(status().isUnauthorized())
        .andExpect(header().exists(HttpHeaders.WWW_AUTHENTICATE))
        .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith("Bearer")))
        .andExpect(
            header()
                .string(HttpHeaders.WWW_AUTHENTICATE, containsString("error=\"invalid_token\"")))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
        .andExpect(jsonPath("$.reason").value("AUTHENTICATION_REQUIRED"));
  }

  /** CR-001: an expired token's 401 carries the same Bearer invalid_token challenge. */
  @Test
  void expiredTokenUnauthorizedResponseCarriesBearerInvalidTokenChallenge() throws Exception {
    mockMvc
        .perform(
            get(INTENT_BASE)
                .header(
                    HttpHeaders.AUTHORIZATION,
                    "Bearer "
                        + token(
                            List.of("busops"), ISSUER, AUDIENCE, Instant.now().minusSeconds(60))))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith("Bearer")))
        .andExpect(
            header()
                .string(HttpHeaders.WWW_AUTHENTICATE, containsString("error=\"invalid_token\"")))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
        .andExpect(jsonPath("$.reason").value("AUTHENTICATION_REQUIRED"));
  }

  /**
   * CR-001 / RFC 6750 section 3.1: a request with no credentials gets a bare Bearer challenge (no
   * error code), alongside the governed D8 body and X-Platform-Extension false.
   */
  @Test
  void missingTokenUnauthorizedResponseCarriesBareBearerChallenge() throws Exception {
    mockMvc
        .perform(get(INTENT_BASE))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
        .andExpect(jsonPath("$.reason").value("AUTHENTICATION_REQUIRED"));
  }

  /** IC-AC-032 / D8: a 403 for a wrong role carries X-Platform-Extension false. */
  @Test
  void wrongRoleForbiddenResponseCarriesPlatformExtensionFalse() throws Exception {
    mockMvc
        .perform(
            get(INTENT_BASE)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("readonly"))))
        .andExpect(status().isForbidden())
        .andExpect(header().string("X-Platform-Extension", "false"));
  }

  @Test
  void authenticatedRequestCanReachPastSecurityFilter() throws Exception {
    mockMvc.perform(get("/private").with(user("tester"))).andExpect(status().isOk());
  }

  @Test
  void unauthenticatedIntentRequestsAreRejected() throws Exception {
    mockMvc.perform(get(INTENT_BASE)).andExpect(status().isUnauthorized());
  }

  @Test
  void busopsCanListIntents() throws Exception {
    mockMvc
        .perform(
            get(INTENT_BASE)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("busops"))))
        .andExpect(status().isOk());
  }

  @Test
  void busopsCannotTerminateAnIntent() throws Exception {
    mockMvc
        .perform(
            delete(INTENT_BASE + "/INT-DOES-NOT-EXIST")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("busops")))
                .header(HttpHeaders.IF_MATCH, "irrelevant"))
        .andExpect(status().isForbidden());
  }

  @Test
  void devopsCanTerminateAnIntent() throws Exception {
    // DEVOPS clears the role check (no 403); the 404 below comes from the controller/service
    // layer for a genuinely unknown id, proving the request reached past authorization.
    mockMvc
        .perform(
            delete(INTENT_BASE + "/INT-DOES-NOT-EXIST")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("devops")))
                .header(HttpHeaders.IF_MATCH, "irrelevant"))
        .andExpect(status().isNotFound());
  }

  @Test
  void callerWithoutGovernanceRoleCannotListIntents() throws Exception {
    mockMvc
        .perform(
            get(INTENT_BASE)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("readonly"))))
        .andExpect(status().isForbidden());
  }

  @Test
  void hubSubscriptionRoutesRejectACallerWithoutHubopsOrDevops() throws Exception {
    // Spec section 26.1: the hub routes need HUBOPS or DEVOPS. "readonly" and BUSOPS hold neither,
    // so the security filter answers 403 before the controller can report the unknown id (404).
    for (String role : List.of("readonly", "busops")) {
      mockMvc
          .perform(
              get(INTENT_BASE + "/hub/sub-does-not-exist")
                  .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of(role))))
          .andExpect(status().isForbidden())
          .andExpect(header().string("X-Platform-Extension", "false"))
          .andExpect(jsonPath("$.reason").value("INSUFFICIENT_ROLE"));
    }
  }

  @Test
  void hubSubscriptionRoutesAdmitHubopsAndDevops() throws Exception {
    // HUBOPS and DEVOPS clear the role check; the 404 is the service layer reporting an unknown
    // subscription id, proving the request reached past authorization.
    for (String role : List.of("hubops", "devops")) {
      mockMvc
          .perform(
              get(INTENT_BASE + "/hub/sub-does-not-exist")
                  .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of(role))))
          .andExpect(status().isNotFound());
    }
  }

  /**
   * spring-boot-4-1-migration Task 3.3 / design.md D4 (revised 2026-09-13): {@code SecurityConfig}
   * already carries an explicit {@code http.csrf(csrf -> csrf.disable())}, and Security 7.1.1 does
   * not change that default (CSRF was already on-by-default under 6.5.11, per this service's own
   * spike decompiling {@code HttpSecurityConfiguration} across both Security versions -- see
   * inventory-ic-ms.md) -- this asserts that posture survives the Spring Boot 4.1.1 bump
   * unmodified: a state-changing POST carrying a valid bearer token but no CSRF token/header still
   * succeeds, rather than being rejected as it would be if CSRF enforcement were ever turned on for
   * this service.
   */
  @Test
  void postWithoutCsrfTokenSucceedsBecauseCsrfProtectionRemainsDisabled() throws Exception {
    String draftRequest =
        """
        {
          "name": "CSRF Regression Test Intent",
          "humanExpression": "Prove CSRF stays disabled across the Boot 4.1.1 bump.",
          "submit": false,
          "@type": "Intent",
          "@baseType": "Entity"
        }
        """;
    mockMvc
        .perform(
            post(INTENT_BASE)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("devops")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(draftRequest))
        .andExpect(status().isCreated());
  }

  @Test
  void healthRemainsUnauthenticated() throws Exception {
    mockMvc.perform(get("/health")).andExpect(status().isOk());
  }

  @Test
  void tokenWithWrongIssuerIsRejected() throws Exception {
    mockMvc
        .perform(
            get(INTENT_BASE)
                .header(
                    HttpHeaders.AUTHORIZATION,
                    "Bearer "
                        + token(
                            List.of("busops"),
                            "https://untrusted-issuer.example",
                            AUDIENCE,
                            Instant.now().plusSeconds(3600))))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void tokenWithWrongAudienceIsRejected() throws Exception {
    mockMvc
        .perform(
            get(INTENT_BASE)
                .header(
                    HttpHeaders.AUTHORIZATION,
                    "Bearer "
                        + token(
                            List.of("busops"),
                            ISSUER,
                            "another-service",
                            Instant.now().plusSeconds(3600))))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void expiredTokenIsRejected() throws Exception {
    mockMvc
        .perform(
            get(INTENT_BASE)
                .header(
                    HttpHeaders.AUTHORIZATION,
                    "Bearer "
                        + token(
                            List.of("busops"), ISSUER, AUDIENCE, Instant.now().minusSeconds(60))))
        .andExpect(status().isUnauthorized());
  }

  private String token(List<String> roles) throws JOSEException {
    return token(roles, ISSUER, AUDIENCE, Instant.now().plusSeconds(3600));
  }

  private String token(List<String> roles, String issuer, String audience, Instant expiration)
      throws JOSEException {
    JWTClaimsSet claimsSet =
        new JWTClaimsSet.Builder()
            .subject("tester")
            .issuer(issuer)
            .audience(audience)
            .claim("roles", roles)
            .issueTime(java.util.Date.from(Instant.now()))
            .expirationTime(java.util.Date.from(expiration))
            .build();
    SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claimsSet);
    jwt.sign(new MACSigner(SECRET));
    return jwt.serialize();
  }

  @org.springframework.web.bind.annotation.RestController
  static class PrivateController {

    @org.springframework.web.bind.annotation.GetMapping("/private")
    String privateEndpoint() {
      return "ok";
    }
  }
}

package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

@SpringBootTest
@AutoConfigureMockMvc
@Import(SecurityConfigTest.PrivateController.class)
class SecurityConfigTest {

  private static final String SECRET = "intent-definition-ms-test-secret-1234567890";
  private static final String ISSUER = "https://example-oex.test";
  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final List<String> SPECIFICATION_ROLES = List.of("busops", "devops");
  private static final List<String> HUB_ROLES = List.of("hubops", "devops");

  /**
   * One {@code GET} role rule of {@code SecurityConfig}: a route that the rule covers, the roles
   * the rule lists, and roles that it does not list. A {@code HEAD} request on the route meets the
   * same rule, so the table is the place to add a row when a {@code GET} rule is added.
   */
  record ReadRoute(String name, String path, List<String> listedRoles, List<String> unlistedRoles) {

    @Override
    public String toString() {
      return name;
    }
  }

  private static final List<ReadRoute> READ_ROUTES =
      List.of(
          new ReadRoute("list", SPEC_BASE, SPECIFICATION_ROLES, List.of("hubops", "readonly")),
          new ReadRoute(
              "draft",
              SPEC_BASE + "/draft/draft-1",
              SPECIFICATION_ROLES,
              List.of("hubops", "readonly")),
          new ReadRoute(
              "by id", SPEC_BASE + "/spec-1", SPECIFICATION_ROLES, List.of("hubops", "readonly")),
          new ReadRoute("hub", SPEC_BASE + "/hub/sub-1", HUB_ROLES, List.of("busops", "readonly")));

  @Autowired private MockMvc mockMvc;

  @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;

  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  private RequestMappingHandlerMapping handlerMapping;

  @Test
  void nonOperationalEndpointsRequireAuthentication() throws Exception {
    mockMvc
        .perform(get("/intentManagement/v5/intentSpecification/private"))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string("X-Platform-Extension", "true"));
  }

  @Test
  void busopsCanReadSpecifications() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/private")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("busops"))))
        .andExpect(status().isOk());
  }

  @Test
  void busopsCanCreateDrafts() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("busops")))
                .contentType("application/json")
                .content(
                    NaasFixtures.completeCreate(
                        jdbc,
                        """
                                {
                                  "specKey": "auth-test-spec",
                                  "name": "Authorisation Test Specification"
                                }
                                """)))
        .andExpect(status().isCreated());
  }

  /**
   * spring-boot-4-1-migration Task 2.3 / design.md D4 (revised 2026-09-13): {@code SecurityConfig}
   * already carries an explicit {@code http.csrf(csrf -> csrf.disable())}, and Security 7.1.1 does
   * not change that default (CSRF was already on-by-default under 6.5.11, per the icb-ms/ic-ms
   * spikes' decompiled {@code HttpSecurityConfiguration} comparison) -- this asserts that posture
   * survives the Spring Boot 4.1.1 bump unmodified: a state-changing POST carrying a valid bearer
   * token but no CSRF token/header still succeeds, rather than being rejected as it would be if
   * CSRF enforcement were ever turned on for this service.
   */
  @Test
  void postWithoutCsrfTokenSucceedsBecauseCsrfProtectionRemainsDisabled() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("busops")))
                .contentType("application/json")
                .content(
                    NaasFixtures.completeCreate(
                        jdbc,
                        """
                                {
                                  "specKey": "csrf-regression-spec",
                                  "name": "CSRF Regression Test Specification"
                                }
                                """)))
        .andExpect(status().isCreated());
  }

  @Test
  void busopsCannotRetireSpecifications() throws Exception {
    mockMvc
        .perform(
            delete("/intentManagement/v5/intentSpecification/spec-1")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("busops"))))
        .andExpect(status().isForbidden())
        .andExpect(header().string("X-Platform-Extension", "true"));
  }

  @Test
  void devopsCanRetireSpecifications() throws Exception {
    mockMvc
        .perform(
            delete("/intentManagement/v5/intentSpecification/spec-1")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("devops"))))
        .andExpect(status().isPreconditionRequired());
  }

  @Test
  void hubopsCanAccessHubOperations() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/hub/sub-1")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("hubops"))))
        .andExpect(status().isNotFound());
  }

  @Test
  void devopsCanAccessHubOperations() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/hub/sub-1")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("devops"))))
        .andExpect(status().isNotFound());
  }

  @Test
  void callerWithoutHubopsOrDevopsCannotAccessHubOperations() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/hub/sub-1")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("busops"))))
        .andExpect(status().isForbidden());
  }

  @Test
  void callerWithoutGovernanceRoleCannotReadSpecifications() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/private")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of("readonly"))))
        .andExpect(status().isForbidden());
  }

  @Test
  void healthRemainsUnauthenticated() throws Exception {
    mockMvc.perform(get("/health")).andExpect(status().isOk());
  }

  @Test
  void tokenWithWrongIssuerIsRejected() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/private")
                .header(
                    HttpHeaders.AUTHORIZATION,
                    "Bearer "
                        + token(
                            List.of("busops"),
                            "https://untrusted-issuer.example",
                            "intent-definition-ms",
                            Instant.now().plusSeconds(3600))))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void tokenWithWrongAudienceIsRejected() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/private")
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
            get("/intentManagement/v5/intentSpecification/private")
                .header(
                    HttpHeaders.AUTHORIZATION,
                    "Bearer "
                        + token(
                            List.of("busops"),
                            ISSUER,
                            "intent-definition-ms",
                            Instant.now().minusSeconds(60))))
        .andExpect(status().isUnauthorized());
  }

  static Stream<ReadRoute> readRoutes() {
    return READ_ROUTES.stream();
  }

  static Stream<Arguments> callersWithoutListedRole() {
    return READ_ROUTES.stream()
        .flatMap(route -> route.unlistedRoles().stream().map(role -> Arguments.of(route, role)));
  }

  static Stream<Arguments> callersWithListedRole() {
    return READ_ROUTES.stream()
        .flatMap(route -> route.listedRoles().stream().map(role -> Arguments.of(route, role)));
  }

  @ParameterizedTest(name = "HEAD on the {0} route by {1} is refused like GET")
  @MethodSource("callersWithoutListedRole")
  void headByCallerWithoutListedRoleIsRefusedLikeGet(ReadRoute route, String role)
      throws Exception {
    MvcResult getResult =
        mockMvc
            .perform(asCaller(get(route.path()), role))
            .andExpect(status().isForbidden())
            .andExpect(header().string("X-Platform-Extension", "true"))
            .andReturn();

    MvcResult headResult =
        mockMvc
            .perform(asCaller(head(route.path()), role))
            .andExpect(status().isForbidden())
            .andExpect(header().string("X-Platform-Extension", "true"))
            .andExpect(header().doesNotExist("X-Total-Count"))
            .andReturn();

    assertThat(headersOf(headResult)).isEqualTo(headersOf(getResult));
  }

  /**
   * MockMvc does not drop the body of a {@code HEAD} response as the servlet container does, so the
   * empty body of an allowed {@code HEAD} is asserted over real HTTP in {@code
   * HeadRequestsFunctionalTest}.
   */
  @ParameterizedTest(name = "HEAD on the {0} route by {1} is answered with the status of GET")
  @MethodSource("callersWithListedRole")
  void headByCallerWithListedRoleIsAnsweredWithTheStatusOfGet(ReadRoute route, String role)
      throws Exception {
    MvcResult getResult = mockMvc.perform(asCaller(get(route.path()), role)).andReturn();
    MvcResult headResult = mockMvc.perform(asCaller(head(route.path()), role)).andReturn();

    assertThat(getResult.getResponse().getStatus()).as("GET status").isNotIn(401, 403);
    assertThat(headResult.getResponse().getStatus())
        .as("HEAD status")
        .isEqualTo(getResult.getResponse().getStatus());
  }

  @ParameterizedTest(name = "HEAD on the list route by {0} carries the total count of GET")
  @ValueSource(strings = {"busops", "devops"})
  void headOnTheListRouteCarriesTheTotalCountOfGet(String role) throws Exception {
    MvcResult getResult =
        mockMvc
            .perform(asCaller(get(SPEC_BASE), role))
            .andExpect(status().isOk())
            .andExpect(header().exists("X-Total-Count"))
            .andReturn();

    MvcResult headResult = mockMvc.perform(asCaller(head(SPEC_BASE), role)).andReturn();

    assertThat(headResult.getResponse().getStatus()).isEqualTo(200);
    assertThat(headResult.getResponse().getHeader("X-Total-Count"))
        .isEqualTo(getResult.getResponse().getHeader("X-Total-Count"));
  }

  @ParameterizedTest(name = "HEAD on the {0} route without a token is refused like GET")
  @MethodSource("readRoutes")
  void headWithoutTokenIsRefusedLikeGet(ReadRoute route) throws Exception {
    MvcResult getResult =
        mockMvc
            .perform(get(route.path()))
            .andExpect(status().isUnauthorized())
            .andExpect(header().string("X-Platform-Extension", "true"))
            .andReturn();

    MvcResult headResult =
        mockMvc
            .perform(head(route.path()))
            .andExpect(status().isUnauthorized())
            .andExpect(header().string("X-Platform-Extension", "true"))
            .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
            .andReturn();

    assertThat(headersOf(headResult)).isEqualTo(headersOf(getResult));
  }

  /**
   * The table above can fall behind the routes: this walks every {@code GET} route that the
   * application maps under the specification base, the test route included, so a {@code GET} role
   * rule added without its {@code HEAD} rule is caught even when nobody adds a row.
   */
  @Test
  void headOnEveryGetRouteUnderTheSpecificationBaseAnswersWithTheStatusOfGet() throws Exception {
    List<String> paths = getRoutePathsUnder(SPEC_BASE);
    assertThat(paths).as("GET routes found").hasSizeGreaterThanOrEqualTo(READ_ROUTES.size());

    // A null role is a caller with no token.
    List<String> callers = Arrays.asList(null, "busops", "devops", "hubops", "readonly");
    SoftAssertions softly = new SoftAssertions();
    for (String path : paths) {
      for (String role : callers) {
        int getStatus =
            mockMvc.perform(asCaller(get(path), role)).andReturn().getResponse().getStatus();
        int headStatus =
            mockMvc.perform(asCaller(head(path), role)).andReturn().getResponse().getStatus();
        softly
            .assertThat(headStatus)
            .as("HEAD %s by %s (GET answers %d)", path, role == null ? "no token" : role, getStatus)
            .isEqualTo(getStatus);
      }
    }
    softly.assertAll();
  }

  private List<String> getRoutePathsUnder(String base) {
    return handlerMapping.getHandlerMethods().keySet().stream()
        .filter(info -> info.getMethodsCondition().getMethods().contains(RequestMethod.GET))
        .flatMap(info -> info.getPathPatternsCondition().getPatternValues().stream())
        .filter(path -> path.startsWith(base))
        .map(path -> path.replaceAll("\\{[^/}]+}", "probe-1"))
        .distinct()
        .sorted()
        .toList();
  }

  /** Adds a bearer token carrying the role; a null role sends the request without a token. */
  private MockHttpServletRequestBuilder asCaller(MockHttpServletRequestBuilder request, String role)
      throws JOSEException {
    return role == null
        ? request
        : request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token(List.of(role)));
  }

  /** The response headers, apart from the correlation id, which is new for every request. */
  private static Map<String, List<String>> headersOf(MvcResult result) {
    MockHttpServletResponse response = result.getResponse();
    Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    response.getHeaderNames().stream()
        .filter(name -> !name.equalsIgnoreCase("X-Correlation-Id"))
        .forEach(name -> headers.put(name, response.getHeaders(name)));
    return headers;
  }

  private String token(List<String> roles) throws JOSEException {
    return token(roles, ISSUER, "intent-definition-ms", Instant.now().plusSeconds(3600));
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

    @org.springframework.web.bind.annotation.GetMapping(
        "/intentManagement/v5/intentSpecification/private")
    String privateEndpoint() {
      return "ok";
    }
  }
}

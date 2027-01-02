package com.intentplatform.intentcontrollerms.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.persistence.CallbackUrlValidator;
import com.intentplatform.intentcontrollerms.persistence.EventSubscriptionRecordRepository;
import java.net.InetAddress;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * D6 part 1: the five hub routes need {@code HUBOPS} or {@code DEVOPS} (ic-ms specification section
 * 26.1, "Hub subscription rule"; IC-AC-029). Any other caller with a valid token gets {@code 403
 * FORBIDDEN / INSUFFICIENT_ROLE} with {@code X-Platform-Extension: false} and no state change; an
 * unauthenticated caller is still {@code 401} with its Bearer challenge. The owner rule
 * (creator-or-DEVOPS, non-owner 404) is D6 part 2 and is deliberately not exercised here: every
 * retrieve and delete below is made by the subscription's own creator.
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:ichubrolegate;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class HubRoleGateTest {

  private static final String STRICT_HUB = "/intentManagement/v5/hub";
  private static final String DOMAIN_HUB = "/intentManagement/v5/intent/hub";

  private static final String CREATE_REQUEST =
      """
      {
        "callback": "https://ime.example.com/listener/intent/events",
        "query": "eventType=IntentStatusChangeEvent",
        "@type": "EventSubscription"
      }
      """;

  /** The five hub routes. {@code needsId} routes act on an existing subscription. */
  enum HubRoute {
    STRICT_CREATE(HttpMethod.POST, STRICT_HUB, false),
    STRICT_DELETE(HttpMethod.DELETE, STRICT_HUB, true),
    DOMAIN_CREATE(HttpMethod.POST, DOMAIN_HUB, false),
    DOMAIN_RETRIEVE(HttpMethod.GET, DOMAIN_HUB, true),
    DOMAIN_DELETE(HttpMethod.DELETE, DOMAIN_HUB, true);

    final HttpMethod method;
    final String base;
    final boolean needsId;

    HubRoute(HttpMethod method, String base, boolean needsId) {
      this.method = method;
      this.base = base;
      this.needsId = needsId;
    }
  }

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private EventSubscriptionRecordRepository repository;

  @MockitoBean private CallbackUrlValidator.HostnameResolver hostnameResolver;

  @BeforeEach
  void stubCallbackHostnameResolution() throws Exception {
    when(hostnameResolver.resolve(anyString()))
        .thenAnswer(
            invocation -> {
              String hostname = invocation.getArgument(0);
              return "ime.example.com".equals(hostname)
                  ? new InetAddress[] {InetAddress.getByName("203.0.113.10")}
                  : InetAddress.getAllByName(hostname);
            });
  }

  private record Created(String id, String etag) {}

  /** Creates a subscription as {@code token} on the domain route; any ETag is route-independent. */
  private Created createAs(String token) throws Exception {
    var response =
        mockMvc
            .perform(
                MockMvcRequestBuilders.post(DOMAIN_HUB)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .content(CREATE_REQUEST))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse();
    return new Created(
        objectMapper.readTree(response.getContentAsString()).path("id").asText(),
        response.getHeader(HttpHeaders.ETAG));
  }

  private ResultActions call(HubRoute route, String id, String ifMatch, String token)
      throws Exception {
    String path = route.needsId ? route.base + "/" + id : route.base;
    MockHttpServletRequestBuilder request =
        MockMvcRequestBuilders.request(route.method, path)
            .accept(MediaType.APPLICATION_JSON)
            .contentType(MediaType.APPLICATION_JSON);
    if (route.method == HttpMethod.POST) {
      request.content(CREATE_REQUEST);
    }
    if (ifMatch != null) {
      request.header(HttpHeaders.IF_MATCH, ifMatch);
    }
    if (token != null) {
      request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }
    return mockMvc.perform(request);
  }

  private void assertInsufficientRole(ResultActions result) throws Exception {
    result
        .andExpect(status().isForbidden())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("FORBIDDEN"))
        .andExpect(jsonPath("$.reason").value("INSUFFICIENT_ROLE"));
  }

  private boolean isActive(String id) {
    return repository
        .findBySubscriptionId(id)
        .filter(record -> record.getDeletedAt() == null)
        .isPresent();
  }

  // --- negative: a valid token without HUBOPS or DEVOPS is 403 and changes nothing ---

  @ParameterizedTest
  @EnumSource(HubRoute.class)
  void busopsOnlyCallerIsForbiddenOnEveryHubRoute(HubRoute route) throws Exception {
    Created existing = createAs(FunctionalTestJwtSupport.devopsToken());
    long rowsBefore = repository.count();

    assertInsufficientRole(
        call(route, existing.id(), existing.etag(), FunctionalTestJwtSupport.busopsToken()));

    assertThat(repository.count()).as("no subscription row created").isEqualTo(rowsBefore);
    assertThat(isActive(existing.id())).as("existing subscription not deleted").isTrue();
  }

  @ParameterizedTest
  @EnumSource(HubRoute.class)
  void callerWithNoRolesIsForbiddenOnEveryHubRoute(HubRoute route) throws Exception {
    Created existing = createAs(FunctionalTestJwtSupport.devopsToken());
    long rowsBefore = repository.count();

    assertInsufficientRole(
        call(route, existing.id(), existing.etag(), FunctionalTestJwtSupport.token(List.of())));

    assertThat(repository.count()).as("no subscription row created").isEqualTo(rowsBefore);
    assertThat(isActive(existing.id())).as("existing subscription not deleted").isTrue();
  }

  @ParameterizedTest
  @EnumSource(HubRoute.class)
  void callerWithOnlyAnUnrelatedRoleIsForbiddenOnEveryHubRoute(HubRoute route) throws Exception {
    Created existing = createAs(FunctionalTestJwtSupport.devopsToken());
    long rowsBefore = repository.count();

    assertInsufficientRole(
        call(
            route,
            existing.id(),
            existing.etag(),
            FunctionalTestJwtSupport.noGovernanceRoleToken()));

    assertThat(repository.count()).as("no subscription row created").isEqualTo(rowsBefore);
    assertThat(isActive(existing.id())).as("existing subscription not deleted").isTrue();
  }

  // --- positive: HUBOPS and DEVOPS are allowed (caller is always the creator) ---

  @ParameterizedTest
  @EnumSource(HubRoute.class)
  void hubopsCallerIsAllowedOnEveryHubRoute(HubRoute route) throws Exception {
    String token = FunctionalTestJwtSupport.hubopsToken();
    Created own = createAs(token);

    call(route, own.id(), own.etag(), token)
        .andExpect(status().is(route.method == HttpMethod.POST ? 201 : successFor(route)));
  }

  @ParameterizedTest
  @EnumSource(HubRoute.class)
  void devopsCallerIsAllowedOnEveryHubRoute(HubRoute route) throws Exception {
    String token = FunctionalTestJwtSupport.devopsToken();
    Created own = createAs(token);

    call(route, own.id(), own.etag(), token)
        .andExpect(status().is(route.method == HttpMethod.POST ? 201 : successFor(route)));
  }

  private static int successFor(HubRoute route) {
    return route.method == HttpMethod.GET ? 200 : 204;
  }

  // --- control: unauthenticated stays 401 with its Bearer challenge ---

  @ParameterizedTest
  @EnumSource(HubRoute.class)
  void unauthenticatedCallerStillGets401WithBearerChallengeOnEveryHubRoute(HubRoute route)
      throws Exception {
    call(route, "sub-any", "irrelevant", null)
        .andExpect(status().isUnauthorized())
        .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith("Bearer")))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
  }

  // --- check order: existence 404 before 428/412 on DELETE (spec 26.1 / section 3.1) ---

  @ParameterizedTest
  @EnumSource(
      value = HubRoute.class,
      names = {"STRICT_DELETE", "DOMAIN_DELETE"})
  void deleteOfUnknownIdWithNoIfMatchReturns404Not428(HubRoute route) throws Exception {
    call(route, "sub-does-not-exist", null, FunctionalTestJwtSupport.devopsToken())
        .andExpect(status().isNotFound())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
  }

  @ParameterizedTest
  @EnumSource(
      value = HubRoute.class,
      names = {"STRICT_DELETE", "DOMAIN_DELETE"})
  void deleteOfUnknownIdWithStaleIfMatchReturns404(HubRoute route) throws Exception {
    call(route, "sub-does-not-exist", "stale-etag-v1", FunctionalTestJwtSupport.devopsToken())
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
  }

  /** Control (passes today): an existing subscription with no If-Match is still 428. */
  @ParameterizedTest
  @EnumSource(
      value = HubRoute.class,
      names = {"STRICT_DELETE", "DOMAIN_DELETE"})
  void deleteOfExistingSubscriptionWithNoIfMatchReturns428(HubRoute route) throws Exception {
    String token = FunctionalTestJwtSupport.devopsToken();
    Created existing = createAs(token);

    call(route, existing.id(), null, token)
        .andExpect(status().is(428))
        .andExpect(jsonPath("$.reason").value("IF_MATCH_REQUIRED"));

    assertThat(isActive(existing.id())).isTrue();
  }

  /** Control (passes today): an existing subscription with a stale If-Match is still 412. */
  @ParameterizedTest
  @EnumSource(
      value = HubRoute.class,
      names = {"STRICT_DELETE", "DOMAIN_DELETE"})
  void deleteOfExistingSubscriptionWithStaleIfMatchReturns412(HubRoute route) throws Exception {
    String token = FunctionalTestJwtSupport.devopsToken();
    Created existing = createAs(token);

    call(route, existing.id(), "stale-etag-v1", token)
        .andExpect(status().isPreconditionFailed())
        .andExpect(jsonPath("$.reason").value("ETAG_MISMATCH"));

    assertThat(isActive(existing.id())).isTrue();
  }

  /** Control (passes today): a matching If-Match deletes. */
  @ParameterizedTest
  @EnumSource(
      value = HubRoute.class,
      names = {"STRICT_DELETE", "DOMAIN_DELETE"})
  void deleteOfExistingSubscriptionWithMatchingIfMatchReturns204(HubRoute route) throws Exception {
    String token = FunctionalTestJwtSupport.devopsToken();
    Created existing = createAs(token);

    call(route, existing.id(), existing.etag(), token).andExpect(status().isNoContent());

    assertThat(isActive(existing.id())).isFalse();
  }

  // --- CR-001: every method on both hub path families is gated, not just the five routes ---

  /** Path shapes under a hub prefix: the collection, an item, and a deeper unknown sub-path. */
  enum HubPath {
    COLLECTION,
    EXISTING_ITEM,
    UNKNOWN_ITEM,
    SUB_PATH_OF_EXISTING_ITEM;

    String resolve(String prefix, String existingId) {
      return switch (this) {
        case COLLECTION -> prefix;
        case EXISTING_ITEM -> prefix + "/" + existingId;
        case UNKNOWN_ITEM -> prefix + "/sub-does-not-exist";
        case SUB_PATH_OF_EXISTING_ITEM -> prefix + "/" + existingId + "/x";
      };
    }
  }

  private static final List<HttpMethod> ALL_METHODS =
      List.of(
          HttpMethod.GET,
          HttpMethod.HEAD,
          HttpMethod.POST,
          HttpMethod.PUT,
          HttpMethod.PATCH,
          HttpMethod.DELETE);

  /**
   * Every method x path shape x prefix, minus the combinations the five-route tests above already
   * cover: POST on both collections, DELETE of an existing item on both prefixes, and GET of an
   * existing item on the domain prefix.
   */
  static Stream<Arguments> everyMethodOnEveryHubPath() {
    return Stream.of(STRICT_HUB, DOMAIN_HUB)
        .flatMap(
            prefix ->
                ALL_METHODS.stream()
                    .flatMap(
                        method ->
                            Stream.of(HubPath.values())
                                .filter(
                                    path ->
                                        !(method == HttpMethod.POST && path == HubPath.COLLECTION)
                                            && !(method == HttpMethod.DELETE
                                                && path == HubPath.EXISTING_ITEM)
                                            && !(method == HttpMethod.GET
                                                && path == HubPath.EXISTING_ITEM
                                                && prefix.equals(DOMAIN_HUB)))
                                .map(path -> Arguments.of(method, prefix, path))));
  }

  private ResultActions callPath(HttpMethod method, String path, String ifMatch, String token)
      throws Exception {
    MockHttpServletRequestBuilder request =
        MockMvcRequestBuilders.request(method, path)
            .accept(MediaType.APPLICATION_JSON)
            .contentType(MediaType.APPLICATION_JSON);
    if (method == HttpMethod.POST || method == HttpMethod.PUT || method == HttpMethod.PATCH) {
      request.content(CREATE_REQUEST);
    }
    if (ifMatch != null) {
      request.header(HttpHeaders.IF_MATCH, ifMatch);
    }
    if (token != null) {
      request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }
    return mockMvc.perform(request);
  }

  private void assertForbiddenWithNoStateChange(
      String token, HttpMethod method, String prefix, HubPath shape) throws Exception {
    Created existing = createAs(FunctionalTestJwtSupport.devopsToken());
    long rowsBefore = repository.count();

    assertInsufficientRole(
        callPath(method, shape.resolve(prefix, existing.id()), existing.etag(), token));

    assertThat(repository.count()).as("no subscription row created").isEqualTo(rowsBefore);
    assertThat(isActive(existing.id())).as("existing subscription not deleted").isTrue();
  }

  @ParameterizedTest(name = "BUSOPS-only: {0} {1} {2}")
  @MethodSource("everyMethodOnEveryHubPath")
  void busopsOnlyCallerIsForbiddenOnEveryMethodAndHubPath(
      HttpMethod method, String prefix, HubPath shape) throws Exception {
    assertForbiddenWithNoStateChange(FunctionalTestJwtSupport.busopsToken(), method, prefix, shape);
  }

  @ParameterizedTest(name = "no roles: {0} {1} {2}")
  @MethodSource("everyMethodOnEveryHubPath")
  void callerWithNoRolesIsForbiddenOnEveryMethodAndHubPath(
      HttpMethod method, String prefix, HubPath shape) throws Exception {
    assertForbiddenWithNoStateChange(
        FunctionalTestJwtSupport.token(List.of()), method, prefix, shape);
  }

  @ParameterizedTest(name = "unrelated role: {0} {1} {2}")
  @MethodSource("everyMethodOnEveryHubPath")
  void callerWithOnlyAnUnrelatedRoleIsForbiddenOnEveryMethodAndHubPath(
      HttpMethod method, String prefix, HubPath shape) throws Exception {
    assertForbiddenWithNoStateChange(
        FunctionalTestJwtSupport.noGovernanceRoleToken(), method, prefix, shape);
  }

  /** Control (passes today): unauthenticated is 401 with the Bearer challenge on every method. */
  @ParameterizedTest(name = "unauthenticated: {0} {1} {2}")
  @MethodSource("everyMethodOnEveryHubPath")
  void unauthenticatedCallerGets401OnEveryMethodAndHubPath(
      HttpMethod method, String prefix, HubPath shape) throws Exception {
    Created existing = createAs(FunctionalTestJwtSupport.devopsToken());

    callPath(method, shape.resolve(prefix, existing.id()), existing.etag(), null)
        .andExpect(status().isUnauthorized())
        .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith("Bearer")))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
  }

  /** HEAD follows the GET mapping for an authorised caller; it is never refused as a role gap. */
  @ParameterizedTest
  @MethodSource("hubRoleTokens")
  void authorisedCallerHeadOnExistingDomainSubscriptionIsNotForbidden(String token)
      throws Exception {
    Created existing = createAs(token);

    callPath(HttpMethod.HEAD, DOMAIN_HUB + "/" + existing.id(), null, token)
        .andExpect(status().is(not(403)))
        .andExpect(status().is(not(401)))
        .andExpect(status().isOk())
        .andExpect(header().string(HttpHeaders.ETAG, notNullValue()));
  }

  static Stream<String> hubRoleTokens() {
    return Stream.of(
        FunctionalTestJwtSupport.hubopsToken(), FunctionalTestJwtSupport.devopsToken());
  }

  /**
   * Unsupported methods stay 405 in the platform shape, with an Allow header, for HUBOPS/DEVOPS.
   */
  @ParameterizedTest
  @MethodSource("unsupportedMethodCases")
  void authorisedCallerUnsupportedMethodOnHubPathIs405WithAllowHeader(
      String token, HttpMethod method, String prefix, HubPath shape) throws Exception {
    Created existing = createAs(token);

    callPath(method, shape.resolve(prefix, existing.id()), existing.etag(), token)
        .andExpect(status().isMethodNotAllowed())
        .andExpect(header().string(HttpHeaders.ALLOW, notNullValue()))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
  }

  static Stream<Arguments> unsupportedMethodCases() {
    return hubRoleTokens()
        .flatMap(
            token ->
                Stream.of(
                    Arguments.of(token, HttpMethod.PUT, STRICT_HUB, HubPath.COLLECTION),
                    Arguments.of(token, HttpMethod.GET, STRICT_HUB, HubPath.COLLECTION),
                    Arguments.of(token, HttpMethod.PATCH, DOMAIN_HUB, HubPath.EXISTING_ITEM),
                    Arguments.of(token, HttpMethod.PUT, DOMAIN_HUB, HubPath.EXISTING_ITEM),
                    Arguments.of(token, HttpMethod.PATCH, STRICT_HUB, HubPath.EXISTING_ITEM)));
  }

  /**
   * An unknown sub-path under either prefix is 404 (reason ROUTE_NOT_FOUND) for an authorised
   * caller.
   */
  @ParameterizedTest
  @MethodSource("hubRoleTokens")
  void authorisedCallerUnknownHubSubPathIs404RouteNotFound(String token) throws Exception {
    Created existing = createAs(token);

    for (String prefix : List.of(STRICT_HUB, DOMAIN_HUB)) {
      callPath(
              HttpMethod.GET,
              HubPath.SUB_PATH_OF_EXISTING_ITEM.resolve(prefix, existing.id()),
              null,
              token)
          .andExpect(status().isNotFound())
          .andExpect(header().string("X-Platform-Extension", "false"))
          .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
          .andExpect(jsonPath("$.reason").value("ROUTE_NOT_FOUND"));
    }
  }

  // --- OPTIONS is gated like every other method on the hub path families (CR-001) ---

  private ResultActions options(String path, String token, boolean preflight) throws Exception {
    MockHttpServletRequestBuilder request = MockMvcRequestBuilders.options(path);
    if (preflight) {
      request
          .header(HttpHeaders.ORIGIN, "https://example.test")
          .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET");
    }
    if (token != null) {
      request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }
    return mockMvc.perform(request);
  }

  /** OPTIONS target paths: the collection and an existing item, on both prefixes. */
  static Stream<Arguments> optionsPaths() {
    return Stream.of(STRICT_HUB, DOMAIN_HUB)
        .flatMap(
            prefix ->
                Stream.of(HubPath.COLLECTION, HubPath.EXISTING_ITEM)
                    .flatMap(
                        shape ->
                            Stream.of(false, true)
                                .map(preflight -> Arguments.of(prefix, shape, preflight))));
  }

  @ParameterizedTest(name = "OPTIONS no token: {0} {1} preflight={2}")
  @MethodSource("optionsPaths")
  void optionsWithoutTokenOnHubPathGets401WithBearerChallenge(
      String prefix, HubPath shape, boolean preflight) throws Exception {
    Created existing = createAs(FunctionalTestJwtSupport.devopsToken());

    options(shape.resolve(prefix, existing.id()), null, preflight)
        .andExpect(status().isUnauthorized())
        .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith("Bearer")))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
  }

  @ParameterizedTest(name = "OPTIONS BUSOPS-only: {0} {1} preflight={2}")
  @MethodSource("optionsPaths")
  void optionsByBusopsOnlyCallerOnHubPathIsForbidden(
      String prefix, HubPath shape, boolean preflight) throws Exception {
    Created existing = createAs(FunctionalTestJwtSupport.devopsToken());

    assertInsufficientRole(
        options(
            shape.resolve(prefix, existing.id()),
            FunctionalTestJwtSupport.busopsToken(),
            preflight));
  }

  @ParameterizedTest(name = "OPTIONS no roles: {0} {1} preflight={2}")
  @MethodSource("optionsPaths")
  void optionsByCallerWithNoRolesOnHubPathIsForbidden(
      String prefix, HubPath shape, boolean preflight) throws Exception {
    Created existing = createAs(FunctionalTestJwtSupport.devopsToken());

    assertInsufficientRole(
        options(
            shape.resolve(prefix, existing.id()),
            FunctionalTestJwtSupport.token(List.of()),
            preflight));
  }

  /**
   * Observed: a plain OPTIONS by HUBOPS/DEVOPS is 200 on the item and collection paths of both
   * prefixes; there is no CORS configuration, so no Access-Control-Allow-Origin is ever emitted.
   */
  @ParameterizedTest(name = "OPTIONS authorised: {0} {1} {2}")
  @MethodSource("authorisedOptionsCases")
  void optionsByHubRoleCallerOnHubPathIsServedNotRefused(String token, String prefix, HubPath shape)
      throws Exception {
    Created existing = createAs(token);

    options(shape.resolve(prefix, existing.id()), token, false)
        .andExpect(status().isOk())
        .andExpect(header().string(HttpHeaders.ALLOW, notNullValue()))
        .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
  }

  static Stream<Arguments> authorisedOptionsCases() {
    return hubRoleTokens()
        .flatMap(
            token ->
                Stream.of(STRICT_HUB, DOMAIN_HUB)
                    .flatMap(
                        prefix ->
                            Stream.of(HubPath.COLLECTION, HubPath.EXISTING_ITEM)
                                .map(shape -> Arguments.of(token, prefix, shape))));
  }

  // --- path variants: a caller without the hub role never reaches hub data (CR-001) ---

  /** Variants that still reach the hub rules: the role gate answers 403 before any controller. */
  static Stream<Arguments> routableVariants() {
    return Stream.of(
            "{prefix}/",
            "/intentManagement/v5//hub/{id}",
            "/intentManagement/v5/intent//hub/{id}",
            "/intentManagement/v5/intent/hub//{id}",
            "/intentManagement/v5/intent/hub/{id}/")
        .map(Arguments::of);
  }

  /** Variants the servlet firewall refuses before security rules run (400, empty body). */
  static Stream<Arguments> firewallRejectedVariants() {
    return Stream.of(
            "/intentManagement/v5/hub;x=1/{id}",
            "/intentManagement/v5/intent/hub;x=1/{id}",
            "/intentManagement/v5/hub/{id};x=1",
            "/intentManagement/v5/intent/hub/{id};x=1",
            "/intentManagement/v5/intent/%68ub/{id}",
            "/intentManagement/v5/intent/hub/../hub/{id}",
            "/intentManagement/v5/intent/./hub/{id}")
        .map(Arguments::of);
  }

  private static List<String> trailingSlashCollections() {
    return List.of(STRICT_HUB + "/", DOMAIN_HUB + "/");
  }

  @ParameterizedTest(name = "trailing slash, role-less/BUSOPS: {0}")
  @MethodSource("trailingSlashCollectionPaths")
  void trailingSlashCollectionIsForbiddenForCallersWithoutTheHubRole(String path) throws Exception {
    for (String token :
        List.of(
            FunctionalTestJwtSupport.token(List.of()), FunctionalTestJwtSupport.busopsToken())) {
      assertInsufficientRole(callPath(HttpMethod.GET, path, null, token));
    }
  }

  static Stream<String> trailingSlashCollectionPaths() {
    return trailingSlashCollections().stream();
  }

  @ParameterizedTest(name = "trailing slash, authorised: {0}")
  @MethodSource("trailingSlashCollectionPaths")
  void trailingSlashCollectionIsNotRoutedToAHubHandlerForAuthorisedCallers(String path)
      throws Exception {
    callPath(HttpMethod.GET, path, null, FunctionalTestJwtSupport.hubopsToken())
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.reason").value("ROUTE_NOT_FOUND"));
  }

  @ParameterizedTest(name = "routable variant, role-less/BUSOPS: {0}")
  @MethodSource("routableVariants")
  void routablePathVariantsAreForbiddenForCallersWithoutTheHubRole(String template)
      throws Exception {
    Created existing = createAs(FunctionalTestJwtSupport.devopsToken());
    for (String prefix : List.of(STRICT_HUB, DOMAIN_HUB)) {
      String path = template.replace("{prefix}", prefix).replace("{id}", existing.id());
      for (String token :
          List.of(
              FunctionalTestJwtSupport.token(List.of()), FunctionalTestJwtSupport.busopsToken())) {
        assertInsufficientRole(callPath(HttpMethod.GET, path, null, token));
      }
    }
    assertThat(isActive(existing.id())).isTrue();
  }

  @ParameterizedTest(name = "firewall-rejected variant, role-less/BUSOPS: {0}")
  @MethodSource("firewallRejectedVariants")
  void firewallRejectedPathVariantsNeverServeHubDataToCallersWithoutTheHubRole(String template)
      throws Exception {
    Created existing = createAs(FunctionalTestJwtSupport.devopsToken());
    String path = template.replace("{id}", existing.id());
    for (String token :
        List.of(
            FunctionalTestJwtSupport.token(List.of()), FunctionalTestJwtSupport.busopsToken())) {
      callPath(HttpMethod.GET, path, null, token)
          .andExpect(status().isBadRequest())
          .andExpect(
              result ->
                  assertThat(result.getResponse().getContentAsString())
                      .doesNotContain(existing.id()));
    }
  }
}

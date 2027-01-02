package com.intentplatform.intentdefinitionms.security;

import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.PROTECTED_ROUTE;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.assertGovernedUnauthorized;
import static com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert.GATEWAY_IDENTITY;
import static com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert.HEADER;
import static com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert.OTHER_IDENTITY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.intentplatform.intentdefinitionms.authorization.support.PlatformRulesFixture;
import com.intentplatform.intentdefinitionms.functional.support.GatewayProbe;
import com.intentplatform.intentdefinitionms.functional.support.ListedServiceIssuerNames;
import com.intentplatform.intentdefinitionms.functional.support.ServiceTestTokens;
import com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.MACSigner;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Recognition of a gateway call and its authentication (ID-AC-142, the code clauses; issue 1774,
 * step 3; ID MS Specification section 3.15, Authentication, Gateway call). The gateway identity is
 * configured; the group rules are those of {@link PlatformRulesFixture} in mode {@code off}, so
 * group checks are off for token calls, and a gateway call that is to be served carries the
 * ordinary group of that file, because a gateway call has the group steps in every mode (step 5;
 * with no rules file every gateway call is refused, {@code GatewayCallNoRulesFileFunctionalTest}).
 *
 * <p>A request is a gateway call when its one {@code X-Forwarded-Client-Cert} header holds exactly
 * one element with exactly one {@code URI} field whose value is the configured identity, byte for
 * byte (decision D2 of the OpenSpec change). On a route at or below {@code
 * /tmf-api/intentManagement/v5} such a call passes authentication with no token; on every other
 * route that requires a token it is {@code 401}, whatever token it carries, because its {@code
 * Authorization} header is never read. Anything else is not a gateway call and keeps the token
 * rules unchanged.
 *
 * <p>The routes below {@code /tmf-api/intentManagement/v5} are the test-only probe routes of {@link
 * GatewayProbe}; the production routes there do not exist yet. What a gateway call is allowed after
 * authentication, the group steps, is in the {@code GatewayCallGroup*FunctionalTest} classes.
 */
@SpringBootTest(properties = "intent.security.gateway.identity=" + GATEWAY_IDENTITY)
@AutoConfigureMockMvc
@Import({
  GatewayProbe.Config.class,
  SecurityConfigTest.PrivateController.class,
  ListedServiceIssuerNames.Config.class
})
class GatewayCallAuthenticationTest {

  private static final String PROBE_BODY = "{\"probe\":\"read\"}";

  @Autowired private MockMvc mockMvc;
  @Autowired private IntentSecurityProperties securityProperties;

  private ListAppender<ILoggingEvent> logAppender;

  @BeforeEach
  void captureEveryLogLine() {
    logAppender = new ListAppender<>();
    logAppender.start();
    rootLogger().addAppender(logAppender);
  }

  @AfterEach
  void stopCapture() {
    rootLogger().detachAppender(logAppender);
  }

  private static Logger rootLogger() {
    return (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
  }

  // ---- tokens, signed with the key of the running context -------------------------------------

  private String sign(Map<String, Object> claims) {
    JWSObject jws = new JWSObject(new JWSHeader(JWSAlgorithm.HS256), new Payload(claims));
    try {
      jws.sign(new MACSigner(securityProperties.jwtSecret().getBytes(StandardCharsets.UTF_8)));
    } catch (JOSEException e) {
      throw new IllegalStateException("Failed to sign the test token", e);
    }
    return jws.serialize();
  }

  /** A token the normal decoder accepts, holding busops and devops. */
  private String validNormalToken() {
    Instant now = Instant.now();
    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put("iss", securityProperties.issuer());
    claims.put("aud", securityProperties.audience());
    claims.put("sub", "normal-caller");
    claims.put("roles", List.of("busops", "devops"));
    claims.put("iat", now.getEpochSecond());
    claims.put("exp", now.plusSeconds(600).getEpochSecond());
    return sign(claims);
  }

  /** A token the service decoder accepts, for the listed service, holding busops and devops. */
  private String validServiceToken() {
    Instant now = Instant.now();
    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put("iss", ListedServiceIssuerNames.LISTED_SERVICE);
    claims.put("sub", ListedServiceIssuerNames.LISTED_SERVICE);
    claims.put("aud", ServiceTestTokens.SERVICE_AUDIENCE);
    claims.put("roles", List.of("busops", "devops"));
    claims.put("iat", now.getEpochSecond());
    claims.put("exp", now.plusSeconds(600).getEpochSecond());
    return sign(claims);
  }

  /** A bearer value that no decoder accepts: it is not a token at all. */
  private static String invalidBearerValue() {
    return "not-a-token-" + UUID.randomUUID();
  }

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) throws IOException {
    Path directory = Files.createTempDirectory("gateway-authentication-");
    directory.toFile().deleteOnExit();
    Path file = PlatformRulesFixture.writeTo(directory, "off");
    file.toFile().deleteOnExit();
    registry.add("intent.authorization.group.rules-path", file::toString);
  }

  /** The group of a gateway call that the rules file lets through its group steps. */
  private static MockHttpServletRequestBuilder withServedGroup(
      MockHttpServletRequestBuilder request) {
    return request.header("x-group-id", PlatformRulesFixture.ORDINARY_GROUP);
  }

  private static MockHttpServletRequestBuilder asGateway(MockHttpServletRequestBuilder request) {
    return withServedGroup(
        request.header(HEADER, XForwardedClientCert.oneElement(GATEWAY_IDENTITY)));
  }

  private ResultActions probeRead(UnaryOperator<MockHttpServletRequestBuilder> decorate)
      throws Exception {
    return mockMvc.perform(decorate.apply(get(GatewayProbe.READ)));
  }

  private void assertProbeServed(ResultActions result) throws Exception {
    result.andExpect(status().isOk()).andExpect(content().string(PROBE_BODY));
  }

  // ---- recognised -------------------------------------------------------------------------------

  @Test
  @DisplayName("One element whose URI is the gateway identity is a gateway call on a TMF route")
  void aRequestWithOneElementWhoseUriIsTheIdentityIsAGatewayCallOnATmfRoute() throws Exception {
    // Control: the same route without the header needs a token.
    assertGovernedUnauthorized(probeRead(r -> r));

    assertProbeServed(probeRead(GatewayCallAuthenticationTest::asGateway));
    assertProbeServed(
        probeRead(
            r ->
                withServedGroup(r.header(HEADER, XForwardedClientCert.uriOnly(GATEWAY_IDENTITY)))));
  }

  @Test
  @DisplayName("A gateway call needs no token, on a read and on a write below the TMF base path")
  void aGatewayCallNeedsNoToken() throws Exception {
    assertProbeServed(probeRead(GatewayCallAuthenticationTest::asGateway));
    mockMvc
        .perform(asGateway(post(GatewayProbe.WRITE)))
        .andExpect(status().isOk())
        .andExpect(content().string("{\"probe\":\"write\"}"));
  }

  @Test
  @DisplayName("A gateway call on an unknown route below the TMF base path passes authentication")
  void aGatewayCallOnAnUnknownTmfRoutePassesAuthenticationAndIs404() throws Exception {
    assertGovernedUnauthorized(mockMvc.perform(get("/tmf-api/intentManagement/v5/no-such-route")));

    mockMvc
        .perform(asGateway(get("/tmf-api/intentManagement/v5/no-such-route")))
        .andExpect(status().isNotFound());
    mockMvc
        .perform(asGateway(get("/tmf-api/intentManagement/v5")))
        .andExpect(status().isNotFound());
  }

  @Test
  @DisplayName("A quoted comma or semicolon does not split an element or a field")
  void aQuotedCommaDoesNotSplitAnElement() throws Exception {
    assertProbeServed(
        probeRead(
            r ->
                withServedGroup(
                    r.header(
                        HEADER, XForwardedClientCert.quotedCommaBeforeUri(GATEWAY_IDENTITY)))));
    // The gateway identity only as text inside a quoted value is no URI field.
    assertGovernedUnauthorized(
        probeRead(
            r ->
                r.header(
                    HEADER,
                    XForwardedClientCert.gatewayIdentityOnlyInsideQuotes(
                        GATEWAY_IDENTITY, OTHER_IDENTITY))));
  }

  // ---- not recognised ---------------------------------------------------------------------------

  @Test
  @DisplayName("Two elements are not a gateway call, also when one of them names the gateway")
  void twoElementsIsNotAGatewayCallEvenWhenOneNamesTheGateway() throws Exception {
    assertProbeServed(probeRead(GatewayCallAuthenticationTest::asGateway));

    for (String value :
        List.of(
            XForwardedClientCert.twoElements(GATEWAY_IDENTITY, OTHER_IDENTITY),
            XForwardedClientCert.twoElements(OTHER_IDENTITY, GATEWAY_IDENTITY),
            XForwardedClientCert.twoElements(GATEWAY_IDENTITY, GATEWAY_IDENTITY),
            XForwardedClientCert.oneElement(GATEWAY_IDENTITY) + ",")) {
      assertGovernedUnauthorized(probeRead(r -> r.header(HEADER, value)));
    }
  }

  @Test
  @DisplayName("A repeated header is not a gateway call, also when both name the gateway")
  void aRepeatedHeaderIsNotAGatewayCall() throws Exception {
    String gateway = XForwardedClientCert.oneElement(GATEWAY_IDENTITY);
    String other = XForwardedClientCert.oneElement(OTHER_IDENTITY);

    for (List<String> lines :
        List.of(
            XForwardedClientCert.repeated(gateway, gateway),
            XForwardedClientCert.repeated(gateway, other),
            XForwardedClientCert.repeated(other, gateway))) {
      assertGovernedUnauthorized(
          probeRead(r -> r.header(HEADER, lines.get(0)).header(HEADER, lines.get(1))));
    }
  }

  static Stream<Arguments> unreadableValues() {
    return Stream.of(
        Arguments.of("an unterminated quote", XForwardedClientCert.unreadable()),
        Arguments.of(
            "a quote escaped at the end",
            "Subject=\"CN=a\\\";URI=" + XForwardedClientCert.GATEWAY_IDENTITY),
        Arguments.of("no URI field", XForwardedClientCert.noUriField()),
        Arguments.of("an empty URI", XForwardedClientCert.emptyUri()),
        Arguments.of(
            "two URI fields naming the gateway",
            XForwardedClientCert.twoUriFields(GATEWAY_IDENTITY, GATEWAY_IDENTITY)),
        Arguments.of(
            "two URI fields, the second the gateway",
            XForwardedClientCert.twoUriFields(OTHER_IDENTITY, GATEWAY_IDENTITY)),
        Arguments.of(
            "a URI field in another letter case as well",
            "URI=" + GATEWAY_IDENTITY + ";uri=" + OTHER_IDENTITY),
        Arguments.of("a URI key in lower case", "uri=" + GATEWAY_IDENTITY),
        Arguments.of("a field without a value sign", "URI=" + GATEWAY_IDENTITY + ";garbage"),
        Arguments.of("an empty field", "URI=" + GATEWAY_IDENTITY + ";;Hash=ab"),
        Arguments.of("an empty value", ""),
        Arguments.of("a quoted URI value", "URI=\"" + GATEWAY_IDENTITY + "\""));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unreadableValues")
  @DisplayName("An unreadable header, or one without exactly one URI field, is not a gateway call")
  void anUnreadableHeaderIsNotAGatewayCall(String name, String value) throws Exception {
    assertGovernedUnauthorized(probeRead(r -> r.header(HEADER, value)));
  }

  static Stream<Arguments> nearlyTheIdentity() {
    String id = GATEWAY_IDENTITY;
    return Stream.of(
        Arguments.of("one character more", id + "x"),
        Arguments.of("a trailing slash", id + "/"),
        Arguments.of("one character less", id.substring(0, id.length() - 1)),
        Arguments.of("the last character changed", id.substring(0, id.length() - 1) + "X"),
        Arguments.of("in upper case", id.toUpperCase(java.util.Locale.ROOT)),
        Arguments.of("a leading space", " " + id),
        Arguments.of("a trailing space", id + " "),
        Arguments.of("another peer", OTHER_IDENTITY));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("nearlyTheIdentity")
  @DisplayName("A URI that is not exactly the gateway identity is not a gateway call")
  void aUriThatDiffersByOneCharacterIsNotAGatewayCall(String name, String uri) throws Exception {
    assertGovernedUnauthorized(
        probeRead(r -> r.header(HEADER, XForwardedClientCert.oneElement(uri))));
  }

  @Test
  @DisplayName("A header that names another peer, with no token, is 401 on every route")
  void aForgedHeaderFromAnotherPeerWithNoTokenIs401() throws Exception {
    String other = XForwardedClientCert.oneElement(OTHER_IDENTITY);

    assertGovernedUnauthorized(probeRead(r -> r.header(HEADER, other)));
    assertGovernedUnauthorized(mockMvc.perform(post(GatewayProbe.WRITE).header(HEADER, other)));
    assertGovernedUnauthorized(mockMvc.perform(get(PROTECTED_ROUTE).header(HEADER, other)));
  }

  @Test
  @DisplayName("A request that is not a gateway call keeps every token rule")
  void aRequestThatIsNotAGatewayCallKeepsEveryTokenRule() throws Exception {
    String other = XForwardedClientCert.oneElement(OTHER_IDENTITY);

    // A valid token is served, with or without a header that names another peer.
    mockMvc
        .perform(
            get(PROTECTED_ROUTE).header(HttpHeaders.AUTHORIZATION, "Bearer " + validNormalToken()))
        .andExpect(status().isOk());
    mockMvc
        .perform(
            get(PROTECTED_ROUTE)
                .header(HEADER, other)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + validServiceToken()))
        .andExpect(status().isOk());
    assertProbeServed(
        probeRead(
            r ->
                r.header(HEADER, other)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + validNormalToken())));
    // An invalid token is refused, on the TMF route, on the private API and on a probe.
    String invalid = "Bearer " + invalidBearerValue();
    assertGovernedUnauthorized(probeRead(r -> r.header(HttpHeaders.AUTHORIZATION, invalid)));
    assertGovernedUnauthorized(
        probeRead(r -> r.header(HEADER, other).header(HttpHeaders.AUTHORIZATION, invalid)));
    assertGovernedUnauthorized(
        mockMvc.perform(get(PROTECTED_ROUTE).header(HttpHeaders.AUTHORIZATION, invalid)));
    assertGovernedUnauthorized(
        mockMvc.perform(
            get("/health").header(HEADER, other).header(HttpHeaders.AUTHORIZATION, invalid)));
  }

  // ---- other routes -----------------------------------------------------------------------------

  @Test
  @DisplayName("A gateway call on the private API is 401, with no token and with a valid token")
  void aGatewayCallOnThePrivateApiIs401() throws Exception {
    // Control: the tokens are valid for the route.
    for (String token : List.of(validNormalToken(), validServiceToken())) {
      mockMvc
          .perform(get(PROTECTED_ROUTE).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
          .andExpect(status().isOk());
    }

    assertGovernedUnauthorized(mockMvc.perform(asGateway(get(PROTECTED_ROUTE))));
    for (String token : List.of(validNormalToken(), validServiceToken())) {
      for (String route :
          List.of(
              PROTECTED_ROUTE,
              "/intentManagement/v5/intentSpecification",
              "/intentManagement/v5/no-such-route",
              "/tmf-api/intentManagement/v4/intentSpecification",
              "/tmf-api/intentManagement/v50",
              "/TMF-API/intentManagement/v5/probe/read")) {
        assertGovernedUnauthorized(
            mockMvc.perform(
                asGateway(get(route)).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)));
      }
    }
  }

  static Stream<Arguments> authorizationHeaders() {
    return Stream.of(
        Arguments.of("absent", null),
        Arguments.of("a valid token", "valid"),
        Arguments.of("an invalid token", "invalid"),
        Arguments.of("another scheme", "Basic " + UUID.randomUUID()),
        Arguments.of("an empty bearer", "Bearer "));
  }

  @ParameterizedTest(name = "Authorization {0}")
  @MethodSource("authorizationHeaders")
  @DisplayName("The Authorization header of a gateway call is never read: one answer for any")
  void theAuthorizationHeaderOfAGatewayCallIsNeverRead(String name, String kind) throws Exception {
    String value =
        kind == null
            ? null
            : switch (kind) {
              case "valid" -> "Bearer " + validNormalToken();
              case "invalid" -> "Bearer " + invalidBearerValue();
              default -> kind;
            };
    UnaryOperator<MockHttpServletRequestBuilder> withAuthorization =
        r -> value == null ? r : r.header(HttpHeaders.AUTHORIZATION, value);

    // A TMF route serves it, the private API refuses it, a probe serves it.
    assertProbeServed(probeRead(r -> withAuthorization.apply(asGateway(r))));
    assertGovernedUnauthorized(
        mockMvc.perform(withAuthorization.apply(asGateway(get(PROTECTED_ROUTE)))));
    mockMvc.perform(withAuthorization.apply(asGateway(get("/health")))).andExpect(status().isOk());
  }

  @Test
  @DisplayName("Two Authorization headers on a gateway call are not read either")
  void twoAuthorizationHeadersOnAGatewayCallAreNotRead() throws Exception {
    // Control: on a token call the headers are read, so an invalid first one is refused.
    assertGovernedUnauthorized(
        probeRead(
            r ->
                r.header(HttpHeaders.AUTHORIZATION, "Bearer " + invalidBearerValue())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + validNormalToken())));

    assertProbeServed(
        probeRead(
            r ->
                asGateway(r)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + invalidBearerValue())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + validNormalToken())));
  }

  @Test
  @DisplayName("The log names that an Authorization header was present, never its value")
  void theLogNamesThatAnAuthorizationHeaderWasPresentNotItsValue() throws Exception {
    String token = validNormalToken();
    String invalid = invalidBearerValue();

    assertProbeServed(
        probeRead(r -> asGateway(r).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)));
    assertGovernedUnauthorized(
        mockMvc.perform(
            asGateway(get(PROTECTED_ROUTE))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + invalid)));

    List<ILoggingEvent> presence =
        logAppender.list.stream()
            .filter(event -> event.getLoggerName().endsWith("GatewayCallFilter"))
            .filter(event -> event.getFormattedMessage().contains("Authorization header"))
            .toList();
    assertThat(presence).hasSize(2);
    assertThat(presence)
        .allSatisfy(
            event -> assertThat(event.getFormattedMessage()).contains("present", "not read"));
    assertThat(logAppender.list)
        .allSatisfy(
            event -> {
              assertThat(everythingLogged(event)).doesNotContain(token, invalid);
              assertThat(everythingLogged(event)).doesNotContain(token.split("\\.")[1]);
            });
  }

  @Test
  @DisplayName("A gateway call with no Authorization header logs no presence line")
  void aGatewayCallWithoutAnAuthorizationHeaderLogsNoPresenceLine() throws Exception {
    assertProbeServed(probeRead(GatewayCallAuthenticationTest::asGateway));

    assertThat(logAppender.list)
        .noneMatch(event -> event.getFormattedMessage().contains("Authorization header"));
  }

  /** The message, its arguments, the key-value pairs, the MDC and every throwable message. */
  private static String everythingLogged(ILoggingEvent event) {
    StringBuilder text = new StringBuilder(String.valueOf(event.getFormattedMessage()));
    if (event.getArgumentArray() != null) {
      for (Object argument : event.getArgumentArray()) {
        text.append(' ').append(argument);
      }
    }
    if (event.getKeyValuePairs() != null) {
      event.getKeyValuePairs().forEach(pair -> text.append(' ').append(pair.value));
    }
    text.append(' ').append(event.getMDCPropertyMap());
    for (IThrowableProxy proxy = event.getThrowableProxy();
        proxy != null;
        proxy = proxy.getCause()) {
      text.append(' ').append(proxy.getMessage());
    }
    return text.toString();
  }
}

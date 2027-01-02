package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.authorization.GroupRulesLoader;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditService;
import com.intentplatform.intentdefinitionms.security.GroupAuthorityReplacer;
import com.intentplatform.intentdefinitionms.security.GroupContextFilter;
import com.intentplatform.intentdefinitionms.security.GroupRoleResolver;
import com.intentplatform.intentdefinitionms.security.SecurityErrorResponseWriter;
import com.intentplatform.intentdefinitionms.web.CorrelationIdFilter;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * The group id lower-casing is ASCII only, in the group-context filter itself (OpenSpec change
 * {@code id-ms-group-authorization-phase-2-observe}, task 2.20, answer 12 and option A, and task
 * 3.13: {@code GroupIdSyntax} is the one definition the filter, the lookup, the audit record and
 * the rules loader share; capability {@code id-ms-group-context-filter}, scenario "A non-ASCII
 * look-alike"; capability {@code id-ms-group-audit}, scenario "A non-ASCII look-alike"; ID MS
 * specification 3.15 "Header contract", row "Syntax").
 *
 * <p>An HTTP client library cannot send the Kelvin sign (U+212A), and over a socket the container
 * hands the filter something other than the character (see {@link
 * GroupNonAsciiWireEnforceFunctionalTest}). So the filter is handed the header value as a Java
 * string, the way a servlet container that decodes a header as UTF-8 would, and everything behind
 * it is real: the policy loaded from an {@code ascii-lookup-*} rules file (the entry {@code gk1}
 * exists, and {@code String.toLowerCase} folds the Kelvin sign into {@code k}), the role resolver,
 * the response writer and the audit service with the test database.
 *
 * <p>Under {@code enforce} a header with a non-ASCII character is {@code 400
 * GROUP_HEADER_MALFORMED} before any lookup, with one failure record whose {@code group_id} is
 * null; under {@code observe} the request goes on and one record carries {@code OBSERVE_DENY} with
 * that reason; under {@code off} the header is ignored and no group record is written. The raw
 * value is in no response, no log line and no row. An ASCII upper-case value is still accepted and
 * is served as the lower-case entry.
 *
 * <p>Every non-ASCII character in this file is a unicode escape.
 */
class GroupAsciiLowerCaseFilterFunctionalTest extends GroupFunctionalTestBase {

  private static final String CALLER = "ascii-lowercase-filter-caller";
  private static final String KELVIN = "\u212A";

  @Autowired private GroupRoleResolver roleResolver;
  @Autowired private GroupAuthorityReplacer authorityReplacer;
  @Autowired private SecurityErrorResponseWriter responseWriter;
  @Autowired private IdMsAuditService auditService;
  @Autowired private JdbcTemplate jdbc;

  @AfterEach
  void clearTheRequestState() {
    SecurityContextHolder.clearContext();
    MDC.remove(CorrelationIdFilter.MDC_KEY);
  }

  /** What one call of the filter did. */
  private record Outcome(
      String correlationId, MockHttpServletResponse response, boolean requestWentOn) {}

  private GroupContextFilter filterFor(Fixture fixture) {
    GroupPolicy policy = GroupRulesLoader.load(fixture.bytes());
    return new GroupContextFilter(
        policy, policy::resolve, roleResolver, authorityReplacer, responseWriter, auditService);
  }

  /** One authenticated {@code busops} {@code GET} of the list route with one group header line. */
  private Outcome call(GroupContextFilter filter, String groupHeader) throws Exception {
    String correlationId = "gt-" + UUID.randomUUID();
    MockHttpServletRequest request = new MockHttpServletRequest("GET", SPEC_BASE);
    request.setRequestURI(SPEC_BASE);
    request.addHeader(GROUP_HEADER, groupHeader);
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();

    Jwt jwt =
        Jwt.withTokenValue("token")
            .header("alg", "none")
            .subject(CALLER)
            .claim("roles", List.of("busops"))
            .issuedAt(Instant.now())
            .expiresAt(Instant.now().plusSeconds(60))
            .build();
    SecurityContext context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new JwtAuthenticationToken(
            jwt, List.of(new SimpleGrantedAuthority("ROLE_BUSOPS")), CALLER));
    SecurityContextHolder.setContext(context);
    MDC.put(CorrelationIdFilter.MDC_KEY, correlationId);

    filter.doFilter(request, response, chain);

    return new Outcome(correlationId, response, chain.getRequest() != null);
  }

  /** The raw value is in no response header, no body, no log line and no column of a row. */
  private void assertRawValueNowhere(Outcome outcome, String rawValue) throws Exception {
    assertThat(outcome.response().getContentAsString())
        .as("response body")
        .doesNotContain(rawValue);
    assertThat(
            outcome.response().getHeaderNames().stream()
                .map(name -> name + "=" + outcome.response().getHeaders(name))
                .toList()
                .toString())
        .as("response headers")
        .doesNotContain(rawValue);
    assertThat(String.join("\n", logs.lines())).as("log lines").doesNotContain(rawValue);
    assertThat(
            jdbc.queryForList(
                    "select * from id_ms_audit where correlation_id = ?", outcome.correlationId())
                .toString())
        .as("audit rows of the request")
        .doesNotContain(rawValue);
  }

  private IdMsAuditRecord onlyRow(Outcome outcome) {
    List<IdMsAuditRecord> rows = rowsFor(outcome.correlationId());
    assertThat(rows).as("audit rows of the request").hasSize(1);
    return rows.get(0);
  }

  // ---- the values: those the decision names and any other non-ASCII character ------------------

  /** The Kelvin sign cases fold into ASCII under {@code toLowerCase}; the others are named too. */
  static Stream<Arguments> nonAsciiValues() {
    return Stream.of(
        Arguments.of("the Kelvin sign inside the id of an entry", "g" + KELVIN + "1"),
        Arguments.of("the Kelvin sign first", KELVIN + "ab"),
        Arguments.of("the Kelvin sign last", "ab" + KELVIN),
        Arguments.of("the Kelvin sign with upper-case ASCII around it", "G" + KELVIN + "1-A"),
        Arguments.of("the Turkish dotted capital I", "\u0130ab"),
        Arguments.of("a fullwidth capital A", "g\uFF21"),
        Arguments.of("u with a diaeresis", "gr\u00FCp"),
        Arguments.of("a katakana word", "\u30B0\u30EB\u30FC\u30D7"),
        Arguments.of("a supplementary character", "g\uD83D\uDE00"));
  }

  // ---- enforce ---------------------------------------------------------------------------------

  @ParameterizedTest(name = "{0}")
  @MethodSource("nonAsciiValues")
  @DisplayName("Enforce: a header holding a non-ASCII character is 400 GROUP_HEADER_MALFORMED")
  void enforceRefusesANonAsciiHeader(String name, String value) throws Exception {
    Outcome outcome = call(filterFor(Fixture.ASCII_LOOKUP_ENFORCE), value);

    MockHttpServletResponse response = outcome.response();
    assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(400);
    assertThat(outcome.requestWentOn()).as("the request must not go on").isFalse();
    assertThat(response.getContentAsString())
        .contains("\"code\":\"BAD_REQUEST\"")
        .contains("\"reason\":\"GROUP_HEADER_MALFORMED\"");
    assertThat(response.getContentType()).startsWith("application/json");
    assertThat(response.getHeader("Content-Language")).isEqualTo("en-AU");
    assertThat(response.getHeader("X-Platform-Extension")).isEqualTo("true");
    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    IdMsAuditRecord row = onlyRow(outcome);
    check(row)
        .result("FAILURE")
        .decision("DENY")
        .reason("GROUP_HEADER_MALFORMED")
        .group(null)
        .tokenRoles("busops")
        .policyVersion(Fixture.ASCII_LOOKUP_ENFORCE.sha256())
        .caller(CALLER);
    assertThat(row.getGrantSource()).as("no lookup, so no grant source").isNull();
    assertThat(row.getDerivedRoles()).as("no lookup, so no derived roles").isNull();
    assertRawValueNowhere(outcome, value);
  }

  @Test
  @DisplayName("Enforce: the Kelvin sign is not served as gk1, which is served as ASCII")
  void enforceDoesNotServeTheKelvinSignAsTheEntryItFoldsTo() throws Exception {
    GroupContextFilter filter = filterFor(Fixture.ASCII_LOOKUP_ENFORCE);

    // The control: the entry exists, and its ASCII spellings (any case) are served as that group.
    for (String ascii : List.of("gk1", "GK1", "gK1")) {
      Outcome served = call(filter, ascii);

      assertThat(served.response().getStatus()).as(ascii).isEqualTo(200);
      assertThat(served.requestWentOn()).as(ascii).isTrue();
      IdMsAuditRecord row = onlyRow(served);
      check(row).decision("ALLOW").grantSource("group").derivedRoles("busops").tokenRoles("busops");
      assertThat(row.getGroupId()).isEqualToIgnoringCase("gk1");
    }

    // The look-alike would fold into that entry: it is refused before the lookup, and is not
    // served.
    Outcome refused = call(filter, "g" + KELVIN + "1");

    assertThat(refused.requestWentOn()).as("served as gk1").isFalse();
    assertThat(refused.response().getStatus()).isEqualTo(400);
  }

  @Test
  @DisplayName("Enforce: an ASCII upper-case header is accepted and served as the lower-case entry")
  void enforceAcceptsAnAsciiUpperCaseHeader() throws Exception {
    Outcome outcome = call(filterFor(Fixture.ASCII_LOOKUP_ENFORCE), "G1");

    assertThat(outcome.response().getStatus()).isEqualTo(200);
    assertThat(outcome.requestWentOn()).isTrue();
    IdMsAuditRecord row = onlyRow(outcome);
    // Served as the entry g1: its roles are the derived roles and the grant source is the group.
    check(row)
        .decision("ALLOW")
        .grantSource("group")
        .derivedRoles("busops")
        .tokenRoles("busops")
        .policyVersion(Fixture.ASCII_LOOKUP_ENFORCE.sha256())
        .caller(CALLER);
    // The group id is stored: an upper-case ASCII value is a valid id. Whether the stored text is
    // the value as received (ADR-021 14.1, design "recorded as received") or its lower-case form
    // (the wording of task 2.20) is a human decision recorded in the report; both are group g1.
    assertThat(row.getGroupId()).isEqualToIgnoringCase("g1");
  }

  // ---- observe ---------------------------------------------------------------------------------

  @ParameterizedTest(name = "{0}")
  @MethodSource("nonAsciiValues")
  @DisplayName(
      "Observe: a non-ASCII header goes on as before and is recorded as would-be malformed")
  void observeRecordsANonAsciiHeaderAsWouldBeMalformed(String name, String value) throws Exception {
    Outcome outcome = call(filterFor(Fixture.ASCII_LOOKUP_OBSERVE), value);

    assertThat(outcome.requestWentOn()).as("observe never ends the request").isTrue();
    assertThat(outcome.response().getStatus()).isEqualTo(200);
    assertThat(outcome.response().getContentAsString()).isEmpty();
    IdMsAuditRecord row = onlyRow(outcome);
    check(row)
        .decision("OBSERVE_DENY")
        .reason("GROUP_HEADER_MALFORMED")
        .group(null)
        .tokenRoles("busops")
        .policyVersion(Fixture.ASCII_LOOKUP_OBSERVE.sha256())
        .caller(CALLER);
    assertThat(row.getGrantSource()).as("no lookup, so no grant source").isNull();
    assertThat(row.getDerivedRoles()).as("no lookup, so no derived roles").isNull();
    assertRawValueNowhere(outcome, value);
  }

  @Test
  @DisplayName("Observe: the Kelvin sign is not recorded as an allowed request of gk1")
  void observeDoesNotRecordTheKelvinSignAsTheEntryItFoldsTo() throws Exception {
    GroupContextFilter filter = filterFor(Fixture.ASCII_LOOKUP_OBSERVE);

    Outcome control = call(filter, "gk1");
    check(onlyRow(control)).decision("OBSERVE_ALLOW").grantSource("group").group("gk1");

    Outcome outcome = call(filter, "g" + KELVIN + "1");

    assertThat(onlyRow(outcome).getDecision()).isEqualTo("OBSERVE_DENY");
  }

  @Test
  @DisplayName("Observe: an ASCII upper-case header would be allowed, as the lower-case entry")
  void observeWouldAllowAnAsciiUpperCaseHeader() throws Exception {
    Outcome outcome = call(filterFor(Fixture.ASCII_LOOKUP_OBSERVE), "G1");

    assertThat(outcome.requestWentOn()).isTrue();
    IdMsAuditRecord row = onlyRow(outcome);
    check(row).decision("OBSERVE_ALLOW").grantSource("group").derivedRoles("busops");
    assertThat(row.getGroupId()).isEqualToIgnoringCase("g1");
  }

  // ---- off -------------------------------------------------------------------------------------

  @ParameterizedTest(name = "{0}")
  @MethodSource("nonAsciiValues")
  @DisplayName("Off: a non-ASCII header is ignored and writes no group record")
  void offIgnoresANonAsciiHeader(String name, String value) throws Exception {
    Outcome outcome = call(filterFor(Fixture.ASCII_LOOKUP_OFF), value);

    assertThat(outcome.requestWentOn()).isTrue();
    assertThat(outcome.response().getStatus()).isEqualTo(200);
    assertThat(rowsFor(outcome.correlationId())).as("off writes no group record").isEmpty();
    assertRawValueNowhere(outcome, value);
  }

  @Test
  @DisplayName("Off: an ASCII upper-case header is ignored as well")
  void offIgnoresAnAsciiUpperCaseHeader() throws Exception {
    Outcome outcome = call(filterFor(Fixture.ASCII_LOOKUP_OFF), "G1");

    assertThat(outcome.requestWentOn()).isTrue();
    assertThat(rowsFor(outcome.correlationId())).isEmpty();
  }
}

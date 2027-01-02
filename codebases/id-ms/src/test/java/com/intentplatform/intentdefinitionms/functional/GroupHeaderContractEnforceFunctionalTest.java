package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

/**
 * The header contract and the failure responses under {@code enforce} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.2; capability {@code
 * id-ms-group-context-filter}, requirements "The header contract and the routes outside the check"
 * and "Group failures use the security error response"; ID-AC-020, ID-AC-034; ADR-021 10.1, 11.5,
 * 11.6). The application runs with the {@code roles-enforce} rules.
 *
 * <p>Each failure asserts the status, the code, the reason, the body, the common headers, the
 * correlation identifier, and the one audit failure record; none is an unplanned {@code 500} or the
 * container's error page, and the group id is never echoed. The cases that are accepted are the
 * positive half of each boundary. H2 in PostgreSQL mode: the audit rows are read from the test
 * database.
 */
class GroupHeaderContractEnforceFunctionalTest extends GroupEnforceFunctionalTestBase {

  private static final String CALLER = "header-contract-caller";

  // Reference values for the not-echoed check: a malformed one, and a repeated pair. Each holds
  // letters beyond f, so that no fixed word of an answer and no hex correlation id contains it.
  private static final String MALFORMED_REFERENCE = "reference marker!";
  private static final String REPEATED_REFERENCE_ONE = "reference-marker-one";
  private static final String REPEATED_REFERENCE_TWO = "reference-marker-two";

  private String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  private String devops() {
    return GroupTestTokens.withRoles(List.of("devops"), CALLER);
  }

  // ---- the syntax boundaries -------------------------------------------------------------------

  static Stream<String> acceptedValues() {
    return Stream.of(
        "g1", // two characters, the lowest accepted length, and an entry
        "ab", // two characters, no entry: the unconfigured default (coarse-only) applies
        "G1", // an upper-case letter is lower-cased before the check
        "A" + "B".repeat(127), // 128 characters, upper case
        "a" + "b".repeat(127), // 128 characters
        "a.b_c-d");
  }

  @ParameterizedTest(name = "accepted [{0}]")
  @MethodSource("acceptedValues")
  @DisplayName("Header: a value of 2 to 128 characters in the syntax is accepted")
  void aValueInTheSyntaxIsAccepted(String value) {
    Reply reply = list(Request.with(busops()).group(value));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertGroupIdNotEchoed(reply);
  }

  static Stream<Arguments> malformedValues() {
    return Stream.of(
        Arguments.of("one character", "a"),
        Arguments.of("129 characters", "a" + "b".repeat(128)),
        Arguments.of("a leading dot", ".ab"),
        Arguments.of("a leading hyphen", "-ab"),
        Arguments.of("a leading underscore", "_ab"),
        Arguments.of("a space inside", "g 1"),
        Arguments.of("a comma inside", "g1,g2"),
        Arguments.of("a slash inside", "g/1"),
        Arguments.of("an at sign inside", "g@1"),
        Arguments.of("a semicolon inside", "g1;g2"));
  }

  @ParameterizedTest(name = "{0} [{1}]")
  @MethodSource("malformedValues")
  @DisplayName("Header: a value outside the syntax is 400 GROUP_HEADER_MALFORMED with one record")
  void aValueOutsideTheSyntaxIsMalformed(String name, String value) {
    Reply reply = list(Request.with(busops()).group(value));

    assertSecurityErrorResponse(reply, 400, "BAD_REQUEST", "GROUP_HEADER_MALFORMED");
    assertRefusalSaysNothingOfTheValue(reply, MALFORMED_REFERENCE);
    check(onlyRowFor(reply))
        .result("FAILURE")
        .decision("DENY")
        .reason("GROUP_HEADER_MALFORMED")
        .group(null)
        .tokenRoles("busops")
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
  }

  @ParameterizedTest(name = "repeated [{0}] and [{1}]")
  @MethodSource("repeatedValues")
  @DisplayName("Header: a repeated header is 400 GROUP_HEADER_MALFORMED, whatever the values")
  void aRepeatedHeaderIsMalformed(String first, String second) {
    Reply reply = list(Request.with(busops()).group(first, second));

    assertSecurityErrorResponse(reply, 400, "BAD_REQUEST", "GROUP_HEADER_MALFORMED");
    assertRefusalSaysNothingOfTheValue(reply, REPEATED_REFERENCE_ONE, REPEATED_REFERENCE_TWO);
    check(onlyRowFor(reply))
        .result("FAILURE")
        .decision("DENY")
        .reason("GROUP_HEADER_MALFORMED")
        .group(null)
        .policyVersion(FIXTURE.sha256());
  }

  static Stream<Arguments> repeatedValues() {
    return Stream.of(
        Arguments.of("g1", "g1"), // the same value twice is still a repeated header
        Arguments.of("g1", "g2"),
        Arguments.of("echo-marker-one", "echo-marker-two"));
  }

  @Test
  @DisplayName("Header: the header name is case-insensitive")
  void theHeaderNameIsCaseInsensitive() {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(busops());
    headers.add("X-Group-ID", "g1");
    headers.add("X-Correlation-Id", "gt-case-insensitive-name");

    var response =
        restTemplate.exchange(
            url(SPEC_BASE + "?offset=0&limit=20"),
            HttpMethod.GET,
            new HttpEntity<>(headers),
            String.class);

    assertThat(response.getStatusCode().value()).isEqualTo(200);
    check(onlyRowFor(new Reply(response, "gt-case-insensitive-name")))
        .group("g1")
        .decision("ALLOW");
  }

  // ---- a request with no header on any protected route -----------------------------------------

  static Stream<Arguments> protectedRoutes() {
    String base = SPEC_BASE;
    String body = "{\"specKey\": \"no-header-probe\", \"name\": \"Probe\"}";
    return Stream.of(
        Arguments.of("list", HttpMethod.GET, base + "?offset=0&limit=20", null),
        Arguments.of("retrieve by id", HttpMethod.GET, base + "/no-such-id", null),
        Arguments.of("retrieve by draft id", HttpMethod.GET, base + "/draft/no-such-draft", null),
        Arguments.of("create", HttpMethod.POST, base, body),
        Arguments.of("replace draft", HttpMethod.PUT, base + "/draft/no-such-draft", body),
        Arguments.of("patch draft", HttpMethod.PATCH, base + "/draft/no-such-draft", body),
        Arguments.of("delete draft", HttpMethod.DELETE, base + "/draft/no-such-draft", null),
        Arguments.of("retire", HttpMethod.DELETE, base + "/no-such-id", null),
        Arguments.of("hub retrieve", HttpMethod.GET, base + "/hub/no-such-sub", null),
        Arguments.of("hub delete", HttpMethod.DELETE, base + "/hub/no-such-sub", null),
        Arguments.of("an unknown route", HttpMethod.GET, "/intentManagement/v5/unknown", null));
  }

  @ParameterizedTest(name = "no header on {0}")
  @MethodSource("protectedRoutes")
  @DisplayName("Header: no x-group-id on a protected route is 403 GROUP_CONTEXT_REQUIRED")
  void noHeaderOnAProtectedRouteIsForbidden(
      String name, HttpMethod method, String path, String body) {
    Request request = Request.with(devops());
    if (body != null) {
      request.body(body);
    }

    Reply reply = send(method, path, request);

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_CONTEXT_REQUIRED");
    check(onlyRowFor(reply))
        .result("FAILURE")
        .decision("DENY")
        .reason("GROUP_CONTEXT_REQUIRED")
        .group(null)
        .tokenRoles("devops")
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
  }

  @Test
  @DisplayName("Header: a request that carries the header on the same routes is not that refusal")
  void aRequestWithTheHeaderIsNotRefusedForItsAbsence() {
    // The negative half of the table above: the same caller, the same list route, with the header.
    Reply reply = list(Request.with(devops()).group("g2"));

    assertThat(reply.status()).isEqualTo(200);
    assertThat(reply.body()).doesNotContain("GROUP_CONTEXT_REQUIRED");
  }

  // ---- a token that claims a role outside the entry --------------------------------------------

  static Stream<List<String>> overClaimingTokens() {
    return Stream.of(
        List.of("busops", "devops"), // the entry holds busops only
        List.of("devops"), // the claim is wholly outside the entry
        List.of("busops", "hubops"));
  }

  @ParameterizedTest(name = "g1 claims {0}")
  @MethodSource("overClaimingTokens")
  @DisplayName("Header: a token role outside the entry is 403 GROUP_ROLE_MISMATCH with both sets")
  void aTokenRoleOutsideTheEntryIsAMismatch(List<String> claim) {
    Reply reply = list(Request.with(GroupTestTokens.withRoles(claim, CALLER)).group("g1"));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_ROLE_MISMATCH");
    check(onlyRowFor(reply))
        .result("FAILURE")
        .decision("DENY")
        .reason("GROUP_ROLE_MISMATCH")
        .group("g1")
        .tokenRoles(claim.toArray(String[]::new))
        .derivedRoles("busops")
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
  }

  @Test
  @DisplayName("Header: a token whose roles lie within the entry is not a mismatch")
  void aTokenWithinTheEntryIsNotAMismatch() {
    Reply reply = list(Request.with(busops()).group("g1"));

    assertThat(reply.status()).isEqualTo(200);
    assertThat(reply.body()).doesNotContain("GROUP_ROLE_MISMATCH");
  }

  // ---- the routes outside the check ------------------------------------------------------------

  @ParameterizedTest(name = "{0} with a token and no header")
  @ValueSource(strings = {"/health", "/ready"})
  @DisplayName("Header: the probes need no header, with or without a token, and write no record")
  void theProbesNeedNoHeader(String probe) {
    Reply withToken = get(probe, Request.with(busops()));
    Reply withoutToken = get(probe, Request.with(null));

    assertThat(withToken.status()).isEqualTo(200);
    assertThat(withoutToken.status()).isEqualTo(200);
    assertThat(rowsFor(withToken.correlationId())).isEmpty();
    assertThat(rowsFor(withoutToken.correlationId())).isEmpty();
  }

  // ---- no valid token stays 401, whatever the header -------------------------------------------

  static Stream<List<String>> headersOnAnUnauthenticatedRequest() {
    return Stream.of(
        List.of(), // none
        List.of("g1"), // a valid one
        List.of("not valid!"), // a malformed one
        List.of("g1", "g2")); // a repeated one
  }

  @ParameterizedTest(name = "no token, {0} header line(s)")
  @MethodSource("headersOnAnUnauthenticatedRequest")
  @DisplayName("Header: a protected request with no token is 401 from the entry point")
  void aRequestWithNoTokenIsUnauthorised(List<String> headerLines) {
    Reply reply = list(Request.with(null).group(headerLines.toArray(String[]::new)));

    assertThat(reply.status()).isEqualTo(401);
    assertThat(json(reply).path("reason").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
    assertThat(reply.header("WWW-Authenticate")).isEqualTo("Bearer");
  }

  // ---- the header is never echoed --------------------------------------------------------------

  @Test
  @DisplayName("Header: a value the correlation id happens to hold is not mistaken for an echo")
  void aValueTheCorrelationIdHoldsIsNotAnEcho() {
    String value = "-ab";

    Reply reply = list(Request.with(busops()).group(value).correlation("gt-7c1d-ab12"));

    assertSecurityErrorResponse(reply, 400, "BAD_REQUEST", "GROUP_HEADER_MALFORMED");
    // The precondition: searching the answer for the value would find it, in the correlation id.
    assertThat(reply.header("X-Correlation-Id")).contains(value);
    assertRefusalSaysNothingOfTheValue(reply, MALFORMED_REFERENCE);
  }

  /**
   * Nothing of a refused group id is in the answer: the body and the headers are those of the same
   * refusal for a reference value that no fixed word of an answer holds, the correlation id (tied
   * to the request by the response assertion) and the date, which differ by request, left out.
   * Searching the answer for the value cannot show this: a one-character value is a letter of every
   * error body, and a value such as {@code -ab} is in a random correlation id now and then.
   */
  private void assertRefusalSaysNothingOfTheValue(Reply reply, String... referenceValues) {
    Reply reference = list(Request.with(busops()).group(referenceValues));

    assertSecurityErrorResponse(reference, 400, "BAD_REQUEST", "GROUP_HEADER_MALFORMED");
    // The reference values are markers, so searching for them is safe, and the reference says
    // nothing.
    assertGroupIdNotEchoed(reference, referenceValues);
    assertGroupIdNotEchoed(reply);
    assertThat(reply.body()).isEqualTo(reference.body());
    assertThat(headersWithoutThoseThatDifferByRequest(reply))
        .isEqualTo(headersWithoutThoseThatDifferByRequest(reference));
  }

  private static Map<String, List<String>> headersWithoutThoseThatDifferByRequest(Reply reply) {
    Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    reply.response().getHeaders().forEach(headers::put);
    headers.remove("X-Correlation-Id");
    headers.remove("Date");
    return headers;
  }

  @Test
  @DisplayName("Header: a well-formed value for an unconfigured group is not echoed either")
  void aWellFormedValueIsNotEchoed() {
    String value = "echo-probe-group";

    Reply reply = list(Request.with(busops()).group(value));

    assertThat(reply.status()).isEqualTo(200);
    assertGroupIdNotEchoed(reply, value);
  }
}

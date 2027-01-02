package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FixtureHostnameResolution;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.CallbackUrlValidator;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.convention.TestBean;

/**
 * ID-AC-020 / SEC-18 mandatory {@code sub}: a token without a usable {@code sub} (a string with at
 * least one character outside the Unicode {@code White_Space} property) is invalid at token
 * validation. The decoder rejects it on every route, including {@code /health}, {@code /ready} and
 * {@code /error}, which need no token (a request without a token stays open). The {@code 401} comes
 * before the role check and route-level body parsing and validation, after the request-size check
 * ({@code 413}).
 */
class RouteWideSubjectFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final String HUB_BASE = SPEC_BASE + "/hub";

  /** Stands for a {@code sub} claim that is not present in the token at all. */
  private static final Object ABSENT = new Object();

  @Autowired private IdMsAuditRepository auditRepository;

  @TestBean(methodName = FixtureHostnameResolution.FACTORY_METHOD)
  private CallbackUrlValidator.HostnameResolver hostnameResolver;

  static Stream<Arguments> unusableSubjects() {
    return Stream.of(
        Arguments.of("absent", ABSENT),
        Arguments.of("null", null),
        Arguments.of("empty", ""),
        Arguments.of("ascii space", " "),
        Arguments.of("tab", "\t"),
        Arguments.of("no-break space U+00A0", " "),
        Arguments.of("em space U+2003", " "),
        Arguments.of("ideographic space U+3000", "　"),
        Arguments.of("next line U+0085", "\u0085"),
        Arguments.of("boolean", true),
        Arguments.of("array", List.of("a")),
        Arguments.of("object", Map.of("a", "b")),
        Arguments.of("integer", 42),
        Arguments.of("decimal", 1.5),
        Arguments.of("negative integer", -7),
        Arguments.of("very large integer", new BigInteger("123456789012345678901234567890")),
        Arguments.of("decimal one point zero", 1.0),
        Arguments.of("zero width space U+200B", "\u200B"),
        Arguments.of("byte order mark U+FEFF", "\uFEFF"),
        Arguments.of("word joiner U+2060", "\u2060"),
        Arguments.of("soft hyphen U+00AD", "\u00AD"),
        Arguments.of("bidi override U+202E", "\u202E"),
        Arguments.of("tag character U+E0001", new String(Character.toChars(0xE0001))),
        Arguments.of("NUL U+0000", "\u0000"),
        Arguments.of("White_Space and Cf mix", " \u200B\u2003\uFEFF\t"));
  }

  // Open question: a number must reach the check as a number, not as text. The helper writes the
  // raw JSON value, so the token payload holds the literals below.
  @Test
  void numericSubShapesAreWrittenAsRawJsonNumbersInTheToken() {
    assertThat(rawPayload(FunctionalTestJwtSupport.tokenWithRawSubject(List.of("busops"), 1.0)))
        .contains("\"sub\":1.0");
    assertThat(
            rawPayload(
                FunctionalTestJwtSupport.tokenWithRawSubject(
                    List.of("busops"), new BigInteger("123456789012345678901234567890"))))
        .contains("\"sub\":123456789012345678901234567890");
    assertThat(rawPayload(FunctionalTestJwtSupport.tokenWithRawSubject(List.of("busops"), 42)))
        .contains("\"sub\":42");
  }

  private static String rawPayload(String jwt) {
    return new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8);
  }

  static Stream<Arguments> usableSubjects() {
    return Stream.of(
        Arguments.of("ZWJ inside a name", "ana\u200Dmaria"),
        Arguments.of("ZWNJ inside a name", "mah\u200Cmoud"),
        Arguments.of("non-Latin name", "山田太郎"),
        Arguments.of("email", "route.wide@example.test"),
        Arguments.of("URN", "urn:example:subject:route-wide-7"),
        Arguments.of("UUID", "3f2b8c1e-9d4a-4e6b-8a57-1c0d2e9f4b36"));
  }

  // Positive: a sub with at least one other character is stored and compared exactly.
  @ParameterizedTest(name = "[{index}] {0}")
  @MethodSource("usableSubjects")
  void hubCreateWithUsableSubIsStoredAndComparedExactly(String shape, String subject) {
    String owner = FunctionalTestJwtSupport.token(List.of("hubops"), subject);
    String other = FunctionalTestJwtSupport.token(List.of("hubops"), subject + "x");
    String differentOnlyByInvisible =
        FunctionalTestJwtSupport.token(List.of("hubops"), subject + "\u200B");
    ResponseEntity<String> created =
        restTemplate.exchange(
            url(HUB_BASE),
            HttpMethod.POST,
            withAuth(
                owner,
                "{\"callback\": \"https://ime.example.com/listener/route-wide-usable\","
                    + " \"query\": \"\"}"),
            String.class);
    assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(201);
    String id = readTree(created.getBody()).path("id").asText();
    try {
      assertThat(get(owner, id).getStatusCode().value()).isEqualTo(200);
      assertThat(get(other, id).getStatusCode().value()).isEqualTo(404);
      assertThat(get(differentOnlyByInvisible, id).getStatusCode().value()).isEqualTo(404);
    } finally {
      restTemplate.exchange(
          url(HUB_BASE + "/" + id),
          HttpMethod.DELETE,
          withAuthAndIfMatch(
              FunctionalTestJwtSupport.devopsToken(), created.getHeaders().getETag()),
          String.class);
    }
  }

  private ResponseEntity<String> get(String token, String id) {
    return restTemplate.exchange(
        url(HUB_BASE + "/" + id), HttpMethod.GET, withAuth(token), String.class);
  }

  @ParameterizedTest(name = "[{index}] {0}")
  @MethodSource("unusableSubjects")
  void protectedGetWithUnusableSubIs401AuthenticationRequired(String shape, Object rawSubject) {
    long failuresBefore = unauthenticatedFailureRowCount();

    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE),
            HttpMethod.GET,
            withAuth(token(List.of("busops"), rawSubject)),
            String.class);

    assertUnauthenticated(response);
    assertThat(unauthenticatedFailureRowCount())
        .as("a request answered 401 writes no audit row (ID-AC-063)")
        .isEqualTo(failuresBefore);
  }

  @ParameterizedTest(name = "[{index}] {0}")
  @MethodSource("unusableSubjects")
  void hubCreateWithUnusableSubIs401AuthenticationRequired(String shape, Object rawSubject) {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(HUB_BASE),
            HttpMethod.POST,
            withAuth(
                token(List.of("hubops"), rawSubject),
                "{\"callback\": \"https://ime.example.com/listener/route-wide-sub\","
                    + " \"query\": \"\"}"),
            String.class);

    assertUnauthenticated(response);
  }

  // Order: the sub check (401, at token validation) comes before role (403).
  @Test
  void unusableSubWithoutTheRequiredRoleIs401NotForbidden() {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE),
            HttpMethod.GET,
            withAuth(FunctionalTestJwtSupport.tokenWithoutSubject(List.of("readonly"))),
            String.class);

    assertUnauthenticated(response);
  }

  // Order: the sub check comes before body handling (400), malformed JSON included.
  @ParameterizedTest(name = "[{index}] {0}")
  @MethodSource("invalidHubBodies")
  void unusableSubWithAnInvalidHubBodyIs401Not400(String description, String body) {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(HUB_BASE),
            HttpMethod.POST,
            withAuth(FunctionalTestJwtSupport.tokenWithoutSubject(List.of("hubops")), body),
            String.class);

    assertUnauthenticated(response);
  }

  static Stream<Arguments> invalidHubBodies() {
    return Stream.of(
        Arguments.of("malformed JSON", "{\"callback\": "),
        Arguments.of("callback not https", "{\"callback\": \"http://ime.example.com/x\"}"),
        Arguments.of(
            "query not a string", "{\"callback\": \"https://ime.example.com/x\", \"query\": 42}"));
  }

  // A presented bearer token is validated even on the token-free operational routes.
  static Stream<Arguments> operationalPathsAndUnusableSubjects() {
    return Stream.of("/health", "/ready")
        .flatMap(
            path ->
                Stream.of(
                    Arguments.of(path, "absent", ABSENT),
                    Arguments.of(path, "no-break space U+00A0", " ")));
  }

  @ParameterizedTest(name = "[{index}] {0} {1}")
  @MethodSource("operationalPathsAndUnusableSubjects")
  void operationalRouteWithPresentedTokenLackingUsableSubIs401(
      String path, String shape, Object rawSubject) {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(path),
            HttpMethod.GET,
            withAuth(token(List.of("busops"), rawSubject)),
            String.class);

    assertUnauthenticated(response);
  }

  @ParameterizedTest(name = "[{index}] {0}")
  @MethodSource("unusableSubjects")
  void healthWithPresentedTokenHavingUnusableSubIs401(String shape, Object rawSubject) {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url("/health"),
            HttpMethod.GET,
            withAuth(token(List.of("busops"), rawSubject)),
            String.class);

    assertUnauthenticated(response);
  }

  @Test
  void healthWithPresentedTokenHavingUsableSubIs200() {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url("/health"),
            HttpMethod.GET,
            withAuth(FunctionalTestJwtSupport.token(List.of("busops"), "route-wide-caller")),
            String.class);

    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
  }

  private static String token(List<String> roles, Object rawSubject) {
    return rawSubject == ABSENT
        ? FunctionalTestJwtSupport.tokenWithoutSubject(roles)
        : FunctionalTestJwtSupport.tokenWithRawSubject(roles, rawSubject);
  }

  private long unauthenticatedFailureRowCount() {
    return auditRepository.findAll().stream()
        .filter(row -> "FAILURE".equals(row.getResult()))
        .filter(row -> "AUTHENTICATION_REQUIRED".equals(row.getReasonCode()))
        .filter(row -> row.getCallerIdentity() == null)
        .count();
  }

  private void assertUnauthenticated(ResponseEntity<String> response) {
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(401);
    assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
    assertThat(response.getHeaders().getFirst("X-Platform-Extension")).isEqualTo("true");
    assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("UNAUTHORIZED");
    assertThat(readTree(response.getBody()).path("reason").asText())
        .isEqualTo("AUTHENTICATION_REQUIRED");
  }
}

package com.intentplatform.intentcontrollerms.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.functional.support.HubOwnerTestSupport;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * SEC-18 as amended by issue 603: a usable {@code sub} is read from the raw claim, a JSON string
 * with at least one character outside Unicode {@code White_Space} and the general categories {@code
 * Cc} and {@code Cf}. A number, boolean, array, object, null, absent, empty, White_Space-only,
 * zero-width-only, other-Cf-only or control-only {@code sub} is rejected at token validation with
 * {@code 401 UNAUTHORIZED / AUTHENTICATION_REQUIRED} and the Bearer challenge, on the Intent routes
 * and on both hub families, before the role gate and with nothing stored. A {@code sub} with a
 * usable character is accepted and stored exactly as received.
 */
class RawSubjectSec18Test extends HubOwnerTestSupport {

  private static final String INTENT_BASE = "/intentManagement/v5/intent";

  /** A named sub claim; {@code present=false} leaves the claim out. */
  record Sub(String name, boolean present, Object value) {
    @Override
    public String toString() {
      return name;
    }
  }

  private static Sub sub(String name, Object value) {
    return new Sub(name, true, value);
  }

  private static String cp(int codePoint) {
    return new String(Character.toChars(codePoint));
  }

  /** Non-string types: the library hides the raw type today, so numbers are the RED cases. */
  static List<Sub> nonStringSubs() {
    return List.of(
        sub("integer 12345", 12345),
        sub("decimal 1.5", 1.5),
        sub("decimal 1.0", 1.0),
        sub("negative integer", -7),
        sub("very large integer", new BigInteger("123456789012345678901234567890")),
        sub("boolean true", true),
        sub("boolean false", false),
        sub("array", List.of("alice")),
        sub("object", Map.of("id", "alice")),
        sub("JSON null", null),
        new Sub("absent", false, null));
  }

  /** Strings with no usable character. */
  static List<Sub> noUsableCharacterSubs() {
    return List.of(
        sub("empty", ""),
        sub("whitespace only", "   "),
        sub("tab and newline", "\t\n"),
        sub("no-break space", "  "),
        sub("next line U+0085", "\u0085"),
        sub("ideographic space", "　"),
        sub("U+200B zero-width space", "​"),
        sub("U+200C ZWNJ", "‌"),
        sub("U+200D ZWJ", "‍"),
        sub("U+2060 word joiner", "⁠"),
        sub("U+FEFF byte order mark", "﻿"),
        sub("all zero-width", "​‌‍⁠﻿"),
        sub("U+00AD soft hyphen", "­"),
        sub("U+200E left-to-right mark", "‎"),
        sub("U+202E bidi override", "‮"),
        sub("U+E0001 tag character", cp(0xE0001)),
        sub("U+0001 control", "\u0001"),
        sub("U+001C control", "\u001C"),
        sub("U+007F delete", "\u007F"),
        sub("U+009F control", "\u009F"),
        sub("controls together", "\u0001\u007F\u009F"),
        sub("White_Space, Cf and Cc mix", " ​\u0001 ﻿\u007F"));
  }

  static Stream<Sub> unusableSubs() {
    return Stream.concat(nonStringSubs().stream(), noUsableCharacterSubs().stream());
  }

  static Stream<Arguments> unusableSubByFamilyAndRole() {
    return unusableSubs()
        .flatMap(
            sub ->
                Stream.of(Family.values())
                    .flatMap(
                        family ->
                            Stream.of("hubops", "devops")
                                .map(role -> Arguments.of(sub, family, role))));
  }

  static Stream<Arguments> unusableSubByFamily() {
    return unusableSubs()
        .flatMap(sub -> Stream.of(Family.values()).map(family -> Arguments.of(sub, family)));
  }

  private static String token(String role, Sub sub) {
    return FunctionalTestJwtSupport.tokenWithRawSubject(List.of(role), sub.value(), sub.present());
  }

  private static void assertAuthenticationRequired(ResultActions result) throws Exception {
    result
        .andExpect(status().isUnauthorized())
        .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith("Bearer")))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
        .andExpect(jsonPath("$.reason").value("AUTHENTICATION_REQUIRED"));
  }

  // --- hub create, both families ---

  @ParameterizedTest(name = "{0} sub, {1}, {2}")
  @MethodSource("unusableSubByFamilyAndRole")
  void hubCreateWithAnUnusableSubIs401AndStoresNothing(Sub sub, Family family, String role)
      throws Exception {
    long rowsBefore = repository.count();

    assertAuthenticationRequired(createRaw(family, token(role, sub)));

    assertThat(repository.count()).as("no subscription row created").isEqualTo(rowsBefore);
  }

  // --- hub retrieve and delete ---

  @ParameterizedTest(name = "{0} sub, retrieve")
  @MethodSource("unusableSubs")
  void hubRetrieveWithAnUnusableSubIs401(Sub sub) throws Exception {
    String existing =
        createAs(Family.DOMAIN, FunctionalTestJwtSupport.devopsToken(unique("ops"))).id();

    assertAuthenticationRequired(
        mockMvc.perform(
            MockMvcRequestBuilders.get(DOMAIN_HUB + "/" + existing)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token("devops", sub))
                .accept(MediaType.APPLICATION_JSON)));
  }

  @ParameterizedTest(name = "{0} sub, {1} delete")
  @MethodSource("unusableSubByFamily")
  void hubDeleteWithAnUnusableSubIs401AndDeletesNothing(Sub sub, Family family) throws Exception {
    Created existing = createAs(family, FunctionalTestJwtSupport.devopsToken(unique("ops")));

    assertAuthenticationRequired(
        mockMvc.perform(
            MockMvcRequestBuilders.delete(family.base + "/" + existing.id())
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token("devops", sub))
                .header(HttpHeaders.IF_MATCH, existing.etag())
                .accept(MediaType.APPLICATION_JSON)));

    assertThat(isActive(existing.id())).as("subscription still active").isTrue();
  }

  // --- Intent routes (the protected business routes) ---

  @ParameterizedTest(name = "{0} sub, GET /intent")
  @MethodSource("unusableSubs")
  void intentListWithAnUnusableSubIs401EvenWithTheRightRole(Sub sub) throws Exception {
    assertAuthenticationRequired(
        mockMvc.perform(
            MockMvcRequestBuilders.get(INTENT_BASE)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token("busops", sub))
                .accept(MediaType.APPLICATION_JSON)));
  }

  @ParameterizedTest(name = "{0} sub, GET intent by id")
  @MethodSource("unusableSubs")
  void intentRetrieveWithAnUnusableSubIs401EvenWithTheRightRole(Sub sub) throws Exception {
    assertAuthenticationRequired(
        mockMvc.perform(
            MockMvcRequestBuilders.get(INTENT_BASE + "/intent-any")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token("busops", sub))
                .accept(MediaType.APPLICATION_JSON)));
  }

  @ParameterizedTest(name = "{0} sub, POST /intent")
  @MethodSource("unusableSubs")
  void intentCreateWithAnUnusableSubIs401EvenWithTheRightRole(Sub sub) throws Exception {
    assertAuthenticationRequired(
        mockMvc.perform(
            MockMvcRequestBuilders.post(INTENT_BASE)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token("busops", sub))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content("{}")));
  }

  // --- unauthenticated vs protected: authentication comes before the role gate ---

  @ParameterizedTest(name = "{0} sub, no governed role")
  @MethodSource("unusableSubs")
  void anUnusableSubWithoutAGovernedRoleIs401NotTheRoleGate403(Sub sub) throws Exception {
    assertAuthenticationRequired(
        mockMvc.perform(
            MockMvcRequestBuilders.get(INTENT_BASE)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token("readonly", sub))
                .accept(MediaType.APPLICATION_JSON)));
  }

  // --- operational routes: open without a token, but a presented token is validated ---

  static Stream<Arguments> unusableSubByOperationalRoute() {
    return unusableSubs()
        .flatMap(
            sub -> Stream.of("/health", "/ready", "/error").map(route -> Arguments.of(sub, route)));
  }

  @ParameterizedTest(name = "{0} sub, GET {1}")
  @MethodSource("unusableSubByOperationalRoute")
  void anOperationalRouteWithAPresentedTokenHavingAnUnusableSubIs401(Sub sub, String route)
      throws Exception {
    mockMvc
        .perform(
            MockMvcRequestBuilders.get(route)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token("busops", sub))
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith("Bearer")))
        .andExpect(jsonPath("$.reason").value("AUTHENTICATION_REQUIRED"));
  }

  @ParameterizedTest(name = "GET {0} with a usable-sub token is not refused as unauthenticated")
  @ValueSource(strings = {"/health", "/ready", "/error"})
  void anOperationalRouteWithAUsableSubTokenIsNotRefusedAsUnauthenticated(String route)
      throws Exception {
    int statusCode =
        mockMvc
            .perform(
                MockMvcRequestBuilders.get(route)
                    .header(
                        HttpHeaders.AUTHORIZATION,
                        "Bearer " + FunctionalTestJwtSupport.busopsToken())
                    .accept(MediaType.APPLICATION_JSON))
            .andReturn()
            .getResponse()
            .getStatus();

    assertThat(statusCode).as("status for " + route).isNotIn(401, 403);
  }

  @ParameterizedTest(name = "GET {0} without a token stays open")
  @ValueSource(strings = {"/ready", "/error"})
  void anOperationalRouteWithoutATokenIsNotRefusedAsUnauthenticated(String route) throws Exception {
    int statusCode =
        mockMvc
            .perform(MockMvcRequestBuilders.get(route).accept(MediaType.APPLICATION_JSON))
            .andReturn()
            .getResponse()
            .getStatus();

    assertThat(statusCode).as("status for " + route).isNotIn(401, 403);
  }

  @Test
  void healthWithoutATokenStaysOpen() throws Exception {
    mockMvc
        .perform(MockMvcRequestBuilders.get("/health").accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  void intentRouteWithoutATokenIsStill401() throws Exception {
    assertAuthenticationRequired(
        mockMvc.perform(
            MockMvcRequestBuilders.get(INTENT_BASE).accept(MediaType.APPLICATION_JSON)));
  }

  // --- usable subs are accepted and stored exactly ---

  static List<String> usableSubs() {
    return List.of(
        "alice",
        "ana‍maria",
        "mah‌moud",
        "​a",
        "a\u0001",
        "\u007Fa",
        " a-b ",
        "山田太郎",
        "urn:example:subject:raw-sub-7",
        cp(0x1F600));
  }

  @ParameterizedTest(name = "[{index}] usable sub, {0}")
  @EnumSource(Family.class)
  void aSubWithAUsableCharacterCreatesAndIsStoredExactly(Family family) throws Exception {
    for (String sub : usableSubs()) {
      Created created = createAs(family, FunctionalTestJwtSupport.hubopsToken(sub));

      assertThat(storedOwner(created.id())).as("owner for sub " + sub).isEqualTo(sub);
    }
  }

  @Test
  void aUsableSubStillWorksOnAnIntentRoute() throws Exception {
    mockMvc
        .perform(
            MockMvcRequestBuilders.get(INTENT_BASE)
                .header(
                    HttpHeaders.AUTHORIZATION, "Bearer " + FunctionalTestJwtSupport.busopsToken())
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }
}

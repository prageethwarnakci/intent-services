package com.intentplatform.intentcontrollerms.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.functional.support.HubOwnerTestSupport;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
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
 * D6 part 2, amended: {@code sub} is mandatory in every token. A token without a usable {@code sub}
 * (a string with at least one non-whitespace character) is an invalid token on every route: {@code
 * 401 UNAUTHORIZED / AUTHENTICATION_REQUIRED} with {@code X-Platform-Extension: false}, rejected at
 * token validation before the role gate, any route or any controller runs, and nothing is stored
 * (ic-ms specification sections 3.1 and 26.1; IC-AC-029 and IC-AC-032). Absent, null, empty and
 * whitespace-only {@code sub} are rejected by the platform's validator; a boolean, array or object
 * {@code sub} is rejected by the token library.
 */
class HubCreateSubjectTest extends HubOwnerTestSupport {

  /** A named sub claim shape; {@code present=false} leaves the claim out. */
  record SubShape(String name, boolean present, Object value) {
    @Override
    public String toString() {
      return name;
    }
  }

  /** Shapes the platform's own validator must reject (RED until the validator exists). */
  static Stream<SubShape> platformRejectedSubs() {
    return Stream.of(
        new SubShape("absent", false, null),
        new SubShape("null", true, null),
        new SubShape("empty", true, ""),
        new SubShape("whitespace-only", true, "   "),
        new SubShape("tab-and-newline", true, "\t\n"));
  }

  /** Shapes the token library already rejects today (controls that pass before the change). */
  static Stream<SubShape> libraryRejectedSubs() {
    return Stream.of(
        new SubShape("boolean", true, true),
        new SubShape("array", true, List.of("alice")),
        new SubShape("object", true, Map.of("id", "alice")));
  }

  static Stream<SubShape> unusableSubs() {
    return Stream.concat(platformRejectedSubs(), libraryRejectedSubs());
  }

  static Stream<Arguments> platformRejectedSubByFamilyAndRole() {
    return platformRejectedSubs()
        .flatMap(
            shape ->
                Stream.of(Family.values())
                    .flatMap(
                        family ->
                            Stream.of("hubops", "devops")
                                .map(role -> Arguments.of(shape, family, role))));
  }

  static Stream<Arguments> libraryRejectedSubByFamilyAndRole() {
    return libraryRejectedSubs()
        .flatMap(
            shape ->
                Stream.of(Family.values())
                    .flatMap(
                        family ->
                            Stream.of("hubops", "devops")
                                .map(role -> Arguments.of(shape, family, role))));
  }

  private static void assertAuthenticationRequired(ResultActions result) throws Exception {
    result
        .andExpect(status().isUnauthorized())
        .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith("Bearer")))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
        .andExpect(jsonPath("$.reason").value("AUTHENTICATION_REQUIRED"));
  }

  // --- hub create: platform validator (RED until the validator exists) ---

  @ParameterizedTest(name = "{0} sub, {1}, {2}")
  @MethodSource("platformRejectedSubByFamilyAndRole")
  void createWithoutAUsableSubIs401AuthenticationRequiredAndStoresNothing(
      SubShape shape, Family family, String role) throws Exception {
    String token =
        FunctionalTestJwtSupport.tokenWithRawSubject(List.of(role), shape.value(), shape.present());
    long rowsBefore = repository.count();

    assertAuthenticationRequired(createRaw(family, token));

    assertThat(repository.count()).as("no subscription row created").isEqualTo(rowsBefore);
  }

  // --- hub create: library-rejected shapes (controls, pass today) ---

  @ParameterizedTest(name = "{0} sub, {1}, {2}")
  @MethodSource("libraryRejectedSubByFamilyAndRole")
  void createWithABooleanArrayOrObjectSubIs401AuthenticationRequiredAndStoresNothing(
      SubShape shape, Family family, String role) throws Exception {
    String token =
        FunctionalTestJwtSupport.tokenWithRawSubject(List.of(role), shape.value(), shape.present());
    long rowsBefore = repository.count();

    assertAuthenticationRequired(createRaw(family, token));

    assertThat(repository.count()).as("no subscription row created").isEqualTo(rowsBefore);
  }

  // --- the new platform-wide behaviour: hub retrieve and delete, and Intent routes ---

  @ParameterizedTest(name = "{0} sub, retrieve")
  @MethodSource("unusableSubs")
  void hubRetrieveWithoutAUsableSubIs401AndRevealsNothing(SubShape shape) throws Exception {
    String existing =
        createAs(Family.DOMAIN, FunctionalTestJwtSupport.devopsToken(unique("ops"))).id();
    String token =
        FunctionalTestJwtSupport.tokenWithRawSubject(
            List.of("devops"), shape.value(), shape.present());

    assertAuthenticationRequired(
        mockMvc.perform(
            MockMvcRequestBuilders.get(DOMAIN_HUB + "/" + existing)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .accept(MediaType.APPLICATION_JSON)));
  }

  @ParameterizedTest(name = "{0} sub, {1} delete")
  @MethodSource("unusableSubsByFamily")
  void hubDeleteWithoutAUsableSubIs401AndDeletesNothing(SubShape shape, Family family)
      throws Exception {
    Created existing = createAs(family, FunctionalTestJwtSupport.devopsToken(unique("ops")));
    String token =
        FunctionalTestJwtSupport.tokenWithRawSubject(
            List.of("devops"), shape.value(), shape.present());

    assertAuthenticationRequired(
        mockMvc.perform(
            MockMvcRequestBuilders.delete(family.base + "/" + existing.id())
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header(HttpHeaders.IF_MATCH, existing.etag())
                .accept(MediaType.APPLICATION_JSON)));

    assertThat(isActive(existing.id())).as("subscription still active").isTrue();
  }

  static Stream<Arguments> unusableSubsByFamily() {
    return unusableSubs()
        .flatMap(shape -> Stream.of(Family.values()).map(family -> Arguments.of(shape, family)));
  }

  @ParameterizedTest(name = "{0} sub, GET /intent")
  @MethodSource("unusableSubs")
  void intentListWithoutAUsableSubIs401EvenWithTheRightRole(SubShape shape) throws Exception {
    String token =
        FunctionalTestJwtSupport.tokenWithRawSubject(
            List.of("busops"), shape.value(), shape.present());

    assertAuthenticationRequired(
        mockMvc.perform(
            MockMvcRequestBuilders.get(INTENT_BASE)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .accept(MediaType.APPLICATION_JSON)));
  }

  @ParameterizedTest(name = "{0} sub, GET intent by id")
  @MethodSource("unusableSubs")
  void intentRetrieveWithoutAUsableSubIs401EvenWithTheRightRole(SubShape shape) throws Exception {
    String token =
        FunctionalTestJwtSupport.tokenWithRawSubject(
            List.of("busops"), shape.value(), shape.present());

    assertAuthenticationRequired(
        mockMvc.perform(
            MockMvcRequestBuilders.get(INTENT_BASE + "/intent-any")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .accept(MediaType.APPLICATION_JSON)));
  }

  @ParameterizedTest(name = "{0} sub, POST /intent")
  @MethodSource("unusableSubs")
  void intentCreateWithoutAUsableSubIs401EvenWithTheRightRole(SubShape shape) throws Exception {
    String token =
        FunctionalTestJwtSupport.tokenWithRawSubject(
            List.of("busops"), shape.value(), shape.present());

    assertAuthenticationRequired(
        mockMvc.perform(
            MockMvcRequestBuilders.post(INTENT_BASE)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content("{}")));
  }

  // --- authentication comes before the role gate ---

  @ParameterizedTest
  @EnumSource(Family.class)
  void aNoRolesCallerWithoutSubGets401NotTheRoleGate403(Family family) throws Exception {
    long rowsBefore = repository.count();

    assertAuthenticationRequired(
        createRaw(family, FunctionalTestJwtSupport.tokenWithoutSubject(List.of())));

    assertThat(repository.count()).isEqualTo(rowsBefore);
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void aBusopsCallerWithoutSubGets401NotTheRoleGate403(Family family) throws Exception {
    assertAuthenticationRequired(
        createRaw(family, FunctionalTestJwtSupport.tokenWithoutSubject(List.of("busops"))));
  }

  // --- controls: a usable sub still creates ---

  @ParameterizedTest
  @EnumSource(Family.class)
  void hubopsCallerWithAUsableSubStillCreates(Family family) throws Exception {
    createRaw(family, FunctionalTestJwtSupport.hubopsToken(unique("alice")))
        .andExpect(status().isCreated())
        .andExpect(header().string("X-Platform-Extension", family.createExtensionHeader));
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void devopsCallerWithAUsableSubStillCreates(Family family) throws Exception {
    createRaw(family, FunctionalTestJwtSupport.devopsToken(unique("ops")))
        .andExpect(status().isCreated());
  }

  @Test
  void aSubWithSurroundingSpacesButANonBlankCharacterIsUsableAndStoredExactly() throws Exception {
    Created created = createAs(Family.DOMAIN, FunctionalTestJwtSupport.hubopsToken(" a-b "));

    assertThat(storedOwner(created.id())).isEqualTo(" a-b ");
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

  // --- usable sub follows the Unicode White_Space definition (SEC-18, IC-AC-032) ---

  private static SubShape whiteSpaceOnly(String name, String value) {
    return new SubShape(name, true, value);
  }

  private static SubShape whiteSpaceOnly(int codePoint) {
    return whiteSpaceOnly(
        String.format("U+%04X only", codePoint),
        new String(Character.toChars(codePoint)).repeat(3));
  }

  /**
   * Subs made only of Unicode {@code White_Space} code points. The first four (U+00A0, U+2007,
   * U+202F, U+0085) are accepted today by {@code String.isBlank()} and are the RED cases.
   */
  static Stream<SubShape> unicodeWhiteSpaceOnlySubs() {
    Stream<SubShape> single =
        IntStream.concat(
                IntStream.of(
                    0x00A0, 0x2007, 0x202F, 0x0085, 0x2028, 0x2029, 0x3000, 0x1680, 0x0009, 0x000A,
                    0x000B, 0x000C, 0x000D, 0x0020),
                IntStream.rangeClosed(0x2000, 0x200A).filter(cp -> cp != 0x2007))
            .mapToObj(HubCreateSubjectTest::whiteSpaceOnly);
    return Stream.concat(
        single,
        Stream.of(
            whiteSpaceOnly("U+00A0 U+2003 U+0020 mixed", "   "),
            whiteSpaceOnly("U+205F only", " ")));
  }

  static Stream<Arguments> unicodeWhiteSpaceOnlySubByFamilyAndRole() {
    return unicodeWhiteSpaceOnlySubs()
        .flatMap(
            shape ->
                Stream.of(Family.values())
                    .flatMap(
                        family ->
                            Stream.of("hubops", "devops")
                                .map(role -> Arguments.of(shape, family, role))));
  }

  static Stream<Arguments> unicodeWhiteSpaceOnlySubByIntentRole() {
    return unicodeWhiteSpaceOnlySubs()
        .flatMap(
            shape ->
                Stream.of("hubops", "devops", "busops").map(role -> Arguments.of(shape, role)));
  }

  @ParameterizedTest(name = "{0} sub, {1}, {2}")
  @MethodSource("unicodeWhiteSpaceOnlySubByFamilyAndRole")
  void createWithAUnicodeWhiteSpaceOnlySubIs401AndStoresNothing(
      SubShape shape, Family family, String role) throws Exception {
    String token =
        FunctionalTestJwtSupport.tokenWithRawSubject(List.of(role), shape.value(), shape.present());
    long rowsBefore = repository.count();

    assertAuthenticationRequired(createRaw(family, token));

    assertThat(repository.count()).as("no subscription row created").isEqualTo(rowsBefore);
  }

  @ParameterizedTest(name = "{0} sub, {1}, GET /intent")
  @MethodSource("unicodeWhiteSpaceOnlySubByIntentRole")
  void intentListWithAUnicodeWhiteSpaceOnlySubIs401(SubShape shape, String role) throws Exception {
    String token =
        FunctionalTestJwtSupport.tokenWithRawSubject(List.of(role), shape.value(), shape.present());

    assertAuthenticationRequired(
        mockMvc.perform(
            MockMvcRequestBuilders.get(INTENT_BASE)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .accept(MediaType.APPLICATION_JSON)));
  }

  @ParameterizedTest(name = "[{index}] {0}")
  @ValueSource(strings = {" a-b ", " x", " a ", " x", "　y "})
  void aSubWithAWhiteSpaceAndAVisibleCharacterIsUsableAndStoredExactly(String sub)
      throws Exception {
    Created created = createAs(Family.DOMAIN, FunctionalTestJwtSupport.hubopsToken(sub));

    assertThat(storedOwner(created.id())).isEqualTo(sub);
  }

  private static final String INTENT_BASE = "/intentManagement/v5/intent";
}

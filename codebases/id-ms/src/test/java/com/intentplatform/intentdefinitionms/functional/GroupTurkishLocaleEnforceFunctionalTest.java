package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;

/**
 * No decision on caller text depends on the default locale (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, hardening pass of issue 652, locale audit; ADR-021
 * answer 12). Under a Turkish default locale {@code String.toUpperCase()} turns {@code i} into the
 * dotted capital {@code U+0130}, so {@code active} would become a value no enum holds, and a
 * request that is valid under English would be refused. Every case sends the same request once
 * under an English default locale and once under a Turkish one and requires the same status and the
 * same reason.
 *
 * <p>The default locale is JVM-wide, so it is changed only inside {@link #under}, which restores it
 * in a {@code finally}, and {@link #restoreLocale()} restores it again after each test, even when a
 * test fails or the tests run in a random order. The application's threads read the default locale
 * of the JVM, which is what makes the change reach the code under test.
 */
class GroupTurkishLocaleEnforceFunctionalTest extends GroupEnforceFunctionalTestBase {

  private static final Locale TURKISH = Locale.forLanguageTag("tr-TR");
  private static final String CALLER = "turkish-locale-caller";

  private Locale originalLocale;

  @BeforeEach
  void rememberLocale() {
    originalLocale = Locale.getDefault();
  }

  @AfterEach
  void restoreLocale() {
    Locale.setDefault(originalLocale);
  }

  /** Runs {@code action} with {@code locale} as the JVM default, and restores the default. */
  private static <T> T under(Locale locale, Supplier<T> action) {
    Locale previous = Locale.getDefault();
    Locale.setDefault(locale);
    try {
      return action.get();
    } finally {
      Locale.setDefault(previous);
    }
  }

  /** What a decision is: the status and the reason, which is all a locale could change. */
  private record Outcome(int status, String reason) {}

  private Outcome outcomeOf(Reply reply) {
    String reason = "";
    try {
      reason = json(reply).path("reason").asText("");
    } catch (RuntimeException notJson) {
      // A body that is not JSON has no reason.
    }
    return new Outcome(reply.status(), reason);
  }

  private static String devops() {
    return GroupTestTokens.withRoles(List.of("devops"), CALLER);
  }

  private static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  @Test
  @DisplayName("Locale: the control, the default locale is Turkish inside the helper and restored")
  void theDefaultLocaleIsTurkishInsideTheHelperAndRestored() {
    String inside = under(TURKISH, () -> "TITLE".toLowerCase());

    assertThat(inside).as("the dotless i of Turkish").isEqualTo("t\u0131tle");
    assertThat(Locale.getDefault()).as("the default is restored").isEqualTo(originalLocale);
  }

  @ParameterizedTest(name = "lifecycleStatus={0} on the list filter decides as under English")
  @ValueSource(strings = {"active", "ACTIVE", "Active", "retired", "draft", "inactive", "bogus"})
  @DisplayName("Locale: the lifecycleStatus filter decides as under English")
  void theLifecycleStatusFilterDecidesAsUnderEnglish(String value) {
    String path = SPEC_BASE + "?offset=0&limit=20&lifecycleStatus=" + value;

    Outcome english =
        under(Locale.ENGLISH, () -> outcomeOf(get(path, Request.with(busops()).group(GROUP_ONE))));
    Outcome turkish =
        under(TURKISH, () -> outcomeOf(get(path, Request.with(busops()).group(GROUP_ONE))));

    assertThat(turkish).as("under tr-TR, against en for %s", value).isEqualTo(english);
    boolean known = List.of("active", "ACTIVE", "Active", "retired", "draft").contains(value);
    assertThat(english.status() == 200).as("%s is a known status", value).isEqualTo(known);
  }

  @ParameterizedTest(name = "intentLayer={0} in a payload decides as under English")
  @ValueSource(strings = {"service", "SERVICE", "Service", "business", "resource", "network"})
  @DisplayName("Locale: intentLayer in a payload decides as under English")
  void intentLayerInAPayloadDecidesAsUnderEnglish(String value) {
    String body =
        "{\"specKey\": \""
            + SHARED_KEY
            + "\", \"name\": \"Locale\", \"intentLayer\": \""
            + value
            + "\"}";

    Outcome english =
        under(
            Locale.ENGLISH,
            () -> outcomeOf(post(SPEC_BASE, Request.with(devops()).group(GROUP_TWO).body(body))));
    Outcome turkish =
        under(
            TURKISH,
            () -> outcomeOf(post(SPEC_BASE, Request.with(devops()).group(GROUP_TWO).body(body))));

    assertThat(turkish).as("under tr-TR, against en for %s", value).isEqualTo(english);
    // The listed values are matched exactly, in the case the specification lists them.
    boolean known = List.of("SERVICE", "BUSINESS", "RESOURCE").contains(value);
    assertThat(english.status() == 201).as("%s is a known layer", value).isEqualTo(known);
  }

  @ParameterizedTest(name = "a draft lifecycleStatus of {0} decides as under English")
  @ValueSource(strings = {"active", "ACTIVE", "Active", "draft", "retired", "inactive"})
  @DisplayName("Locale: the lifecycleStatus of a draft decides as under English")
  void aDraftLifecycleStatusDecidesAsUnderEnglish(String value) {
    Outcome english = under(Locale.ENGLISH, () -> activationWith(value));
    Outcome turkish = under(TURKISH, () -> activationWith(value));

    assertThat(turkish).as("under tr-TR, against en for %s", value).isEqualTo(english);
    boolean allowed = List.of("active", "ACTIVE", "Active", "draft").contains(value);
    assertThat(english.status() == 200).as("%s is a draft value", value).isEqualTo(allowed);
  }

  /** Creates a draft and replaces it with an activation body whose status is {@code value}. */
  private Outcome activationWith(String value) {
    // The key the group is bound to: only the outcome (status and reason) is compared, so a later
    // version of the same lineage is as good as a first one.
    String specKey = SHARED_KEY;
    Reply created = createDraftAs(devops(), GROUP_TWO, specKey);
    String draftId = draftIdOf(created);
    String body = activationBody(specKey).replace("\"ACTIVE\"", "\"" + value + "\"");
    return outcomeOf(
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + draftId,
            Request.with(devops()).group(GROUP_TWO).ifMatch(created.header("ETag")).body(body)));
  }

  @ParameterizedTest(name = "group and role {0} decide as under English")
  @ValueSource(
      strings = {
        "g1|busops",
        "G1|BUSOPS",
        "G1|BusOps",
        "g1|devops",
        "GI-1|busops",
        "I1|BusOps",
        "g1\u0130|busops"
      })
  @DisplayName("Locale: the group id syntax and the role names decide as under English")
  void theGroupIdSyntaxAndTheRoleNamesDecideAsUnderEnglish(String groupAndRole) {
    String group = groupAndRole.substring(0, groupAndRole.indexOf('|'));
    String role = groupAndRole.substring(groupAndRole.indexOf('|') + 1);
    String token = GroupTestTokens.withRoles(List.of(role), CALLER);

    Outcome english =
        under(Locale.ENGLISH, () -> outcomeOf(list(Request.with(token).group(group))));
    Outcome turkish = under(TURKISH, () -> outcomeOf(list(Request.with(token).group(group))));

    assertThat(turkish).as("under tr-TR, against en for %s", groupAndRole).isEqualTo(english);
  }
}

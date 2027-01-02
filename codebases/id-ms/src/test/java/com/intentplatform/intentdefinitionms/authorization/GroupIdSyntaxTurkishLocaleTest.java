package com.intentplatform.intentdefinitionms.authorization;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The group id fold does not depend on the default locale (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, hardening pass of issue 652, locale audit; ADR-021
 * answer 12). Under a Turkish default locale {@code String.toLowerCase()} turns {@code I} into the
 * dotless {@code U+0131}, so a group id with a capital {@code I} would stop being a group id.
 *
 * <p>The default locale is JVM-wide: it is set in {@link #useTurkish()} and restored in {@link
 * #restoreLocale()}, which runs after each test whatever its result.
 */
class GroupIdSyntaxTurkishLocaleTest {

  private Locale originalLocale;

  @BeforeEach
  void useTurkish() {
    originalLocale = Locale.getDefault();
    Locale.setDefault(Locale.forLanguageTag("tr-TR"));
  }

  @AfterEach
  void restoreLocale() {
    Locale.setDefault(originalLocale);
  }

  @Test
  @DisplayName("Locale: the control, the default locale is Turkish for the test")
  void theDefaultLocaleIsTurkish() {
    assertThat("TITLE".toLowerCase()).isEqualTo("t\u0131tle");
  }

  @Test
  @DisplayName("Locale: a capital I folds to an ASCII i")
  void aCapitalIFoldsToAnAsciiI() {
    assertThat(GroupIdSyntax.lowerCaseAscii("GRID-I1")).isEqualTo("grid-i1");
    assertThat(GroupIdSyntax.isValid("GRID-I1")).isTrue();
    assertThat(GroupIdSyntax.isValid("I1")).isTrue();
  }

  @Test
  @DisplayName("Locale: a value with the dotted capital I or a dotless i is still not a group id")
  void aDottedOrDotlessIIsNotAGroupId() {
    assertThat(GroupIdSyntax.isValid("g\u0130")).isFalse();
    assertThat(GroupIdSyntax.isValid("g\u0131")).isFalse();
    assertThat(GroupIdSyntax.lowerCaseAscii("G\u0130")).isEqualTo("g\u0130");
  }

  @Test
  @DisplayName("Locale: the other syntax rules are the same as under English")
  void theOtherSyntaxRulesAreTheSame() {
    assertThat(GroupIdSyntax.isValid("g")).isFalse();
    assertThat(GroupIdSyntax.isValid("-g")).isFalse();
    assertThat(GroupIdSyntax.isValid("g.1_x-y")).isTrue();
    assertThat(GroupIdSyntax.isValid("g".repeat(128))).isTrue();
    assertThat(GroupIdSyntax.isValid("g".repeat(129))).isFalse();
    assertThat(GroupIdSyntax.isValid(null)).isFalse();
  }
}

package com.intentplatform.intentcontrollerms.authorization;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;

/**
 * The group id lower-casing is ASCII only (OpenSpec change {@code ic-ms-group-authorization-build},
 * task 2.1; IC MS specification 26.2 "Header contract", row "Syntax"; ADR-021 section 10.1, row
 * "Value"). {@code String.toLowerCase} also folds some non-ASCII characters into ASCII letters
 * (U+212A, the Kelvin sign, becomes {@code k}), so a look-alike could pass the syntax and reach a
 * lookup; the shared definition {@link GroupIdSyntax} lower-cases ASCII letters only, so any
 * non-ASCII character makes the value invalid. The loader, the lookup group setting and the later
 * group-context filter ask this one class.
 *
 * <p>Every non-ASCII character in this file is a unicode escape. The Kelvin sign is the one
 * character among these that {@code toLowerCase(Locale.ROOT)} folds into an ASCII letter; the
 * dotted capital I (it lower-cases to an {@code i} followed by a combining dot) and the fullwidth
 * letters (they lower-case to fullwidth letters) are refused either way, and are pinned here
 * because the decision names them.
 */
class GroupIdSyntaxAsciiOnlyTest {

  private static final String KELVIN = "\u212A";

  private static String repeat(String unit, int count) {
    return unit.repeat(count);
  }

  // ---- a non-ASCII character makes the value invalid -------------------------------------------

  static Stream<Arguments> nonAsciiValues() {
    return Stream.of(
        // The Kelvin sign folds to k under toLowerCase: the look-alike of the decision.
        Arguments.of("the Kelvin sign inside a valid id", "g" + KELVIN + "1"),
        Arguments.of("the Kelvin sign first", KELVIN + "ab"),
        Arguments.of("the Kelvin sign last", "ab" + KELVIN),
        Arguments.of("two Kelvin signs only", KELVIN + KELVIN),
        Arguments.of(
            "the Kelvin sign as the last of 128 characters", "a" + repeat("b", 126) + KELVIN),
        Arguments.of("the Kelvin sign with upper-case ASCII around it", "G" + KELVIN + "1-A"),
        // The dotted capital I lower-cases to i and a combining dot above.
        Arguments.of("the Turkish dotted capital I", "\u0130ab"),
        Arguments.of("the Turkish dotted capital I inside", "g\u01301"),
        // A fullwidth latin letter lower-cases to a fullwidth latin letter.
        Arguments.of("a fullwidth capital A", "\uFF21\uFF22"),
        Arguments.of("a fullwidth capital A after an ASCII letter", "g\uFF21"),
        Arguments.of("a fullwidth small a", "g\uFF411"),
        Arguments.of("a fullwidth digit", "g\uFF11"),
        // Any other non-ASCII character.
        Arguments.of("a lower-case letter with a diaeresis", "gr\u00FCp"),
        Arguments.of("an upper-case letter with an acute", "CAF\u00C9"),
        Arguments.of("a sharp s", "stra\u00DFe"),
        Arguments.of("a long s", "\u017Fa"),
        Arguments.of("a no-break space", "g\u00A01"),
        Arguments.of("a katakana word", "\u30B0\u30EB\u30FC\u30D7"),
        Arguments.of("a supplementary character", "g\uD83D\uDE00"),
        Arguments.of("a combining character after a letter", "g1\u0301"),
        Arguments.of("a zero width space", "g\u200B1"),
        Arguments.of("a right-to-left mark", "g1\u200F"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("nonAsciiValues")
  @DisplayName("Syntax: a value holding a non-ASCII character is invalid")
  void aNonAsciiCharacterMakesTheValueInvalid(String name, String value) {
    assertThat(GroupIdSyntax.isValid(value)).isFalse();
  }

  @Test
  @DisplayName("Syntax: the Kelvin sign is the look-alike that the current lower-casing folds")
  void theKelvinSignFoldsIntoAsciiUnderToLowerCase() {
    // The precondition of the cases above: this is why the old lower-casing accepted them.
    assertThat(("g" + KELVIN + "1").toLowerCase(Locale.ROOT)).isEqualTo("gk1");
    assertThat(GroupIdSyntax.isValid("g" + KELVIN + "1")).isFalse();
  }

  // ---- ASCII upper case stays valid ------------------------------------------------------------

  static Stream<Arguments> asciiValues() {
    return Stream.of(
        Arguments.of("an upper-case entry id", "G1"),
        Arguments.of("upper case with every allowed punctuation mark", "AB-C.d_9"),
        Arguments.of("mixed case", "Mixed-Case"),
        Arguments.of("lower case", "g1"),
        Arguments.of("the lower-case k", "gk1"),
        Arguments.of("the upper-case K", "gK1"),
        Arguments.of("a digit first", "0a"),
        Arguments.of("every upper-case letter", "ABCDEFGHIJKLMNOPQRSTUVWXYZ"),
        Arguments.of("every lower-case letter", "abcdefghijklmnopqrstuvwxyz"));
  }

  @ParameterizedTest(name = "{0} [{1}]")
  @MethodSource("asciiValues")
  @DisplayName("Syntax: an ASCII value in the syntax stays valid, in any case")
  void anAsciiValueInTheSyntaxStaysValid(String name, String value) {
    assertThat(GroupIdSyntax.isValid(value)).isTrue();
  }

  @Test
  @DisplayName("Syntax: ASCII upper case is valid in a Turkish default locale")
  void asciiUpperCaseIsValidInATurkishLocale() {
    Locale previous = Locale.getDefault();
    try {
      // In a Turkish locale an upper-case I lower-cases to a dotless i unless the locale is fixed.
      Locale.setDefault(Locale.forLanguageTag("tr-TR"));

      assertThat(GroupIdSyntax.isValid("GROUP-IDENTITY")).isTrue();
      assertThat(GroupIdSyntax.isValid("g" + KELVIN + "1")).isFalse();
    } finally {
      Locale.setDefault(previous);
    }
  }

  // ---- the length boundaries are unchanged -----------------------------------------------------

  static Stream<Arguments> boundaries() {
    return Stream.of(
        Arguments.of("1 character", "a", false),
        Arguments.of("2 characters", "ab", true),
        Arguments.of("2 characters upper case", "AB", true),
        Arguments.of("128 characters", "a" + repeat("b", 127), true),
        Arguments.of("128 characters upper case", "A" + repeat("B", 127), true),
        Arguments.of("129 characters", "a" + repeat("b", 128), false),
        Arguments.of("129 characters upper case", "A" + repeat("B", 128), false),
        Arguments.of("a leading dot", ".ab", false),
        Arguments.of("a leading hyphen", "-ab", false),
        Arguments.of("a leading underscore", "_ab", false),
        Arguments.of("a space inside", "g 1", false),
        Arguments.of("a comma inside", "g,1", false));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("boundaries")
  @DisplayName("Syntax: the length and character boundaries are unchanged")
  void theBoundariesAreUnchanged(String name, String value, boolean valid) {
    assertThat(GroupIdSyntax.isValid(value)).isEqualTo(valid);
  }

  // ---- null and empty --------------------------------------------------------------------------

  @ParameterizedTest(name = "[{0}]")
  @NullAndEmptySource
  @DisplayName("Syntax: a null or empty value is invalid")
  void aNullOrEmptyValueIsInvalid(String value) {
    assertThat(GroupIdSyntax.isValid(value)).isFalse();
  }
}

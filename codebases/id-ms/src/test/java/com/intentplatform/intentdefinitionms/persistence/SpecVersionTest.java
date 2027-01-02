package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The whole version of a specification, {@code v<MAJOR>.<MINOR>.<PATCH>} (ID MS Specification
 * section 3.11; ID-AC-005, ID-AC-016). The author sends it whole; ID MS checks the form and
 * compares versions as numbers, part by part.
 */
class SpecVersionTest {

  @ParameterizedTest(name = "{0} parses to {1}.{2}.{3}")
  @MethodSource("validVersions")
  @DisplayName("Parse: a version of three whole numbers is read part by part")
  void aWellFormedVersionIsParsed(String text, long major, long minor, long patch) {
    SpecVersion version = SpecVersion.parse(text).orElseThrow();

    assertThat(version.major()).isEqualTo(BigInteger.valueOf(major));
    assertThat(version.minor()).isEqualTo(BigInteger.valueOf(minor));
    assertThat(version.patch()).isEqualTo(BigInteger.valueOf(patch));
    assertThat(version.text()).isEqualTo(text);
    assertThat(version).hasToString(text);
  }

  static Stream<Arguments> validVersions() {
    return Stream.of(
        Arguments.of("v1.0.0", 1, 0, 0),
        Arguments.of("v2.0.0", 2, 0, 0),
        Arguments.of("v1.2.3", 1, 2, 3),
        Arguments.of("v10.20.30", 10, 20, 30),
        Arguments.of("v1.10.0", 1, 10, 0));
  }

  @ParameterizedTest(name = "[{index}] \"{0}\" is refused")
  @NullSource
  @ValueSource(
      strings = {
        "",
        " ",
        "1.0.0",
        "V1.0.0",
        "v1.0",
        "v1.0.0.0",
        "v1",
        "v1.0.",
        "v.0.0",
        "v01.0.0",
        "v1.00.0",
        "v1.0.00",
        "v0.1.0",
        "v0.0.0",
        "v1.0.0-rc1",
        "v1.0.0+build",
        "v-1.0.0",
        "v1.-1.0",
        "v+1.0.0",
        "v1.a.0",
        " v1.0.0",
        "v1.0.0 ",
        "v1.0.0\n",
        "v١.0.0"
      })
  @DisplayName(
      "Parse: a missing value, the two-part form and every other malformed form is refused")
  void aMalformedVersionIsRefused(String text) {
    assertThat(SpecVersion.parse(text)).isEmpty();
  }

  @Test
  @DisplayName("Parse: a version of 64 characters is accepted and one of 65 is refused")
  void theLengthLimitIs64Characters() {
    // "v1." + digits + ".0": pad the minor so the whole text is the length under test
    String sixtyFour = "v1." + "9".repeat(64 - "v1..0".length()) + ".0";
    String sixtyFive = "v1." + "9".repeat(65 - "v1..0".length()) + ".0";

    assertThat(sixtyFour).hasSize(64);
    assertThat(sixtyFive).hasSize(65);
    assertThat(SpecVersion.MAX_LENGTH).isEqualTo(64);
    assertThat(SpecVersion.parse(sixtyFour)).isPresent();
    assertThat(SpecVersion.parse(sixtyFive)).isEmpty();
  }

  @Test
  @DisplayName("Parse: a part longer than a long is read without overflow")
  void aPartLargerThanALongIsHeldWithoutOverflow() {
    String text = "v" + "9".repeat(30) + ".0.0";

    SpecVersion version = SpecVersion.parse(text).orElseThrow();

    assertThat(version.major()).isEqualTo(new BigInteger("9".repeat(30)));
    assertThat(version.text()).isEqualTo(text);
  }

  @Test
  @DisplayName("Compare: v1.10.0 is above v1.9.0, as numbers and not as text")
  void versionsAreComparedAsNumbersPartByPart() {
    SpecVersion nine = SpecVersion.parse("v1.9.0").orElseThrow();
    SpecVersion ten = SpecVersion.parse("v1.10.0").orElseThrow();

    assertThat(ten).isGreaterThan(nine);
    assertThat(nine).isLessThan(ten);
    assertThat("v1.10.0".compareTo("v1.9.0")).as("the text order says the opposite").isNegative();
  }

  @Test
  @DisplayName("Compare: the major counts before the minor and the minor before the patch")
  void theMajorCountsFirst() {
    SpecVersion oneNinetyNine = SpecVersion.parse("v1.99.99").orElseThrow();
    SpecVersion two = SpecVersion.parse("v2.0.0").orElseThrow();
    SpecVersion oneOneOne = SpecVersion.parse("v1.1.1").orElseThrow();
    SpecVersion oneTwoZero = SpecVersion.parse("v1.2.0").orElseThrow();

    assertThat(two).isGreaterThan(oneNinetyNine);
    assertThat(oneTwoZero).isGreaterThan(oneOneOne);
    assertThat(SpecVersion.parse("v1.1.10").orElseThrow())
        .isGreaterThan(SpecVersion.parse("v1.1.9").orElseThrow());
  }

  @Test
  @DisplayName("Compare: the same version is equal and compares as zero")
  void theSameVersionIsEqual() {
    SpecVersion first = SpecVersion.parse("v3.4.5").orElseThrow();
    SpecVersion second = SpecVersion.parse("v3.4.5").orElseThrow();

    assertThat(first).isEqualTo(second).hasSameHashCodeAs(second);
    assertThat(first.compareTo(second)).isZero();
  }
}

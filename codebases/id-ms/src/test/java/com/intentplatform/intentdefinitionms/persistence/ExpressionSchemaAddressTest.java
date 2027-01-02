package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.intentplatform.intentdefinitionms.config.ExpressionSchemaProperties;
import java.time.Duration;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Edge cases of the address test of ID MS specification section 3.5. */
class ExpressionSchemaAddressTest {

  private static final String PROJECT = ExpressionSchemaProperties.DEFAULT_PROJECT_URL;
  private static final String PROJECT_WITH_PORT =
      PROJECT.replace("git.example.com/", "git.example.com:443/");
  private static final String PASSING = address("box-migration", "2.0.0");

  private final ExpressionSchemaAddress test = new ExpressionSchemaAddress(PROJECT);

  private static String address(String schema, String version) {
    return PROJECT
        + "/-/raw/"
        + schema
        + "-v"
        + version
        + "/"
        + schema
        + "/"
        + schema
        + ".v"
        + version
        + ".expression.schema.json";
  }

  @ParameterizedTest(name = "accepts version {0}")
  @ValueSource(strings = {"0.0.0", "1.0.0", "10.20.30", "0.10.200", "2.0.0"})
  void acceptsThreeWholeNumbersWithoutLeadingZeros(String version) {
    assertThat(test.matches(address("box-migration", version))).isTrue();
  }

  @ParameterizedTest(name = "refuses version \"{0}\"")
  @ValueSource(
      strings = {
        "",
        "1",
        "1.0",
        "1.0.0.0",
        "v1.0.0",
        "01.0.0",
        "1.00.0",
        "1.0.01",
        "1.0.0-",
        "1.0.0-01",
        "1.0.0-alpha.01",
        "1.0.0-alpha..1",
        "1.0.0-alpha_1",
        "1.0.0-alpha",
        "1.0.0-alpha.1",
        "1.0.0-0",
        "1.0.0-0.3.7",
        "1.0.0-01a",
        "1.0.0-x-y-z.-",
        "1.0.0+001",
        "1.0.0+20130313144700",
        "1.0.0-beta+exp.sha.5114f85",
        "1.0.0+build-1",
        "1.0.0+",
        "1.0.0+a..b",
        "1.0.0+a+b",
        "1.0.0+a_b",
        "-1.0.0"
      })
  void refusesOtherVersions(String version) {
    assertThat(test.matches(address("box-migration", version))).isFalse();
  }

  @ParameterizedTest(name = "accepts schema name {0}")
  @ValueSource(strings = {"boxmigration", "box-migration", "a-v2", "0", "9-9", "-", "a--b"})
  void acceptsLowerCaseLettersDigitsAndHyphenInTheSchemaName(String schema) {
    assertThat(test.matches(address(schema, "1.0.0"))).isTrue();
  }

  @ParameterizedTest(name = "refuses schema name {0}")
  @ValueSource(strings = {"BoxMigration", "box_migration", "Box_Migration.2", "boxMigration", "B"})
  void refusesACapitalOrAnUnderscoreInTheSchemaName(String schema) {
    assertThat(test.matches(address(schema, "1.0.0"))).isFalse();
  }

  /** Punctuation that a URI path allows is still not a schema name character. */
  @ParameterizedTest(name = "refuses schema name holding {0}")
  @ValueSource(
      strings = {
        ".",
        "_",
        "~",
        "!",
        "$",
        "&",
        "'",
        "(",
        ")",
        "*",
        "+",
        ",",
        ";",
        "=",
        ":",
        "@",
        "-._~!$&'()*+,;=:@"
      })
  void refusesTheOtherPunctuationInTheSchemaName(String punctuation) {
    assertThat(test.matches(address("az09" + punctuation + "z", "1.0.0"))).isFalse();
  }

  /**
   * Code points that a URI cannot hold unencoded: controls, space, DEL, non-ASCII and the excluded
   * ASCII punctuation.
   */
  static IntStream illegalCodePoints() {
    return IntStream.concat(
        IntStream.rangeClosed(0x00, 0x20),
        IntStream.concat(
            "\"<>[]^`{|}".chars(),
            IntStream.of(0x7F, 0x80, 0x85, 0xA0, 0xE9, 0x2028, 0x4E2D, 0xFF41, 0x1F600)));
  }

  @ParameterizedTest(name = "refuses code point {0} in the schema name")
  @MethodSource("illegalCodePoints")
  void refusesACharacterIllegalInAUriInTheSchemaName(int codePoint) {
    String schema = "box" + Character.toString(codePoint) + "migration";

    assertThat(test.matches(address(schema, "1.0.0"))).isFalse();
  }

  @ParameterizedTest(name = "refuses code point {0} outside the schema name")
  @MethodSource("illegalCodePoints")
  void refusesACharacterIllegalInAUriElsewhere(int codePoint) {
    String illegal = Character.toString(codePoint);

    assertThat(
            Stream.of(
                illegal + PASSING,
                PASSING + illegal,
                PASSING.replace(".com", illegal + ".com"),
                PASSING.replace("/intents/", "/intents" + illegal + "/"),
                PASSING.replace("/-/raw/", "/-/raw" + illegal + "/"),
                address("box-migration", "1.0.0-a" + illegal + "b"),
                address("box-migration", "1.0.0+a" + illegal + "b"),
                PASSING.replace(".expression.", ".expression" + illegal + ".")))
        .noneMatch(test::matches);
  }

  static Stream<String> refusedAddresses() {
    return Stream.of(
        PASSING.replace("/box-migration/", "/Box-Migration/"),
        address("..", "1.0.0"),
        address(".", "1.0.0"),
        address("", "1.0.0"),
        address("box%5Fmigration", "1.0.0"),
        address("box\\migration", "1.0.0"),
        PASSING.replace(PROJECT, PROJECT.replace(".com/", ".com:8443/")),
        PASSING.replace(PROJECT, PROJECT.replace(".com/", ".com:80/")),
        PASSING.replace(PROJECT, PROJECT.replace(".com/", ".com:0443/")),
        PASSING.replace(PROJECT, PROJECT.replace(".com/", ".com:443443/")),
        PASSING.replace(PROJECT, PROJECT.replace(".com/", ".com:/")),
        PASSING.replace("/-/raw/", "//-/raw/"),
        PASSING + "?",
        PASSING + "#");
  }

  @ParameterizedTest(name = "refuses {0}")
  @MethodSource("refusedAddresses")
  void refuses(String address) {
    assertThat(test.matches(address)).isFalse();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void acceptsTheDefaultPortWrittenOrNot(boolean projectWrittenWithPort) {
    ExpressionSchemaAddress configured =
        new ExpressionSchemaAddress(projectWrittenWithPort ? PROJECT_WITH_PORT : PROJECT);

    assertThat(configured.matches(PASSING)).isTrue();
    assertThat(configured.matches(PASSING.replace(PROJECT, PROJECT_WITH_PORT))).isTrue();
  }

  static Stream<String> longAddresses() {
    int size = 1_000_000;
    return Stream.of(
        address("a".repeat(size), "1.0.0"),
        address("box", "1.0.0-" + "a.".repeat(size) + "a"),
        address("box", "1.0.0+" + "a.".repeat(size) + "!"),
        address("box", "1".repeat(size) + ".0.0"),
        address("box", "1.0.0-" + "0".repeat(size) + "!"),
        address("-v".repeat(size), "1.0.0"),
        PROJECT + "/-/raw/" + "/".repeat(size),
        PROJECT + "/-/raw/" + "a-v".repeat(size));
  }

  @ParameterizedTest(name = "[{index}] answers a very long address promptly")
  @MethodSource("longAddresses")
  void answersAVeryLongAddressPromptly(String address) {
    // Generous for a slow build agent; a backtracking pattern would take far longer or overflow.
    assertTimeoutPreemptively(Duration.ofSeconds(5), () -> test.matches(address));
  }
}

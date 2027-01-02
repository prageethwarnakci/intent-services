package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.xerial.snappy.Snappy;

/**
 * Guards the lz4-java and snappy-java pins in {@code pom.xml}. Both libraries arrive transitively
 * from kafka-clients, which declares older versions, so the version actually on the classpath is
 * asserted rather than the declared one.
 *
 * <p>The floors below are minimum fixed versions, not exact pins: the test passes at any version at
 * or above the floor. They therefore stay correct when the pom override is retired in favour of a
 * managed version at or above the floor. The test exists because the open findings are HIGH (7.3
 * and 7.5), below the {@code failBuildOnCVSS} gate of 9, so the dependency scan would not fail the
 * build if someone lowered a pin later.
 *
 * <p>lz4-java 1.11.3 and earlier carry CVE-2026-106451: the bundled JNI library is extracted to a
 * predictable file name in {@code java.io.tmpdir} without exclusive creation, so a local attacker
 * can win a race and have their native code loaded into the JVM. The fix shipped in 1.11.4, which
 * extracts to a random, exclusively created temp file. The same release clears CVE-2026-106449,
 * CVE-2026-106450, CVE-2026-106452 and CVE-2026-106453.
 *
 * <p>snappy-java below 1.1.10.10 carries CVE-2026-108104 (MEDIUM 6.3), and below 1.1.10.9 also
 * CVE-2026-108106 (HIGH 7.5) and CVE-2026-90559, CVE-2026-93451 and CVE-2026-93452. The floor is
 * 1.1.10.10, the first release that clears all five. Its version has four numeric segments, so the
 * comparison is numeric per segment: 1.1.10.10 is greater than 1.1.10.9, which a lexical comparison
 * would get wrong. The snappy-java jar carries no Maven {@code pom.properties}, so its version is
 * read from the {@code Implementation-Version} manifest attribute of the jar that served the class.
 *
 * <p>Only a plain dotted numeric version is compared. A qualified version, such as a release
 * candidate, a snapshot, a post-release suffix or any trailing text, is rejected rather than
 * compared, so a human must decide about it. The guard fails closed: it never treats a qualified
 * version as equal to the fixed release.
 */
class Lz4DependencyVersionTest {

  private static final int[] LZ4_MINIMUM = {1, 11, 4};
  private static final int[] SNAPPY_MINIMUM = {1, 1, 10, 10};
  private static final Pattern PLAIN_VERSION = Pattern.compile("\\d+(\\.\\d+)*");
  private static final String LZ4_POM_PROPERTIES =
      "/META-INF/maven/at.yawk.lz4/lz4-java/pom.properties";

  @Test
  void lz4JavaOnTheClasspathIsAtLeastTheCve2026106451Fix() throws IOException {
    String version = lz4JavaVersion();

    assertThat(compare(parse(version), LZ4_MINIMUM))
        .as("lz4-java %s on the classpath must be >= 1.11.4 (CVE-2026-106451)", version)
        .isGreaterThanOrEqualTo(0);
  }

  @Test
  void snappyJavaOnTheClasspathIsAtLeastTheCve2026108104Fix() {
    String version = snappyJavaVersion();

    assertThat(compare(parse(version), SNAPPY_MINIMUM))
        .as(
            "snappy-java %s on the classpath must be >= 1.1.10.10 (CVE-2026-108104,"
                + " CVE-2026-108106)",
            version)
        .isGreaterThanOrEqualTo(0);
  }

  /**
   * Proves the comparison itself, since the two tests above can only exercise the one version the
   * build resolves. Each row is a version below, at or above a floor, and a lexical comparison
   * would get several of them wrong.
   */
  @ParameterizedTest(name = "{0} against {1} compares as {2}")
  @CsvSource({
    "1.1.10.9, 1.1.10.10, -1",
    "1.1.10.10, 1.1.10.10, 0",
    "1.1.10.11, 1.1.10.10, 1",
    "1.1.10, 1.1.10.10, -1",
    "1.1.11, 1.1.10.10, 1",
    "1.1.10.7, 1.1.10.10, -1",
    "1.11.1, 1.11.4, -1",
    "1.11.3, 1.11.4, -1",
    "1.11.4, 1.11.4, 0",
    "1.11.10, 1.11.4, 1",
    "1.12.0, 1.11.4, 1",
    "1.2.0, 1.11.4, -1",
    "2.0.0, 1.11.4, 1",
    "1.11.4.1, 1.11.4, 1",
    "1.11, 1.11.4, -1"
  })
  void versionsAreComparedNumericallyPerSegment(String actual, String floor, int expectedSign) {
    assertThat(Integer.signum(compare(parse(actual), parse(floor)))).isEqualTo(expectedSign);
  }

  /**
   * Proves the parser fails closed. A prerelease, snapshot, post-release or otherwise qualified
   * version, text around the number and a malformed number are all rejected with a message that
   * names the offending version, never compared as if they were the fixed release.
   */
  @ParameterizedTest(name = "''{0}'' is rejected")
  @ValueSource(
      strings = {
        "1.11.4-rc1",
        "1.11.4-SNAPSHOT",
        "1.11.4garbage",
        "1.11.4-1",
        "1.11.4.RELEASE",
        "v1.11.4",
        "",
        "1..4"
      })
  void qualifiedOrMalformedVersionsAreRejected(String version) {
    assertThatThrownBy(() -> parse(version))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'" + version + "'")
        .hasMessageContaining("plain dotted numeric version");
  }

  private static String lz4JavaVersion() throws IOException {
    try (InputStream in = LZ4Factory.class.getResourceAsStream(LZ4_POM_PROPERTIES)) {
      assertThat(in).as("%s from the lz4-java jar", LZ4_POM_PROPERTIES).isNotNull();
      Properties properties = new Properties();
      properties.load(in);
      return properties.getProperty("version");
    }
  }

  private static String snappyJavaVersion() {
    String version = Snappy.class.getPackage().getImplementationVersion();
    assertThat(version)
        .as("Implementation-Version in the manifest of the snappy-java jar")
        .isNotNull();
    return version;
  }

  private static int[] parse(String version) {
    Matcher matcher = PLAIN_VERSION.matcher(String.valueOf(version));
    if (!matcher.matches()) {
      throw new IllegalArgumentException(
          "'"
              + version
              + "' is not a plain dotted numeric version; a qualified version is rejected so"
              + " that a human decides about it");
    }
    String[] segments = matcher.group().split("\\.");
    int[] numbers = new int[segments.length];
    for (int i = 0; i < segments.length; i++) {
      numbers[i] = Integer.parseInt(segments[i]);
    }
    return numbers;
  }

  private static int compare(int[] actual, int[] expected) {
    int length = Math.max(actual.length, expected.length);
    for (int i = 0; i < length; i++) {
      int diff = Integer.compare(segment(actual, i), segment(expected, i));
      if (diff != 0) {
        return diff;
      }
    }
    return 0;
  }

  private static int segment(int[] version, int index) {
    return index < version.length ? version[index] : 0;
  }
}

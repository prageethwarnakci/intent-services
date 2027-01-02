package com.intentplatform.intentcontrollerms.authorization;

import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.runnerFor;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.OFF_FILE;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.fileWithGroup;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.header;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.load;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.sha256Hex;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.utf8;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.write;
import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Policy version tests (OpenSpec change {@code ic-ms-group-authorization-build}, task 2.2;
 * capability {@code ic-ms-group-rules-file}, requirement "The policy version is the hash of the
 * file bytes"; ADR-021 section 6.2 "Policy version"; IC-AC-036): the {@code sha256} of the file
 * bytes as mounted is the policy version, is logged at start-up and is exposed as the info metric
 * {@code ic_ms_group_authorization_policy_info} with the tag {@code hash}.
 */
class GroupPolicyVersionTest {

  private static final String METRIC = "ic_ms_group_authorization_policy_info";

  /** {@code shasum -a 256} of {@link GroupRulesFixtures#OFF_FILE}, computed outside this code. */
  private static final String OFF_FILE_SHA256 =
      "b020ac79911636ebcd85223bc4bae9dc720dfc6d6b989bf4120422f3e3e9b23d";

  /** The same file with one newline added at the end. */
  private static final String OFF_FILE_PLUS_NEWLINE_SHA256 =
      "969956d8792fc9c32ae4ea60e9cfa31803e03c334ff25a93aea8b63232b81981";

  private static Double infoValue(MeterRegistry registry, String hash) {
    Gauge gauge = registry.find(METRIC).tag("hash", hash).gauge();
    return gauge == null ? null : gauge.value();
  }

  // ---- the version is the sha256 of the file bytes ---------------------------------------------

  @Test
  @DisplayName(
      "Policy version: is the sha256 of the file bytes, matching an independent computation")
  void theVersionIsTheSha256OfTheFileBytes() {
    assertThat(load(OFF_FILE).policyVersion()).isEqualTo(OFF_FILE_SHA256);
    assertThat(load(OFF_FILE + "\n").policyVersion()).isEqualTo(OFF_FILE_PLUS_NEWLINE_SHA256);
  }

  @Test
  @DisplayName("Policy version: is 64 lower-case hexadecimal characters with no prefix")
  void theVersionIsSixtyFourLowerCaseHexCharacters() {
    assertThat(load(OFF_FILE).policyVersion()).matches("[0-9a-f]{64}");
    assertThat(load(fileWithGroup("g1", "roles: [busops]")).policyVersion())
        .matches("[0-9a-f]{64}");
  }

  @Test
  @DisplayName("Policy version: is the hash of the bytes as mounted, not of the parsed content")
  void theVersionIsTheHashOfTheBytesNotOfTheContent() {
    String reordered = "unconfiguredDefault: coarse-only\nmode: off\n";
    String commented = OFF_FILE + "# a comment changes the bytes and not the rules\n";

    assertThat(load(reordered).policyVersion()).isEqualTo(sha256Hex(utf8(reordered)));
    assertThat(load(reordered).policyVersion()).isNotEqualTo(load(OFF_FILE).policyVersion());
    assertThat(load(commented).policyVersion()).isEqualTo(sha256Hex(utf8(commented)));
    assertThat(load(commented).policyVersion()).isNotEqualTo(load(OFF_FILE).policyVersion());
  }

  @Test
  @DisplayName("Policy version: equal bytes give equal versions, from memory and from two paths")
  void equalBytesGiveEqualVersions(@TempDir Path directory) {
    Path first = write(directory, "first.yaml", OFF_FILE);
    Path second = write(directory, "second.yaml", OFF_FILE);

    assertThat(load(OFF_FILE).policyVersion()).isEqualTo(load(OFF_FILE).policyVersion());
    assertThat(GroupRulesLoader.load(first).policyVersion())
        .isEqualTo(GroupRulesLoader.load(second).policyVersion())
        .isEqualTo(OFF_FILE_SHA256);
  }

  static Stream<Arguments> oneByteChanges() {
    String base = fileWithGroup("g1", "roles: [busops]\nspecifications: [hospital-slice]");
    return Stream.of(
        Arguments.of("a byte appended", base, base + "\n"),
        Arguments.of("a byte prepended", base, "\n" + base),
        Arguments.of("a byte inserted", base, base.replace("mode: observe", "mode:  observe")),
        Arguments.of("a byte replaced in the group id", base, base.replace("g1", "g2")),
        Arguments.of(
            "a byte replaced in a key", base, base.replace("hospital-slice", "hospital-slicf")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("oneByteChanges")
  @DisplayName("Policy version: a one-byte change gives a different version")
  void aOneByteChangeGivesADifferentVersion(String name, String before, String after) {
    assertThat(utf8(after).length - utf8(before).length).isBetween(-1, 1);

    assertThat(load(after).policyVersion()).isNotEqualTo(load(before).policyVersion());
  }

  // ---- the info metric -------------------------------------------------------------------------

  @Test
  @DisplayName("Policy version metric: ic_ms_group_authorization_policy_info{hash} is 1")
  void theInfoMetricCarriesTheHashAndIsOne() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    GroupPolicy policy = load(OFF_FILE);

    new GroupPolicyMetrics(registry, policy);

    assertThat(GroupPolicyMetrics.POLICY_INFO_METRIC).isEqualTo(METRIC);
    assertThat(infoValue(registry, OFF_FILE_SHA256)).isEqualTo(1.0);
  }

  @Test
  @DisplayName("Policy version metric: reports exactly one series, for the loaded hash only")
  void theInfoMetricReportsOnlyTheLoadedHash() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    new GroupPolicyMetrics(registry, load(OFF_FILE));

    assertThat(registry.find(METRIC).meters()).hasSize(1);
    assertThat(infoValue(registry, OFF_FILE_PLUS_NEWLINE_SHA256)).isNull();
    assertThat(infoValue(registry, "")).isNull();
  }

  @Test
  @DisplayName("Policy version metric: two policies from different bytes report different hashes")
  void twoPoliciesFromDifferentBytesReportDifferentHashes() {
    SimpleMeterRegistry first = new SimpleMeterRegistry();
    SimpleMeterRegistry second = new SimpleMeterRegistry();

    new GroupPolicyMetrics(first, load(OFF_FILE));
    new GroupPolicyMetrics(second, load(header("enforce", "deny")));

    assertThat(infoValue(first, OFF_FILE_SHA256)).isEqualTo(1.0);
    assertThat(infoValue(second, OFF_FILE_SHA256)).isNull();
    assertThat(infoValue(second, sha256Hex(utf8(header("enforce", "deny"))))).isEqualTo(1.0);
  }

  // ---- logged and exposed at start-up ----------------------------------------------------------

  @Test
  @DisplayName("Policy version at start-up: the bean, the log and the metric all carry the hash")
  void atStartUpTheBeanTheLogAndTheMetricAllCarryTheHash(@TempDir Path directory) {
    byte[] content = utf8(header("observe", "deny"));
    Path file = write(directory, "rules.yaml", content);
    String expected = sha256Hex(content);

    try (GroupAuthorizationLogCapture logs = new GroupAuthorizationLogCapture()) {
      runnerFor(file)
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBean(GroupPolicy.class).policyVersion()).isEqualTo(expected);
                assertThat(infoValue(context.getBean(MeterRegistry.class), expected))
                    .isEqualTo(1.0);
              });

      assertThat(logs.messages()).anyMatch(message -> message.contains(expected));
    }
  }

  @Test
  @DisplayName("Policy version at start-up: two pods started with the same bytes report one hash")
  void twoPodsStartedWithTheSameBytesReportOneHash(@TempDir Path directory) {
    Path first = write(directory, "pod-a-rules.yaml", OFF_FILE);
    Path second = write(directory, "pod-b-rules.yaml", OFF_FILE);
    String[] reported = new String[2];

    runnerFor(first)
        .run(context -> reported[0] = context.getBean(GroupPolicy.class).policyVersion());
    runnerFor(second)
        .run(context -> reported[1] = context.getBean(GroupPolicy.class).policyVersion());

    assertThat(reported[0]).isNotNull().isEqualTo(reported[1]).isEqualTo(OFF_FILE_SHA256);
  }

  @Test
  @DisplayName("Policy version at start-up: bytes differing by one report a different hash")
  void bytesDifferingByOneReportADifferentHash(@TempDir Path directory) {
    Path first = write(directory, "pod-a-rules.yaml", OFF_FILE);
    Path second = write(directory, "pod-b-rules.yaml", OFF_FILE + "\n");

    runnerFor(first)
        .run(
            context -> {
              MeterRegistry registry = context.getBean(MeterRegistry.class);
              assertThat(infoValue(registry, OFF_FILE_SHA256)).isEqualTo(1.0);
              assertThat(infoValue(registry, OFF_FILE_PLUS_NEWLINE_SHA256)).isNull();
            });
    runnerFor(second)
        .run(
            context -> {
              MeterRegistry registry = context.getBean(MeterRegistry.class);
              assertThat(infoValue(registry, OFF_FILE_PLUS_NEWLINE_SHA256)).isEqualTo(1.0);
              assertThat(infoValue(registry, OFF_FILE_SHA256)).isNull();
            });
  }
}

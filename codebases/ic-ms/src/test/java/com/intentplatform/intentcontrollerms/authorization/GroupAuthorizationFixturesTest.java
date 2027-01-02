package com.intentplatform.intentcontrollerms.authorization;

import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.causeOfType;
import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.runnerFor;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.sha256Hex;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentcontrollerms.authorization.GroupPolicy.Entry;
import com.intentplatform.intentcontrollerms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentcontrollerms.authorization.GroupPolicy.Role;
import com.intentplatform.intentcontrollerms.authorization.GroupPolicy.UnconfiguredDefault;
import com.intentplatform.intentcontrollerms.authorization.support.GroupAuthorizationFixtures.Fixture;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * IC MS reads the rules files it shares with ID MS and reports the same {@code sha256} for them
 * (OpenSpec change {@code ic-ms-group-authorization-build}, task 2.2; capability {@code
 * ic-ms-group-rules-file}, scenario "Equal to ID MS"; IC-AC-036: "it logs and exposes the same
 * sha256 as ID MS for the same values").
 *
 * <p>The shared fixtures are the committed chart fixtures: the two files both chart validators
 * compare a rendered {@code rules.yaml} with. Their {@code sha256} is pinned here as two full
 * literals. The ID MS tests do not pin these two values themselves (ID MS hashes the fixture
 * resources of its own test tree), so the pin lives in this module, and a change of a shared file
 * fails here as well as in both validators.
 */
class GroupAuthorizationFixturesTest {

  /** {@code sha256sum rules-no-values.yaml}: the file both charts render with no values. */
  private static final String NO_VALUES_SHA256 =
      "14d3983e72e3cafcbc5ebc2514015b27f7de6db1c7b72fe85ba374ca03331e36";

  /** {@code sha256sum rules-sample-values.yaml}: the file both charts render for sample values. */
  private static final String SAMPLE_VALUES_SHA256 =
      "c9ecf9e93d784c3ea794f0129119282453bdeb6ac3aab26c41c86f28021e66ed";

  private static final String METRIC = "ic_ms_group_authorization_policy_info";

  private static Double infoValue(MeterRegistry registry, String hash) {
    Gauge gauge = registry.find(METRIC).tag("hash", hash).gauge();
    return gauge == null ? null : gauge.value();
  }

  // ---- the pins themselves ---------------------------------------------------------------------

  @Test
  @DisplayName("Fixtures: the two committed files hash to the pinned values")
  void theCommittedFilesHashToThePinnedValues() {
    assertThat(sha256Hex(Fixture.NO_VALUES.bytes())).isEqualTo(NO_VALUES_SHA256);
    assertThat(sha256Hex(Fixture.SAMPLE_VALUES.bytes())).isEqualTo(SAMPLE_VALUES_SHA256);
    assertThat(Fixture.NO_VALUES.pinnedSha256()).isEqualTo(NO_VALUES_SHA256);
    assertThat(Fixture.SAMPLE_VALUES.pinnedSha256()).isEqualTo(SAMPLE_VALUES_SHA256);
    assertThat(Fixture.NO_VALUES.sha256()).isEqualTo(NO_VALUES_SHA256);
    assertThat(Fixture.SAMPLE_VALUES.sha256()).isEqualTo(SAMPLE_VALUES_SHA256);
  }

  @Test
  @DisplayName("Fixtures: the pins are full 64-character values and differ from each other")
  void thePinsAreFullAndDistinct() {
    assertThat(NO_VALUES_SHA256).matches("[0-9a-f]{64}").startsWith("14d3983e");
    assertThat(SAMPLE_VALUES_SHA256).matches("[0-9a-f]{64}").startsWith("c9ecf9e9");
    assertThat(NO_VALUES_SHA256).isNotEqualTo(SAMPLE_VALUES_SHA256);
  }

  @Test
  @DisplayName("Fixtures: the files are read in place from the shared chart fixture directory")
  void theFilesAreReadInPlaceFromTheSharedDirectory() {
    for (Fixture fixture : Fixture.values()) {
      Path path = fixture.path().toAbsolutePath().normalize();

      assertThat(path).as(fixture.name()).isRegularFile();
      assertThat(path.toString().replace('\\', '/'))
          .as("%s must be the shared file, not a copy under codebases", fixture.name())
          .endsWith("/sdd/validation/fixtures/id-ms-chart/" + fixture.fileName())
          .doesNotContain("/codebases/");
    }
  }

  @Test
  @DisplayName("Fixtures: the pin fails for an edited file (negative case of the pin)")
  void anEditedFileDoesNotHashToThePin() {
    byte[] edited = Fixture.NO_VALUES.bytes().clone();
    edited[edited.length - 1] = ' ';

    assertThat(sha256Hex(edited)).isNotEqualTo(NO_VALUES_SHA256);
    assertThat(sha256Hex(Fixture.NO_VALUES.bytes())).isNotEqualTo(SAMPLE_VALUES_SHA256);
  }

  // ---- the loader reports the pinned hash ------------------------------------------------------

  @ParameterizedTest(name = "{0}")
  @EnumSource(Fixture.class)
  @DisplayName("Fixtures: the loader's policy version is the pinned sha256 of each shared file")
  void theLoadersPolicyVersionIsThePinnedSha256(Fixture fixture) {
    GroupPolicy policy = GroupRulesLoader.load(fixture.bytes());
    GroupPolicy fromPath = GroupRulesLoader.load(fixture.path());

    assertThat(policy.policyVersion()).isEqualTo(fixture.pinnedSha256());
    assertThat(fromPath.policyVersion()).isEqualTo(fixture.pinnedSha256());
  }

  @Test
  @DisplayName("Fixtures: the two files give different versions")
  void theTwoFilesGiveDifferentVersions() {
    assertThat(GroupRulesLoader.load(Fixture.NO_VALUES.bytes()).policyVersion())
        .isNotEqualTo(GroupRulesLoader.load(Fixture.SAMPLE_VALUES.bytes()).policyVersion());
  }

  // ---- what the shared files mean in IC MS -----------------------------------------------------

  @Test
  @DisplayName("Fixtures: the no-values file is mode off with unconfiguredDefault coarse-only")
  void theNoValuesFileIsModeOff() {
    GroupPolicy policy = GroupRulesLoader.load(Fixture.NO_VALUES.bytes());

    assertThat(policy.mode()).isEqualTo(Mode.OFF);
    assertThat(policy.unconfiguredDefault()).isEqualTo(UnconfiguredDefault.COARSE_ONLY);
    assertThat(policy.resolve("group1")).isEmpty();
  }

  @Test
  @DisplayName("Fixtures: the sample file loads, platform group included, with every entry intact")
  void theSampleFileLoadsWithEveryEntryIntact() {
    GroupPolicy policy = GroupRulesLoader.load(Fixture.SAMPLE_VALUES.bytes());

    assertThat(policy.mode()).isEqualTo(Mode.ENFORCE);
    assertThat(policy.unconfiguredDefault()).isEqualTo(UnconfiguredDefault.DENY);

    Entry group1 = policy.resolve("group1").orElseThrow();
    assertThat(group1.roles()).isEqualTo(Set.of(Role.BUSOPS, Role.DEVOPS));
    assertThat(group1.intents()).containsExactly("hospital-slice");
    assertThat(group1.specifications()).containsExactly("hospital-slice");
    assertThat(group1.platform()).isFalse();

    Entry governance = policy.resolve("slice-governance").orElseThrow();
    assertThat(governance.roles()).isEqualTo(Set.of(Role.DEVOPS));
    assertThat(governance.specifications()).containsExactly("hospital-slice", "campus-wifi");
    assertThat(governance.intents()).isEmpty();

    Entry platform = policy.resolve("platform-ic-ms").orElseThrow();
    assertThat(platform.platform()).isTrue();
    assertThat(platform.roles()).isEqualTo(Set.of(Role.DEVOPS));
    assertThat(platform.specifications()).containsExactly("*");
    assertThat(platform.peerIdentities()).containsExactly("ic-ms");
  }

  @Test
  @DisplayName("Fixtures: the sample file with a second peer name is refused, naming the group")
  void theSampleFileWithASecondPeerNameIsRefused() {
    String text = new String(Fixture.SAMPLE_VALUES.bytes(), StandardCharsets.UTF_8);
    String twoNames = text.replace("    - ic-ms\n", "    - ic-ms\n    - another-service\n");
    assertThat(twoNames).isNotEqualTo(text);

    assertThatThrownBy(() -> GroupRulesLoader.load(twoNames.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("platform-ic-ms")
        .hasMessageContaining("peerIdentities");
  }

  // ---- at start-up -----------------------------------------------------------------------------

  @ParameterizedTest(name = "{0}")
  @EnumSource(Fixture.class)
  @DisplayName("Fixtures: IC MS starts on each shared file and reports the pinned hash")
  void icMsStartsOnEachSharedFileAndReportsThePinnedHash(Fixture fixture, @TempDir Path directory)
      throws Exception {
    // The mounted file is the ConfigMap key rules.yaml: the same bytes under that name.
    Path mounted = Files.write(directory.resolve("rules.yaml"), fixture.bytes());

    try (GroupAuthorizationLogCapture logs = new GroupAuthorizationLogCapture()) {
      runnerFor(mounted)
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBean(GroupPolicy.class).policyVersion())
                    .isEqualTo(fixture.pinnedSha256());
                assertThat(infoValue(context.getBean(MeterRegistry.class), fixture.pinnedSha256()))
                    .isEqualTo(1.0);
              });

      assertThat(logs.messages())
          .anyMatch(
              message ->
                  message.matches(
                      "(?s).*sha256[ :=]+" + fixture.pinnedSha256() + "(?![0-9a-f]).*"));
    }
  }

  @Test
  @DisplayName("Fixtures: a sample file refused at start-up names the defect and logs no hash")
  void aRefusedFileNamesTheDefectAndLogsNoHash(@TempDir Path directory) throws Exception {
    String broken =
        new String(Fixture.SAMPLE_VALUES.bytes(), StandardCharsets.UTF_8)
            .replace("- busops", "- no-such-role");
    Path mounted = Files.writeString(directory.resolve("rules.yaml"), broken);

    try (GroupAuthorizationLogCapture logs = new GroupAuthorizationLogCapture()) {
      runnerFor(mounted)
          .run(
              context -> {
                assertThat(context).hasFailed();
                InvalidGroupRulesException refusal =
                    causeOfType(context.getStartupFailure(), InvalidGroupRulesException.class)
                        .orElseThrow();
                assertThat(refusal)
                    .hasMessageContaining("group1")
                    .hasMessageContaining("no-such-role");
              });

      assertThat(logs.messages())
          .noneMatch(message -> message.contains(Fixture.SAMPLE_VALUES.pinnedSha256()));
      assertThat(logs.messages())
          .noneMatch(
              message -> message.contains(sha256Hex(broken.getBytes(StandardCharsets.UTF_8))));
    }
  }
}

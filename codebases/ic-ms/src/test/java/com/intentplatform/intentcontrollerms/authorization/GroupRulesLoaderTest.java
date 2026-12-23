package com.intentplatform.intentcontrollerms.authorization;

import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.ADR_SAMPLE;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.OFF_FILE;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.fileWithGroup;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.fileWithPlatformEntry;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.fileWithPlatformEntryWithoutPeerIdentities;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.fileWithQuotedGroup;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.header;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.load;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.utf8;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.write;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.intentplatform.intentcontrollerms.authorization.GroupPolicy.Entry;
import com.intentplatform.intentcontrollerms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentcontrollerms.authorization.GroupPolicy.Role;
import com.intentplatform.intentcontrollerms.authorization.GroupPolicy.UnconfiguredDefault;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Rules loader unit tests (OpenSpec change {@code ic-ms-group-authorization-build}, task 2.1;
 * ADR-021 sections 6.2 to 6.4; IC MS specification 26.2 "Configuration"; IC-AC-036). Production
 * type under test: {@link GroupRulesLoader}. Each behaviour has a positive and a negative case.
 *
 * <p>An invalid file is an {@link InvalidGroupRulesException} whose message names the defect: the
 * offending key or value and, inside a group entry, the group id.
 *
 * <p>IC MS has no peer-identity source: a platform entry loads only with exactly one {@code
 * peerIdentities} name, so the loader takes no source argument.
 */
class GroupRulesLoaderTest {

  /** The one ServiceAccount name a platform entry may list in IC MS. */
  private static final String PEER = "ic-ms";

  // ---- a valid file in each mode ---------------------------------------------------------------

  @ParameterizedTest(name = "mode {0} loads as {1}")
  @CsvSource({"off,OFF", "observe,OBSERVE", "enforce,ENFORCE"})
  @DisplayName("Rules file: a valid file loads in each mode")
  void aValidFileInEachModeLoads(String written, Mode expected) {
    GroupPolicy policy =
        load(
            header(written, "coarse-only")
                + "groups:\n  group1:\n    roles: [busops]\n    specifications: [hospital-slice]\n");

    assertThat(policy.mode()).isEqualTo(expected);
    assertThat(policy.unconfiguredDefault()).isEqualTo(UnconfiguredDefault.COARSE_ONLY);
    assertThat(policy.resolve("group1")).isPresent();
  }

  @ParameterizedTest(name = "unconfiguredDefault {0} loads as {1}")
  @CsvSource({"coarse-only,COARSE_ONLY", "deny,DENY"})
  @DisplayName("Rules file: both unconfigured defaults load")
  void bothUnconfiguredDefaultsLoad(String written, UnconfiguredDefault expected) {
    assertThat(load(header("observe", written)).unconfiguredDefault()).isEqualTo(expected);
  }

  @ParameterizedTest(name = "mode written as [{0}]")
  @ValueSource(strings = {"off", "\"off\"", "'off'"})
  @DisplayName("Rules file: the file the chart renders without values is mode off, however quoted")
  void theChartDefaultFileIsModeOffWhateverTheQuoting(String spelling) {
    // YAML 1.1 reads an unquoted off as a boolean; the rules file means the text off.
    GroupPolicy policy = load("mode: " + spelling + "\nunconfiguredDefault: coarse-only\n");

    assertThat(policy.mode()).isEqualTo(Mode.OFF);
    assertThat(policy.unconfiguredDefault()).isEqualTo(UnconfiguredDefault.COARSE_ONLY);
    assertThat(policy.resolve("anything")).isEmpty();
  }

  @Test
  @DisplayName("Rules file: an empty groups map is a valid file with no groups")
  void anEmptyGroupsMapLoads() {
    GroupPolicy policy = load(OFF_FILE + "groups: {}\n");

    assertThat(policy.mode()).isEqualTo(Mode.OFF);
    assertThat(policy.resolve("group1")).isEmpty();
  }

  @Test
  @DisplayName("Rules file: the example of ADR-021 section 6.4 loads with every entry intact")
  void theAdrSampleFileLoadsWithEveryEntryIntact() {
    GroupPolicy policy = load(ADR_SAMPLE);

    assertThat(policy.mode()).isEqualTo(Mode.ENFORCE);
    Entry group1 = policy.resolve("group1").orElseThrow();
    assertThat(group1.groupId()).isEqualTo("group1");
    assertThat(group1.roles()).containsExactly(Role.BUSOPS);
    assertThat(group1.specifications()).containsExactly("hospital-slice");
    assertThat(group1.intents()).containsExactly("hospital-slice");
    assertThat(group1.platform()).isFalse();
    assertThat(group1.peerIdentities()).isEmpty();

    Entry runtime = policy.resolve("campus-runtime").orElseThrow();
    assertThat(runtime.roles()).containsExactlyInAnyOrder(Role.BUSOPS, Role.DEVOPS);
    assertThat(runtime.specifications()).isEmpty();
    assertThat(runtime.intents()).containsExactly("hospital-slice", "campus-wifi");

    Entry governance = policy.resolve("slice-governance").orElseThrow();
    assertThat(governance.roles()).containsExactly(Role.DEVOPS);
    assertThat(governance.specifications()).containsExactly("hospital-slice", "campus-wifi");
    assertThat(governance.intents()).isEmpty();

    Entry observer = policy.resolve("event-observer").orElseThrow();
    assertThat(observer.roles()).containsExactly(Role.HUBOPS);
    assertThat(observer.specifications()).isEmpty();
    assertThat(observer.intents()).isEmpty();

    Entry platform = policy.resolve("platform").orElseThrow();
    assertThat(platform.platform()).isTrue();
    assertThat(platform.roles()).containsExactly(Role.DEVOPS);
    assertThat(platform.specifications()).containsExactly("*");
    assertThat(platform.peerIdentities()).containsExactly(PEER);
  }

  @Test
  @DisplayName("Rules file: the shape the chart renders (sorted keys, block lists) loads")
  void theFileInTheShapeTheChartRendersLoads() {
    String rendered =
        """
        groups:
          event-observer:
            roles:
            - hubops
          group1:
            intents:
            - hospital-slice
            roles:
            - busops
            specifications:
            - hospital-slice
          platform:
            peerIdentities:
            - ic-ms
            platform: true
            roles:
            - devops
            specifications:
            - '*'
        mode: observe
        unconfiguredDefault: coarse-only
        """;

    GroupPolicy policy = load(rendered);

    assertThat(policy.mode()).isEqualTo(Mode.OBSERVE);
    assertThat(policy.resolve("event-observer").orElseThrow().roles()).containsExactly(Role.HUBOPS);
    assertThat(policy.resolve("group1").orElseThrow().specifications())
        .containsExactly("hospital-slice");
    assertThat(policy.resolve("platform").orElseThrow().specifications()).containsExactly("*");
  }

  @Test
  @DisplayName("Rules file: an omitted list and an empty list both mean no keys")
  void anOmittedAndAnEmptyListBothMeanNoKeys() {
    GroupPolicy policy =
        load(
            header("observe", "deny")
                + "groups:\n"
                + "  omitted:\n    roles: [busops]\n"
                + "  emptied:\n    roles: [busops]\n    specifications: []\n    intents: []\n");

    for (String id : List.of("omitted", "emptied")) {
      Entry entry = policy.resolve(id).orElseThrow();
      assertThat(entry.specifications()).as(id).isEmpty();
      assertThat(entry.intents()).as(id).isEmpty();
      assertThat(entry.peerIdentities()).as(id).isEmpty();
      assertThat(entry.platform()).as(id).isFalse();
    }
  }

  @Test
  @DisplayName("Rules file: platform false is an ordinary entry")
  void platformFalseIsAnOrdinaryEntry() {
    GroupPolicy policy =
        load(fileWithGroup("g1", "platform: false\nroles: [devops]\nspecifications: [a]"));

    assertThat(policy.resolve("g1").orElseThrow().platform()).isFalse();
  }

  @ParameterizedTest(name = "group id [{0}]")
  @MethodSource("idsInTheHeaderSyntax")
  @DisplayName("Rules file: group ids in the header syntax load, at its edges")
  void groupIdsInTheHeaderSyntaxLoad(String groupId) {
    assertThat(groupId.length()).isBetween(2, 128);

    GroupPolicy policy = load(fileWithQuotedGroup(groupId, "roles: [busops]"));

    assertThat(policy.resolve(groupId).orElseThrow().groupId()).isEqualTo(groupId);
  }

  static Stream<String> idsInTheHeaderSyntax() {
    return Stream.of("ab", "a1", "0a", "a.b_c-d", "12345", "x".repeat(128));
  }

  @Test
  @DisplayName("Rules file: keys are compared exactly, so keys differing by case are two keys")
  void keysDifferingByCaseAreTwoKeys() {
    GroupPolicy policy =
        load(fileWithGroup("g1", "roles: [busops]\nspecifications: [Spec, spec]\nintents: [A, a]"));

    Entry entry = policy.resolve("g1").orElseThrow();
    assertThat(entry.specifications()).containsExactly("Spec", "spec");
    assertThat(entry.intents()).containsExactly("A", "a");
  }

  @Test
  @DisplayName("Rules file: exactly 1000 group entries load")
  void exactlyOneThousandGroupEntriesLoad() {
    GroupPolicy policy = load(manyGroups(GroupRulesLoader.MAX_GROUPS));

    assertThat(policy.resolve("g0000")).isPresent();
    assertThat(policy.resolve("g0999")).isPresent();
  }

  @ParameterizedTest(name = "list {0}")
  @ValueSource(strings = {"specifications", "intents"})
  @DisplayName("Rules file: exactly 1000 keys in a list load")
  void exactlyOneThousandKeysInAListLoad(String list) {
    GroupPolicy policy = load(manyKeys(list, GroupRulesLoader.MAX_KEYS_PER_LIST));

    Entry entry = policy.resolve("g1").orElseThrow();
    List<String> keys = list.equals("specifications") ? entry.specifications() : entry.intents();
    assertThat(keys).hasSize(1000).startsWith("k0").endsWith("k999");
  }

  @Test
  @DisplayName("Rules file: a platform entry with one peerIdentities name holds the wildcard alone")
  void aPlatformEntryWithOnePeerIdentityHoldsTheWildcardAlone() {
    GroupPolicy policy =
        load(
            fileWithGroup(
                "mesh-lookup",
                "platform: true\n"
                    + "roles: [devops]\n"
                    + "specifications: ['*']\n"
                    + "intents: ['*']\n"
                    + "peerIdentities: ["
                    + PEER
                    + "]"));

    Entry entry = policy.resolve("mesh-lookup").orElseThrow();
    assertThat(entry.platform()).isTrue();
    assertThat(entry.specifications()).containsExactly("*");
    assertThat(entry.intents()).containsExactly("*");
    assertThat(entry.peerIdentities()).containsExactly(PEER);
  }

  @Test
  @DisplayName("Rules file: a platform entry with exactly one peerIdentities name loads")
  void aPlatformEntryWithExactlyOnePeerIdentityLoads() {
    GroupPolicy policy = load(fileWithPlatformEntry("[ic-ms]"));

    Entry entry = policy.resolve("mesh-lookup").orElseThrow();
    assertThat(entry.platform()).isTrue();
    assertThat(entry.peerIdentities()).containsExactly("ic-ms");
    assertThat(entry.specifications()).containsExactly("*");
  }

  @Test
  @DisplayName("Rules file: the one name is held as written, in block style as well as flow style")
  void theOnePeerIdentityNameIsHeldAsWrittenInBlockStyle() {
    GroupPolicy policy =
        load(
            fileWithGroup(
                "mesh-lookup",
                "platform: true\nroles: [devops]\nspecifications: ['*']\npeerIdentities:\n  - ic-ms"));

    assertThat(policy.resolve("mesh-lookup").orElseThrow().peerIdentities())
        .containsExactly("ic-ms");
  }

  @Test
  @DisplayName("Rules file: the policy is immutable")
  void thePolicyIsImmutable() {
    Entry entry = load(ADR_SAMPLE).resolve("platform").orElseThrow();

    assertThatThrownBy(() -> entry.roles().add(Role.HUBOPS))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> entry.specifications().add("x"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> entry.intents().add("x"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> entry.peerIdentities().add("x"))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  // ---- the group id is matched on its lower-case form ------------------------------------------

  @ParameterizedTest(name = "received [{0}]")
  @ValueSource(strings = {"Group1", "GROUP1", "group1", "gRoUp1"})
  @DisplayName("Group id: an upper-case received value resolves the lower-case entry")
  void aReceivedValueResolvesTheLowerCaseEntry(String received) {
    GroupPolicy policy = load(fileWithGroup("group1", "roles: [busops]"));

    Entry entry = policy.resolve(received).orElseThrow();

    // The entry keeps its lower-case id; recording the id as received is the audit's job.
    assertThat(entry.groupId()).isEqualTo("group1");
  }

  @ParameterizedTest(name = "received [{0}]")
  @ValueSource(strings = {"group2", "Group", "group11", "", "grou p1"})
  @DisplayName("Group id: a received value with no entry resolves nothing")
  void aReceivedValueWithNoEntryResolvesNothing(String received) {
    GroupPolicy policy = load(fileWithGroup("group1", "roles: [busops]"));

    assertThat(policy.resolve(received)).isEmpty();
  }

  @Test
  @DisplayName("Group id: the lower-casing does not depend on the default locale")
  void theLookupDoesNotDependOnTheDefaultLocale() {
    GroupPolicy policy = load(fileWithGroup("iot-gateway", "roles: [busops]"));
    Locale previous = Locale.getDefault();
    try {
      // In Turkish the lower-case of I is a dotless i unless the lower-casing names Locale.ROOT.
      Locale.setDefault(Locale.forLanguageTag("tr-TR"));

      assertThat(policy.resolve("IOT-GATEWAY")).isPresent();
    } finally {
      Locale.setDefault(previous);
    }
  }

  // ---- each invalid file is refused, naming the defect -----------------------------------------

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidFiles")
  @DisplayName("Rules file: an invalid file is refused and the message names the defect")
  void anInvalidFileIsRefusedNamingTheDefect(String name, String yaml, List<String> fragments) {
    assertThatThrownBy(() -> load(yaml))
        .isInstanceOf(InvalidGroupRulesException.class)
        .satisfies(
            failure ->
                fragments.forEach(fragment -> assertThat(failure.getMessage()).contains(fragment)));
  }

  static Stream<Arguments> invalidFiles() {
    String header = header("observe", "coarse-only");
    Stream.Builder<Arguments> cases = Stream.builder();

    // unknown key at every level, case-sensitively
    cases.add(bad("unknown top-level key", header + "unexpected: 1\n", "unexpected"));
    cases.add(bad("top-level key differing from mode by case", header + "Mode: enforce\n", "Mode"));
    cases.add(
        bad("top-level key differing from groups by case", header + "Groups: {}\n", "Groups"));
    cases.add(
        bad(
            "unknown key in a group entry",
            fileWithGroup("g1", "roles: [busops]\nowner: team-a"),
            "g1",
            "owner"));
    cases.add(
        bad(
            "group key differing from roles by case",
            fileWithGroup("g1", "roles: [busops]\nRoles: [devops]"),
            "g1",
            "Roles"));
    cases.add(
        bad(
            "group key differing from specifications by case",
            fileWithGroup("g1", "roles: [busops]\nSpecifications: [a]"),
            "g1",
            "Specifications"));

    // roles
    cases.add(bad("unknown role", fileWithGroup("g1", "roles: [superuser]"), "g1", "superuser"));
    cases.add(
        bad(
            "unknown role beside a known one",
            fileWithGroup("g1", "roles: [busops, superuser]"),
            "g1",
            "superuser"));
    cases.add(bad("upper-case role", fileWithGroup("g1", "roles: [BUSOPS]"), "g1", "BUSOPS"));
    cases.add(
        bad(
            "group without a roles key",
            fileWithGroup("g1", "specifications: [a]"),
            "g1",
            "roles"));
    cases.add(bad("group with empty roles", fileWithGroup("g1", "roles: []"), "g1", "roles"));

    // group ids outside the header syntax, including an upper-case entry id
    for (String id :
        List.of("a", "bad id", "-lead", ".lead", "_lead", "Group1", "a/b", "a:b", "gr\u00f6up")) {
      cases.add(bad("group id [" + id + "]", fileWithQuotedGroup(id, "roles: [busops]"), id));
    }
    cases.add(
        bad("group id of 129 characters", fileWithQuotedGroup("a".repeat(129), "roles: [busops]")));
    cases.add(bad("empty group id", fileWithQuotedGroup("", "roles: [busops]")));

    // empty and repeated keys in a list
    for (String list : List.of("specifications", "intents")) {
      cases.add(
          bad(
              "empty key in " + list,
              fileWithGroup("g1", "roles: [busops]\n" + list + ": ['']"),
              "g1",
              list));
      cases.add(
          bad(
              "repeated key in " + list,
              fileWithGroup("g1", "roles: [busops]\n" + list + ": [dup-key, other, dup-key]"),
              "g1",
              "dup-key"));
      cases.add(
          bad(
              "wildcard in an ordinary entry's " + list,
              fileWithGroup("g1", "roles: [busops]\n" + list + ": ['*']"),
              "g1",
              "*"));
      cases.add(
          bad(
              "wildcard in an entry with platform false, " + list,
              fileWithGroup("g1", "platform: false\nroles: [busops]\n" + list + ": ['*']"),
              "g1",
              "*"));
      cases.add(
          bad(
              "wildcard beside other keys in " + list,
              fileWithGroup(
                  "mesh-lookup",
                  "platform: true\nroles: [devops]\n"
                      + list
                      + ": ['*', other]\npeerIdentities: ["
                      + PEER
                      + "]"),
              "mesh-lookup",
              "*"));
      cases.add(
          bad(
              "wildcard after other keys in " + list,
              fileWithGroup(
                  "mesh-lookup",
                  "platform: true\nroles: [devops]\n"
                      + list
                      + ": [other, '*']\npeerIdentities: ["
                      + PEER
                      + "]"),
              "mesh-lookup",
              "*"));
      cases.add(
          bad(
              "more than 1000 keys in " + list,
              manyKeys(list, GroupRulesLoader.MAX_KEYS_PER_LIST + 1),
              "g1",
              "1000"));
    }

    // platform entries: exactly one peerIdentities name (final rule; no peer-identity-source)
    cases.add(
        bad(
            "platform entry without a peerIdentities key",
            fileWithPlatformEntryWithoutPeerIdentities(),
            "mesh-lookup",
            "peerIdentities"));
    cases.add(
        bad(
            "platform entry with peerIdentities: []",
            fileWithPlatformEntry("[]"),
            "mesh-lookup",
            "peerIdentities"));
    cases.add(
        bad(
            "platform entry with peerIdentities: [ic-ms, another-service]",
            fileWithPlatformEntry("[ic-ms, another-service]"),
            "mesh-lookup",
            "peerIdentities"));
    cases.add(
        bad(
            "platform entry with the same name twice",
            fileWithPlatformEntry("[ic-ms, ic-ms]"),
            "mesh-lookup",
            "peerIdentities"));
    cases.add(
        bad(
            "platform entry with peerIdentities null",
            fileWithPlatformEntry("null"),
            "mesh-lookup",
            "peerIdentities"));
    cases.add(
        bad(
            "platform entry with peerIdentities as a string",
            fileWithPlatformEntry(PEER),
            "mesh-lookup",
            "peerIdentities"));
    cases.add(
        bad(
            "platform entry with a blank peerIdentities name",
            fileWithPlatformEntry("['  ']"),
            "mesh-lookup",
            "peerIdentities"));
    cases.add(
        bad(
            "the ADR sample with its platform entry given two names",
            ADR_SAMPLE.replace("      - ic-ms\n", "      - ic-ms\n      - another-service\n"),
            "platform",
            "peerIdentities"));

    // limits
    cases.add(
        bad("more than 1000 group entries", manyGroups(GroupRulesLoader.MAX_GROUPS + 1), "1000"));

    // mode and unconfiguredDefault: missing or outside the allowed values
    String defaultOnly = "unconfiguredDefault: coarse-only\n";
    cases.add(bad("mode missing", defaultOnly, "mode"));
    for (String mode :
        List.of(
            "bogus", "ENFORCE", "Observe", "OFF", "false", "no", "on", "true", "\"\"", "0", "[off]",
            "{a: b}")) {
      cases.add(bad("mode " + mode, "mode: " + mode + "\n" + defaultOnly, "mode"));
    }
    String modeOnly = "mode: off\n";
    cases.add(bad("unconfiguredDefault missing", modeOnly, "unconfiguredDefault"));
    for (String value :
        List.of("allow", "DENY", "Coarse-Only", "coarse_only", "false", "\"\"", "0", "[deny]")) {
      cases.add(
          bad(
              "unconfiguredDefault " + value,
              modeOnly + "unconfiguredDefault: " + value + "\n",
              "unconfiguredDefault"));
    }
    return cases.build();
  }

  private static Arguments bad(String name, String yaml, String... fragments) {
    return Arguments.of(name, yaml, List.of(fragments));
  }

  // ---- reading the file from a path ------------------------------------------------------------

  @Test
  @DisplayName("Rules file: the file at a path is read and loaded")
  void theFileAtAPathIsReadAndLoaded(@TempDir Path directory) {
    Path file = write(directory, "rules.yaml", ADR_SAMPLE);

    GroupPolicy policy = GroupRulesLoader.load(file);

    assertThat(policy.mode()).isEqualTo(Mode.ENFORCE);
    assertThat(policy.resolve("group1")).isPresent();
    assertThat(policy.resolve("platform")).isPresent();
  }

  @Test
  @DisplayName("Rules file: a ConfigMap-style symbolic link chain is followed")
  void aConfigMapStyleSymbolicLinkChainIsFollowed(@TempDir Path directory) throws IOException {
    Path versioned = Files.createDirectory(directory.resolve("..2026_10_20"));
    write(versioned, "rules.yaml", OFF_FILE);
    Path file = directory.resolve("rules.yaml");
    try {
      Files.createSymbolicLink(directory.resolve("..data"), versioned.getFileName());
      Files.createSymbolicLink(file, Path.of("..data", "rules.yaml"));
    } catch (UnsupportedOperationException | IOException e) {
      assumeTrue(false, "symbolic links are not available here: " + e);
    }

    assertThat(GroupRulesLoader.load(file).mode()).isEqualTo(Mode.OFF);
  }

  @Test
  @DisplayName("Rules file: a path that does not exist is refused naming the path")
  void aPathThatDoesNotExistIsRefused(@TempDir Path directory) {
    Path missing = directory.resolve("missing-rules.yaml");

    assertThatThrownBy(() -> GroupRulesLoader.load(missing))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining(missing.toString());
  }

  @Test
  @DisplayName("Rules file: a directory in place of the file is refused naming the path")
  void aDirectoryInPlaceOfTheFileIsRefused(@TempDir Path directory) {
    assertThatThrownBy(() -> GroupRulesLoader.load(directory))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining(directory.toString());
  }

  @Test
  @DisplayName("Rules file: a file the process cannot read is refused naming the path")
  void aFileTheProcessCannotReadIsRefused(@TempDir Path directory) throws IOException {
    Path file = write(directory, "rules.yaml", OFF_FILE);
    boolean unreadable = file.toFile().setReadable(false, false);
    assumeTrue(unreadable && !Files.isReadable(file), "file permissions are not enforced here");
    try {
      assertThatThrownBy(() -> GroupRulesLoader.load(file))
          .isInstanceOf(InvalidGroupRulesException.class)
          .hasMessageContaining(file.toString());
    } finally {
      file.toFile().setReadable(true, false);
    }
  }

  @Test
  @DisplayName("Rules file: the same bytes load the same from a path and from memory")
  void thePathAndTheBytesGiveTheSamePolicy(@TempDir Path directory) {
    Path file = write(directory, "rules.yaml", utf8(OFF_FILE));

    GroupPolicy fromPath = GroupRulesLoader.load(file);
    GroupPolicy fromBytes = load(OFF_FILE);

    assertThat(fromPath.mode()).isEqualTo(fromBytes.mode());
    assertThat(fromPath.policyVersion()).isEqualTo(fromBytes.policyVersion());
  }

  // ---- generators ------------------------------------------------------------------------------

  static String manyGroups(int count) {
    StringBuilder file = new StringBuilder(header("off", "coarse-only")).append("groups:\n");
    IntStream.range(0, count)
        .forEach(i -> file.append("  g%04d:\n    roles: [busops]\n".formatted(i)));
    return file.toString();
  }

  static String manyKeys(String list, int count) {
    String keys =
        IntStream.range(0, count).mapToObj(i -> "k" + i).reduce((a, b) -> a + ", " + b).orElse("");
    return fileWithGroup("g1", "roles: [busops]\n" + list + ": [" + keys + "]");
  }
}

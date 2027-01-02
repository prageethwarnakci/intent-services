package com.intentplatform.intentcontrollerms.authorization;

import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.RULES_PATH_PROPERTY;
import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.causeOfType;
import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.runner;
import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.runnerFor;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.OFF_FILE;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.fileWithGroup;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.fileWithQuotedGroup;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.header;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.load;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.sha256Hex;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.utf8;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.write;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentcontrollerms.authorization.GroupPolicy.Mode;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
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
 * Characterization tests for behaviours of the rules loader that the design record (OpenSpec change
 * {@code ic-ms-group-authorization-build}, design part C, "Rules file, loader and chart") states by
 * pointing at the ID MS loader and that no other test pins: the YAML 1.2 boolean rule, mapping keys
 * read as written, the list rules of {@code specifications}, {@code intents} and {@code
 * peerIdentities} (IC MS: exactly one name), the policy of an instance with no rules file, and
 * control characters in refusal messages. They mirror the ID MS loader; a failure here means that
 * behaviour changed and the design record is to be read again before the test is touched.
 */
class GroupRulesLoaderBehaviourPinTest {

  /** {@code sha256} of zero bytes, written out here so a wrong computation cannot agree with it. */
  private static final String SHA256_OF_ZERO_BYTES =
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

  // ---- 1. only true and false are booleans ------------------------------------------------------

  @ParameterizedTest(name = "[{0}] is a boolean")
  @ValueSource(strings = {"true", "True", "TRUE", "false", "False", "FALSE"})
  @DisplayName("Booleans: true and false, in the three spellings, are the only booleans")
  void trueAndFalseAreBooleans(String written) {
    // Pins: "The loader resolves only true and false as booleans".
    Object value = GroupRulesLoader.parse(utf8("flag: " + written + "\n")).get("flag");

    assertThat(value).isEqualTo(Boolean.valueOf(written.toLowerCase(Locale.ROOT)));
  }

  @ParameterizedTest(name = "[{0}] is text")
  @ValueSource(
      strings = {"yes", "Yes", "YES", "no", "No", "NO", "on", "On", "ON", "off", "Off", "OFF"})
  @DisplayName("Booleans: an unquoted yes, no, on or off is text, as written")
  void yesNoOnAndOffAreText(String written) {
    // Pins: "an unquoted off, on, yes or no is text".
    Object value = GroupRulesLoader.parse(utf8("flag: " + written + "\n")).get("flag");

    assertThat(value).isEqualTo(written);
  }

  @Test
  @DisplayName("Booleans: mode off loads as the mode off")
  void modeOffLoadsAsOff() {
    // Pins: "`mode: off` is the mode off".
    assertThat(load("mode: off\nunconfiguredDefault: coarse-only\n").mode()).isEqualTo(Mode.OFF);
  }

  @ParameterizedTest(name = "mode: {0}")
  @ValueSource(
      strings = {
        "false", "False", "FALSE", "true", "no", "No", "NO", "yes", "on", "On", "ON", "OFF", "Off"
      })
  @DisplayName("Booleans: mode as a boolean, as yes, no or on, or off in other case, is refused")
  void modeThatIsNotExactlyOffObserveOrEnforceIsRefusedNamingMode(String written) {
    // Pins: "`mode: false`, `mode: no` or `mode: on` is refused naming `mode`".
    assertThatThrownBy(() -> load("mode: " + written + "\nunconfiguredDefault: coarse-only\n"))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("mode");
  }

  /**
   * An entry with {@code flag} as platform. It lists the one peer identity IC MS accepts only when
   * the flag is {@code true}: whether an ordinary entry may list one is not part of the contract.
   */
  private static String platformEntry(String flag) {
    boolean ordinary = flag.equalsIgnoreCase("false");
    return fileWithGroup(
        "mesh-lookup",
        "platform: "
            + flag
            + "\nroles: [devops]\nspecifications: [s1]"
            + (ordinary ? "" : "\npeerIdentities: [ic-ms]"));
  }

  @ParameterizedTest(name = "platform: {0}")
  @CsvSource({"true,true", "True,true", "TRUE,true", "false,false", "False,false", "FALSE,false"})
  @DisplayName("Booleans: platform as true or false, in the three spellings, loads")
  void platformAsABooleanLoads(String written, boolean expected) {
    // Pins: "The loader resolves only true and false as booleans" (the platform flag).
    GroupPolicy policy = load(platformEntry(written));

    assertThat(policy.resolve("mesh-lookup").orElseThrow().platform()).isEqualTo(expected);
  }

  @ParameterizedTest(name = "platform: {0}")
  @ValueSource(strings = {"yes", "Yes", "YES", "no", "No", "NO", "on", "On", "ON", "off", "OFF"})
  @DisplayName("Booleans: platform as yes, no, on or off is refused naming platform")
  void platformAsYesNoOnOrOffIsRefusedNamingPlatform(String written) {
    // Pins: "for the same reason `platform: yes` is refused". The same entry with true loads (see
    // above), so the flag is the only thing a refusal can name.
    assertThatThrownBy(() -> load(platformEntry(written)))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("mesh-lookup")
        .hasMessageContaining("platform");
  }

  // ---- 2. mapping keys are the text as written; the merge key is not applied
  // ---------------------

  @ParameterizedTest(name = "group id [{0}]")
  @ValueSource(strings = {"0123", "0b11", "0x1f", "1_000", "1.5", "12", "true", "null"})
  @DisplayName("Keys: an unquoted group id that looks like a number or a keyword is the text")
  void anUnquotedGroupIdIsTheTextWritten(String groupId) {
    // Pins: "Mapping keys are read as the text written (an unquoted `0123:` is the key 0123)".
    GroupPolicy policy =
        load(
            header("observe", "coarse-only")
                + "groups:\n  "
                + groupId
                + ":\n    roles: [busops]\n");

    assertThat(policy.resolve(groupId).orElseThrow().groupId()).isEqualTo(groupId);
  }

  @Test
  @DisplayName("Keys: a key that is not a text scalar is refused")
  void aKeyThatIsNotATextScalarIsRefused() {
    // Pins: "Mapping keys are read as the text written" (a collection has no written text).
    String complexKey =
        header("observe", "coarse-only") + "groups:\n  ? [a, b]\n  : {roles: [busops]}\n";

    assertThatThrownBy(() -> load(complexKey))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("not text");
  }

  static Stream<Arguments> mergeKeys() {
    String h = header("observe", "coarse-only");
    return Stream.of(
        Arguments.of(
            "at the top level", "<<: {mode: off, unconfiguredDefault: coarse-only}\n", "<<"),
        Arguments.of(
            "in a group entry",
            h
                + "groups:\n  base: &base\n    roles: [busops]\n  g1:\n    <<: *base\n"
                + "    specifications: [a]\n",
            "g1"),
        Arguments.of("as a group id", h + "groups:\n  <<: {g1: {roles: [busops]}}\n", "<<"));
  }

  @ParameterizedTest(name = "merge key {0}")
  @MethodSource("mergeKeys")
  @DisplayName("Keys: a merge key is not applied, it is an unknown key and the load is refused")
  void aMergeKeyIsNotAppliedAndIsRefusedNamingIt(String where, String yaml, String alsoNamed) {
    // Pins: "merge keys are not applied and a key `<<` is an unknown key".
    assertThatThrownBy(() -> load(yaml))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("<<")
        .hasMessageContaining(alsoNamed);
  }

  @Test
  @DisplayName("Keys: the entry a merge key would have supplied loads when it is written out")
  void theSameEntryWrittenOutLoads() {
    // The positive case of the merge-key refusal above: only the merge key stands in the way.
    GroupPolicy policy =
        load(
            header("observe", "coarse-only")
                + "groups:\n  g1:\n    roles: [busops]\n    specifications: [a]\n");

    assertThat(policy.resolve("g1").orElseThrow().specifications()).containsExactly("a");
  }

  // ---- 3. the key lists: specifications and intents hold many keys, peerIdentities exactly one
  // ---

  private static final List<String> KEY_LISTS = List.of("specifications", "intents");

  /**
   * A platform entry that loads, with the list named {@code list} holding {@code keys} (a YAML flow
   * list) and the other lists holding one valid key each ({@code peerIdentities}: the one name).
   */
  private static String platformEntryWith(String list, String keys) {
    return fileWithGroup(
        "mesh-lookup",
        "platform: true\nroles: [devops]\n"
            + ("specifications: " + (list.equals("specifications") ? keys : "[s1]") + "\n")
            + ("intents: " + (list.equals("intents") ? keys : "[i1]") + "\n")
            + ("peerIdentities: " + (list.equals("peerIdentities") ? keys : "[ic-ms]")));
  }

  private static String flowKeys(int count) {
    return IntStream.range(0, count)
        .mapToObj(i -> "k" + i)
        .collect(Collectors.joining(", ", "[", "]"));
  }

  private static List<String> keysOf(GroupPolicy.Entry entry, String list) {
    return switch (list) {
      case "specifications" -> entry.specifications();
      case "intents" -> entry.intents();
      default -> entry.peerIdentities();
    };
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"specifications", "intents"})
  @DisplayName("Key lists: exactly 1000 distinct keys load in specifications and in intents")
  void exactlyOneThousandDistinctKeysLoadInEachList(String list) {
    GroupPolicy policy =
        load(platformEntryWith(list, flowKeys(GroupRulesLoader.MAX_KEYS_PER_LIST)));

    assertThat(keysOf(policy.resolve("mesh-lookup").orElseThrow(), list))
        .hasSize(1000)
        .startsWith("k0")
        .endsWith("k999");
  }

  static Stream<Arguments> keyListDefects() {
    return KEY_LISTS.stream()
        .flatMap(
            list ->
                Stream.of(
                    Arguments.of(list, "an empty key", "['']", list),
                    Arguments.of(list, "a blank key", "['   ']", list),
                    Arguments.of(list, "a repeated key", "[dup-key, other, dup-key]", "dup-key"),
                    Arguments.of(
                        list,
                        "1001 keys",
                        flowKeys(GroupRulesLoader.MAX_KEYS_PER_LIST + 1),
                        String.valueOf(GroupRulesLoader.MAX_KEYS_PER_LIST))));
  }

  @ParameterizedTest(name = "{0}: {1}")
  @MethodSource("keyListDefects")
  @DisplayName("Key lists: a blank key, a repeated key or more than 1000 keys is refused in each")
  void aBlankRepeatedOrExcessKeyIsRefusedInEachList(
      String list, String defect, String keys, String fragment) {
    assertThatThrownBy(() -> load(platformEntryWith(list, keys)))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("mesh-lookup")
        .hasMessageContaining(list)
        .hasMessageContaining(fragment);
  }

  static Stream<Arguments> peerIdentityDefects() {
    return Stream.of(
        Arguments.of("an empty name", "['']"),
        Arguments.of("a blank name", "['   ']"),
        Arguments.of("the same name twice", "[ic-ms, ic-ms]"),
        Arguments.of("two different names", "[ic-ms, another-service]"),
        Arguments.of("1001 names", flowKeys(GroupRulesLoader.MAX_KEYS_PER_LIST + 1)));
  }

  @ParameterizedTest(name = "peerIdentities: {0}")
  @MethodSource("peerIdentityDefects")
  @DisplayName("Key lists: peerIdentities with an empty, blank or more than one name is refused")
  void aPeerIdentitiesListThatIsNotExactlyOneNameIsRefused(String defect, String names) {
    assertThatThrownBy(() -> load(platformEntryWith("peerIdentities", names)))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("mesh-lookup")
        .hasMessageContaining("peerIdentities");
  }

  @Test
  @DisplayName("Key lists: peerIdentities with exactly one name loads, beside full other lists")
  void aPeerIdentitiesListOfOneNameLoadsBesideFullOtherLists() {
    GroupPolicy policy =
        load(platformEntryWith("peerIdentities", "[ic-ms]").replace("[s1]", flowKeys(1000)));

    GroupPolicy.Entry entry = policy.resolve("mesh-lookup").orElseThrow();
    assertThat(entry.peerIdentities()).containsExactly("ic-ms");
    assertThat(entry.specifications()).hasSize(1000);
  }

  // ---- 4. an instance with no rules file: mode off, the version is the hash of zero bytes ------

  private static void assertOffWithTheZeroBytesVersion(GroupPolicy policy) {
    assertThat(policy.mode()).isEqualTo(Mode.OFF);
    assertThat(policy.policyVersion())
        .isEqualTo(SHA256_OF_ZERO_BYTES)
        .isEqualTo(sha256Hex(new byte[0]));
  }

  @ParameterizedTest(name = "profile {0}")
  @CsvSource(
      value = {"null", "local", "kind", "dev", "test"},
      nullValues = "null")
  @DisplayName("No rules file: outside prod the policy is mode off with the hash of zero bytes")
  void withNoRulesPathThePolicyIsOffWithTheHashOfZeroBytes(String profile) {
    // Pins: "With no rules path outside prod the policy has mode `off` and its version is the
    // sha256 of zero bytes".
    runner(profile)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertOffWithTheZeroBytesVersion(context.getBean(GroupPolicy.class));
            });
  }

  @ParameterizedTest(name = "rules path [{0}]")
  @ValueSource(strings = {"", "   "})
  @DisplayName("No rules file: a blank rules path is no rules path")
  void aBlankRulesPathIsNoRulesPath(String blank) {
    // Pins: "With no rules path outside prod ..." (a blank path is no path).
    runner(null, RULES_PATH_PROPERTY + "=" + blank)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertOffWithTheZeroBytesVersion(context.getBean(GroupPolicy.class));
            });
  }

  @Test
  @DisplayName(
      "No rules file: a file that is loaded has its own hash, never the hash of zero bytes")
  void aLoadedFileHasItsOwnHash(@TempDir Path directory) {
    // Pins: "... the sha256 of zero bytes, which no loadable file can have" (positive side).
    Path file = write(directory, "rules.yaml", OFF_FILE);

    runner("prod", RULES_PATH_PROPERTY + "=" + file)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean(GroupPolicy.class).policyVersion())
                  .isEqualTo(sha256Hex(utf8(OFF_FILE)))
                  .isNotEqualTo(SHA256_OF_ZERO_BYTES);
            });
  }

  @Test
  @DisplayName(
      "No rules file: an empty document is refused, from bytes, from a path and at start-up")
  void anEmptyDocumentIsRefusedSoNoLoadableFileHasTheZeroBytesVersion(@TempDir Path directory) {
    // Pins: "... which no loadable file can have, because an empty file is refused".
    Path empty = write(directory, "empty.yaml", new byte[0]);

    assertThatThrownBy(() -> GroupRulesLoader.load(new byte[0]))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("mode");
    assertThatThrownBy(() -> GroupRulesLoader.load(empty))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("mode");
    runnerFor(empty)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(causeOfType(context.getStartupFailure(), InvalidGroupRulesException.class))
                  .isPresent();
            });
  }

  // ---- 5. control characters in a refusal message are replaced ---------------------------------

  private static String unknownTopLevelKey(String quotedKey) {
    return header("observe", "coarse-only") + quotedKey + ": 1\n";
  }

  /** The YAML escapes below are read by the parser, so the file itself holds no raw control. */
  static Stream<Arguments> textWithControlCharacters() {
    String h = header("observe", "coarse-only");
    return Stream.of(
        Arguments.of("bell in an unknown key", unknownTopLevelKey("\"bad\\akey\""), "'bad?key'"),
        Arguments.of("newline in an unknown key", unknownTopLevelKey("\"bad\\nkey\""), "'bad?key'"),
        Arguments.of("tab in an unknown key", unknownTopLevelKey("\"bad\\tkey\""), "'bad?key'"),
        Arguments.of("DEL in an unknown key", unknownTopLevelKey("\"bad\\x7fkey\""), "'bad?key'"),
        Arguments.of(
            "NEL (C1) in an unknown key", unknownTopLevelKey("\"bad\\x85key\""), "'bad?key'"),
        Arguments.of(
            "CSI (C1) in an unknown key", unknownTopLevelKey("\"bad\\x9bkey\""), "'bad?key'"),
        Arguments.of(
            "both ends of the C1 range in an unknown key",
            unknownTopLevelKey("\"bad\\x80\\x9fkey\""),
            "'bad??key'"),
        Arguments.of(
            "a no-break space (just above C1) is not a control character",
            unknownTopLevelKey("\"bad\\xa0key\""),
            "'bad" + Character.toString(0xA0) + "key'"),
        Arguments.of(
            "newline in a group id",
            fileWithQuotedGroup("bad\\nid", "roles: [busops]"),
            "'bad?id'"),
        Arguments.of(
            "bell in a mode",
            "mode: \"bad\\amode\"\nunconfiguredDefault: coarse-only\n",
            "'bad?mode'"),
        Arguments.of("bell in a role", fileWithGroup("g1", "roles: [\"bus\\aops\"]"), "'bus?ops'"),
        Arguments.of(
            "tab in a repeated key",
            fileWithGroup("g1", "roles: [busops]\nintents: [\"k\\ty\", \"k\\ty\"]"),
            "'k?y'"),
        Arguments.of(
            "a space is not a control character", unknownTopLevelKey("bad key"), "'bad key'"),
        Arguments.of("newline in a groups value", h + "groups: \"a\\nb\"\n", "'a?b'"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("textWithControlCharacters")
  @DisplayName("Messages: a control character in the offending text is replaced in the message")
  void aControlCharacterInARefusalMessageIsReplaced(String name, String yaml, String fragment) {
    // Pins GroupRulesLoader#printable ("control characters replaced so a value cannot spread a
    // message over several log lines"); no sentence of the design record states this yet.
    assertThatThrownBy(() -> load(yaml))
        .isInstanceOf(InvalidGroupRulesException.class)
        .satisfies(
            failure -> {
              assertThat(failure.getMessage()).contains(fragment);
              assertThat(failure.getMessage().chars().filter(Character::isISOControl).count())
                  .as("raw control characters in [%s]", failure.getMessage())
                  .isZero();
            });
  }

  @Test
  @DisplayName("Messages: the start-up failure of a file with a newline in a key is one line")
  void theStartUpFailureOfAKeyWithANewlineHasNoRawControlCharacter(@TempDir Path directory) {
    Path file = write(directory, "rules.yaml", unknownTopLevelKey("\"bad\\nkey\""));

    runnerFor(file)
        .run(
            context -> {
              assertThat(context).hasFailed();
              InvalidGroupRulesException refusal =
                  causeOfType(context.getStartupFailure(), InvalidGroupRulesException.class)
                      .orElseThrow();
              assertThat(refusal.getMessage()).contains("'bad?key'");
              assertThat(refusal.getMessage().chars().filter(Character::isISOControl).count())
                  .isZero();
            });
  }
}

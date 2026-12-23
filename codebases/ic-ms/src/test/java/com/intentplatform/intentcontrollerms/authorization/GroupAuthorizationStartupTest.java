package com.intentplatform.intentcontrollerms.authorization;

import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.RULES_PATH_PROPERTY;
import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.causeOfType;
import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.runner;
import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.runnerFor;
import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.runnerWithEnvironment;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.OFF_FILE;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.fileWithGroup;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.fileWithPlatformEntry;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.fileWithPlatformEntryWithoutPeerIdentities;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.header;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.sha256Hex;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.utf8;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.write;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentcontrollerms.authorization.GroupPolicy.Mode;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Start-up tests for the group rules file (OpenSpec change {@code ic-ms-group-authorization-build},
 * task 2.2; capability {@code ic-ms-group-rules-file}, requirements "The rules file is read once at
 * start-up and an invalid file stops the pod" and "A platform entry lists exactly one
 * ServiceAccount name"; IC MS specification 26.2 "Configuration"; IC-AC-036).
 *
 * <p>A production-profile full {@code @SpringBootTest} is impractical (it needs a TLS PostgreSQL
 * and a Redis cluster), so these use an {@code ApplicationContextRunner} holding only the group
 * rules wiring, like the other production guard tests. Profile {@code null} is the default profile.
 * IC MS has no peer-identity source: nothing here sets one.
 */
class GroupAuthorizationStartupTest {

  // ---- an invalid file stops the context -------------------------------------------------------

  static Stream<Arguments> invalidFilesAndTheirDefects() {
    return Stream.of(
        Arguments.of("an unknown role", fileWithGroup("g1", "roles: [superuser]"), "superuser"),
        Arguments.of("malformed YAML", "mode: [unclosed\n", ""),
        Arguments.of("an empty file", "", "mode"),
        Arguments.of("an unknown top-level key", OFF_FILE + "unexpected: 1\n", "unexpected"),
        Arguments.of("an entry without roles", fileWithGroup("g1", "specifications: [a]"), "roles"),
        Arguments.of(
            "a wildcard in an entry that is not a platform entry",
            fileWithGroup("g1", "roles: [busops]\nintents: ['*']"),
            "g1"));
  }

  /**
   * The three platform-entry defects of IC-AC-036; each failure names the group and {@code
   * peerIdentities}.
   */
  static Stream<Arguments> platformEntryDefects() {
    return Stream.of(
        Arguments.of(
            "a platform entry with no peerIdentities key",
            fileWithPlatformEntryWithoutPeerIdentities()),
        Arguments.of("a platform entry with peerIdentities: []", fileWithPlatformEntry("[]")),
        Arguments.of(
            "a platform entry with peerIdentities: [ic-ms, another-service]",
            fileWithPlatformEntry("[ic-ms, another-service]")));
  }

  @ParameterizedTest(name = "{0}, profile {1}")
  @MethodSource("invalidFilesAtStartUp")
  @DisplayName("Start-up: an invalid file stops the context and the failure names the defect")
  void anInvalidFileStopsTheContext(
      String name, String profile, String yaml, String defect, @TempDir Path directory) {
    Path file = write(directory, "rules.yaml", yaml);

    runner(profile, RULES_PATH_PROPERTY + "=" + file)
        .run(
            context -> {
              assertThat(context).hasFailed();
              InvalidGroupRulesException refusal =
                  causeOfType(context.getStartupFailure(), InvalidGroupRulesException.class)
                      .orElseThrow(
                          () ->
                              new AssertionError(
                                  "no InvalidGroupRulesException in the cause chain of "
                                      + context.getStartupFailure()));
              assertThat(refusal).hasMessageContaining(defect);
            });
  }

  static Stream<Arguments> invalidFilesAtStartUp() {
    return invalidFilesAndTheirDefects()
        .flatMap(
            base -> {
              Object[] a = base.get();
              return Stream.of(
                  Arguments.of(a[0], null, a[1], a[2]), Arguments.of(a[0], "prod", a[1], a[2]));
            });
  }

  @ParameterizedTest(name = "{0}, profile {2}")
  @MethodSource("platformEntryDefectsAtStartUp")
  @DisplayName(
      "Start-up: a platform entry without exactly one peerIdentities name stops the context,"
          + " naming the group and peerIdentities")
  void aPlatformEntryWithoutExactlyOnePeerIdentityStopsTheContext(
      String name, String yaml, String profile, @TempDir Path directory) {
    Path file = write(directory, "rules.yaml", yaml);

    runner(profile, RULES_PATH_PROPERTY + "=" + file)
        .run(
            context -> {
              assertThat(context).hasFailed();
              InvalidGroupRulesException refusal =
                  causeOfType(context.getStartupFailure(), InvalidGroupRulesException.class)
                      .orElseThrow(
                          () ->
                              new AssertionError(
                                  "no InvalidGroupRulesException in the cause chain of "
                                      + context.getStartupFailure()));
              assertThat(refusal)
                  .hasMessageContaining("mesh-lookup")
                  .hasMessageContaining("peerIdentities");
            });
  }

  static Stream<Arguments> platformEntryDefectsAtStartUp() {
    return platformEntryDefects()
        .flatMap(
            base -> {
              Object[] a = base.get();
              return Stream.of(Arguments.of(a[0], a[1], null), Arguments.of(a[0], a[1], "prod"));
            });
  }

  @ParameterizedTest(name = "profile {0}")
  @CsvSource(
      value = {"null", "local", "kind", "dev", "prod"},
      nullValues = "null")
  @DisplayName("Start-up: a platform entry listing exactly one name, ic-ms, starts the context")
  void aPlatformEntryWithOnePeerIdentityStartsTheContext(String profile, @TempDir Path directory) {
    Path file = write(directory, "rules.yaml", fileWithPlatformEntry("[ic-ms]"));

    runner(profile, RULES_PATH_PROPERTY + "=" + file)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              GroupPolicy.Entry entry =
                  context.getBean(GroupPolicy.class).resolve("mesh-lookup").orElseThrow();
              assertThat(entry.platform()).isTrue();
              assertThat(entry.peerIdentities()).containsExactly("ic-ms");
            });
  }

  @ParameterizedTest(name = "mode {0}")
  @ValueSource(strings = {"off", "observe", "enforce"})
  @DisplayName("Start-up: a valid file starts the context and its policy is the bean")
  void aValidFileStartsTheContextAndItsPolicyIsTheBean(String mode, @TempDir Path directory) {
    Path file =
        write(
            directory,
            "rules.yaml",
            header(mode, "coarse-only") + "groups:\n  g1:\n    roles: [busops]\n");

    runnerFor(file)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              GroupPolicy policy = context.getBean(GroupPolicy.class);
              assertThat(policy.mode()).isEqualTo(Mode.valueOf(mode.toUpperCase(Locale.ROOT)));
              assertThat(policy.resolve("g1")).isPresent();
            });
  }

  // ---- the rules path follows the profile ------------------------------------------------------

  @Test
  @DisplayName("Start-up: the prod profile with no path refuses to start, naming the property")
  void prodWithNoPathRefusesToStart() {
    runner("prod")
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure()).hasStackTraceContaining(RULES_PATH_PROPERTY);
            });
  }

  @ParameterizedTest(name = "path [{0}]")
  @ValueSource(strings = {"", "   "})
  @DisplayName("Start-up: the prod profile with a blank path refuses to start, naming the property")
  void prodWithABlankPathRefusesToStart(String blank) {
    runner("prod", RULES_PATH_PROPERTY + "=" + blank)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure()).hasStackTraceContaining(RULES_PATH_PROPERTY);
            });
  }

  @Test
  @DisplayName("Start-up: the prod profile with a valid file starts")
  void prodWithAValidFileStarts(@TempDir Path directory) {
    Path file = write(directory, "rules.yaml", OFF_FILE);

    runner("prod", RULES_PATH_PROPERTY + "=" + file)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean(GroupPolicy.class).mode()).isEqualTo(Mode.OFF);
            });
  }

  @ParameterizedTest(name = "profile {0}")
  @CsvSource(
      value = {"null", "local", "kind", "dev", "test"},
      nullValues = "null")
  @DisplayName("Start-up: a non-production profile with no path starts with group checks off")
  void aNonProductionProfileWithNoPathStartsWithGroupChecksOff(String profile) {
    runner(profile)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              GroupPolicy policy = context.getBean(GroupPolicy.class);
              assertThat(policy.mode()).isEqualTo(Mode.OFF);
              assertThat(policy.resolve("any-group")).isEmpty();
            });
  }

  @ParameterizedTest(name = "profile {0}")
  @CsvSource(
      value = {"null", "local", "kind", "dev", "prod"},
      nullValues = "null")
  @DisplayName("Start-up: a set path that does not exist stops start-up in every profile")
  void aSetPathThatDoesNotExistStopsStartUpInEveryProfile(String profile, @TempDir Path directory) {
    Path missing = directory.resolve("missing-rules.yaml");

    runner(profile, RULES_PATH_PROPERTY + "=" + missing)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure()).hasStackTraceContaining(RULES_PATH_PROPERTY);
            });
  }

  @ParameterizedTest(name = "profile {0}")
  @CsvSource(
      value = {"null", "local", "kind", "dev", "prod"},
      nullValues = "null")
  @DisplayName("Start-up: a set path that does exist starts in every profile")
  void aSetPathThatDoesExistStartsInEveryProfile(String profile, @TempDir Path directory) {
    Path file = write(directory, "rules.yaml", OFF_FILE);

    runner(profile, RULES_PATH_PROPERTY + "=" + file)
        .run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  @DisplayName("Start-up: a directory in place of the file stops start-up")
  void aDirectoryInPlaceOfTheFileStopsStartUp(@TempDir Path directory) {
    runnerFor(directory)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure()).hasStackTraceContaining(RULES_PATH_PROPERTY);
            });
  }

  // ---- the chart's environment variable --------------------------------------------------------
  //
  // The Spring Boot reference states only the canonical environment form (dots to underscores,
  // dashes removed, upper case: INTENT_AUTHORIZATION_GROUP_RULESPATH). The chart passes
  // INTENT_AUTHORIZATION_GROUP_RULES_PATH, so the binding of that exact name is proved here, at
  // start-up, and in GroupAuthorizationPropertiesTest at the binder.

  @Test
  @DisplayName("Start-up: INTENT_AUTHORIZATION_GROUP_RULES_PATH names the file that is loaded")
  void theRulesPathEnvironmentVariableNamesTheFileThatIsLoaded(@TempDir Path directory) {
    Path file = write(directory, "rules.yaml", header("enforce", "deny"));

    runnerWithEnvironment(Map.of("INTENT_AUTHORIZATION_GROUP_RULES_PATH", file.toString()))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              GroupPolicy policy = context.getBean(GroupPolicy.class);
              assertThat(policy.mode()).isEqualTo(Mode.ENFORCE);
              assertThat(policy.unconfiguredDefault())
                  .isEqualTo(GroupPolicy.UnconfiguredDefault.DENY);
              assertThat(policy.policyVersion())
                  .isEqualTo(sha256Hex(utf8(header("enforce", "deny"))));
            });
  }

  @Test
  @DisplayName(
      "Start-up: INTENT_AUTHORIZATION_GROUP_RULES_PATH naming a missing file stops start-up")
  void theRulesPathEnvironmentVariableNamingAMissingFileStopsStartUp(@TempDir Path directory) {
    Path missing = directory.resolve("missing-rules.yaml");

    runnerWithEnvironment(Map.of("INTENT_AUTHORIZATION_GROUP_RULES_PATH", missing.toString()))
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure()).hasStackTraceContaining(RULES_PATH_PROPERTY);
            });
  }

  @Test
  @DisplayName("Start-up: without the environment variable the same context starts with mode off")
  void withoutTheEnvironmentVariableTheContextStartsWithModeOff() {
    runnerWithEnvironment(Map.of("INTENT_SOMETHING_ELSE", "x"))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean(GroupPolicy.class).mode()).isEqualTo(Mode.OFF);
            });
  }

  // ---- the start-up log names the loaded mode --------------------------------------------------

  @ParameterizedTest(name = "mode {0}")
  @ValueSource(strings = {"off", "observe", "enforce"})
  @DisplayName("Start-up log: names the loaded mode")
  void theStartUpLogNamesTheMode(String mode, @TempDir Path directory) {
    Path file = write(directory, "rules.yaml", header(mode, "coarse-only"));

    try (GroupAuthorizationLogCapture logs = new GroupAuthorizationLogCapture()) {
      runnerFor(file).run(context -> assertThat(context).hasNotFailed());

      assertThat(logs.messages())
          .as("a start-up line naming the loaded mode")
          .anyMatch(
              message ->
                  message
                      .toLowerCase(Locale.ROOT)
                      .matches("(?s).*\\bmode\\W{0,3}" + mode + "\\b.*"));
    }
  }

  @Test
  @DisplayName("Start-up log: an invalid file logs no line saying a mode was loaded")
  void anInvalidFileLogsNoLoadedLine(@TempDir Path directory) {
    Path file = write(directory, "rules.yaml", fileWithGroup("g1", "roles: [superuser]"));

    try (GroupAuthorizationLogCapture logs = new GroupAuthorizationLogCapture()) {
      runnerFor(file).run(context -> assertThat(context).hasFailed());

      assertThat(logs.messages())
          .noneMatch(
              message -> {
                String lower = message.toLowerCase(Locale.ROOT);
                return lower.contains("loaded") && lower.contains("mode");
              });
    }
  }

  @Test
  @DisplayName("Start-up log: the sha256 of the file bytes is logged")
  void theSha256OfTheFileBytesIsLogged(@TempDir Path directory) {
    byte[] content = utf8(header("observe", "deny"));
    Path file = write(directory, "rules.yaml", content);

    try (GroupAuthorizationLogCapture logs = new GroupAuthorizationLogCapture()) {
      runnerFor(file).run(context -> assertThat(context).hasNotFailed());

      assertThat(logs.messages()).anyMatch(message -> message.contains(sha256Hex(content)));
    }
  }

  // ---- the logged hash is labelled sha256, in the same message as the mode ---------------------
  //
  // IC-AC-036 and the drill script find the hash on the log line by the word sha256 next to it,
  // and compare it with the line ID MS logs, so the word has to label the hash and the same
  // message names the mode, as the ID MS line does.

  /** The label {@code sha256}, lower case, then the 64 hexadecimal characters it names. */
  private static final Pattern LABELLED_SHA256_ANY_HASH =
      Pattern.compile("sha256[ :=]+[0-9a-f]{64}", Pattern.CASE_INSENSITIVE);

  @ParameterizedTest(name = "mode {0}")
  @ValueSource(strings = {"off", "observe", "enforce"})
  @DisplayName(
      "Start-up log: one message carries the lower-case mode and the sha256-labelled hash of the"
          + " file")
  void theStartUpLogLabelsTheFileHashAsSha256InTheSameMessageAsTheMode(
      String mode, @TempDir Path directory) {
    byte[] content = utf8(header(mode, "coarse-only"));
    Path file = write(directory, "rules.yaml", content);
    String hash = sha256Hex(content);

    try (GroupAuthorizationLogCapture logs = new GroupAuthorizationLogCapture()) {
      runnerFor(file).run(context -> assertThat(context).hasNotFailed());

      assertThat(logs.messages())
          .as("the one start-up message that carries the file's hash")
          .filteredOn(message -> message.contains(hash))
          .singleElement(InstanceOfAssertFactories.STRING)
          .as("that same message, which has to label the file's hash with the word sha256")
          .containsPattern("sha256[ :=]+" + hash + "(?![0-9a-f])")
          .as("that same message, which has to name the mode in lower case")
          .containsPattern("\\bmode\\W{0,3}" + mode + "\\b");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidFilesAndTheirDefects")
  @DisplayName("Start-up log: an invalid file logs no sha256-labelled hash")
  void anInvalidFileLogsNoSha256LabelledHash(
      String name, String yaml, String defect, @TempDir Path directory) {
    Path file = write(directory, "rules.yaml", yaml);

    try (GroupAuthorizationLogCapture logs = new GroupAuthorizationLogCapture()) {
      runnerFor(file).run(context -> assertThat(context).hasFailed());

      assertThat(logs.messages())
          .noneMatch(message -> LABELLED_SHA256_ANY_HASH.matcher(message).find());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("platformEntryDefects")
  @DisplayName("Start-up log: a platform entry that is refused logs no sha256-labelled hash")
  void aRefusedPlatformEntryLogsNoSha256LabelledHash(
      String name, String yaml, @TempDir Path directory) {
    Path file = write(directory, "rules.yaml", yaml);

    try (GroupAuthorizationLogCapture logs = new GroupAuthorizationLogCapture()) {
      runnerFor(file).run(context -> assertThat(context).hasFailed());

      assertThat(logs.messages())
          .noneMatch(message -> LABELLED_SHA256_ANY_HASH.matcher(message).find());
    }
  }

  @Test
  @DisplayName(
      "Start-up log: a rules path that is unset or names a missing file logs no sha256-labelled"
          + " hash")
  void aRulesFileThatWasNotLoadedLogsNoSha256LabelledHash(@TempDir Path directory) {
    Path missing = directory.resolve("missing-rules.yaml");

    try (GroupAuthorizationLogCapture logs = new GroupAuthorizationLogCapture()) {
      runner(null).run(context -> assertThat(context).hasNotFailed());
      runnerFor(missing).run(context -> assertThat(context).hasFailed());

      assertThat(logs.messages())
          .isNotEmpty()
          .noneMatch(message -> LABELLED_SHA256_ANY_HASH.matcher(message).find());
    }
  }
}

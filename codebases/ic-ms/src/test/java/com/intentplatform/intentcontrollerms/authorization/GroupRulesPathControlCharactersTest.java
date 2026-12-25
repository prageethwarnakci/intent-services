package com.intentplatform.intentcontrollerms.authorization;

import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.RULES_PATH_PROPERTY;
import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.causeOfType;
import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.runner;
import static com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationContexts.runnerFor;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.OFF_FILE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Control characters in the configured rules path (OpenSpec change {@code
 * ic-ms-group-authorization-build}, task 2.2; capability {@code ic-ms-group-rules-file}, a set path
 * that cannot be read stops start-up): the path shown in a refusal or in the start-up log line
 * shows each one as {@code ?} and is bounded, as ID MS shows it.
 *
 * <p>File names are short so the whole path stays inside the bound (the temporary directory takes
 * about 75 characters). Control characters sit inside the name, because a property value is trimmed
 * at both ends. The C1 controls (U+0080 to U+009F) are rows too: they are replaced as the ASCII
 * ones are. NUL is left out of the rows: the JDK refuses it, so the tests at the end cover that
 * refusal. The last row is the regression row.
 */
class GroupRulesPathControlCharactersTest {

  static Stream<Arguments> fileNames() {
    return Stream.of(
        Arguments.of("a newline", "r\nf.yaml"),
        Arguments.of("a carriage return", "r\rf.yaml"),
        Arguments.of("an escape character", "r\033[31mf.yaml"),
        Arguments.of("a mix", "r\n\r\033\t\177f.yaml"),
        Arguments.of("a next-line character (C1)", "r\u0085f.yaml"),
        Arguments.of("a control sequence introducer (C1)", "r\u009b31mf.yaml"),
        Arguments.of("both ends of the C1 range", "r\u0080\u009ff.yaml"),
        Arguments.of("no control character", "p r-1.yaml"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("fileNames")
  @DisplayName("Rules path: the refusal for a missing path holds no control character")
  void theRefusalForAMissingPathHoldsNoControlCharacter(
      String kind, String fileName, @TempDir Path directory) {
    assertNoControlCharacter(refusalMessageFor(pathNamed(directory, fileName)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("fileNames")
  @DisplayName("Rules path: the refusal for a missing path shows the path with '?' for controls")
  void theRefusalForAMissingPathShowsEachControlCharacterAsAQuestionMark(
      String kind, String fileName, @TempDir Path directory) {
    Path missing = pathNamed(directory, fileName);
    assertThat(refusalMessageFor(missing)).contains(withQuestionMarks(missing.toString()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("fileNames")
  @DisplayName("Start-up: a missing path with control characters leaves none in any cause")
  void theStartUpFailureForAMissingPathHoldsNoControlCharacterInAnyCause(
      String kind, String fileName, @TempDir Path directory) {
    runnerFor(pathNamed(directory, fileName))
        .run(
            context -> {
              assertThat(context).hasFailed();
              Throwable failure = context.getStartupFailure();
              assertThat(causeOfType(failure, InvalidGroupRulesException.class)).isPresent();
              messagesInTheCauseChain(failure)
                  .forEach(GroupRulesPathControlCharactersTest::assertNoControlCharacter);
            });
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("fileNames")
  @DisplayName("Start-up log: the line for a loaded file holds no control character")
  void theStartUpLogLineForALoadedFileHoldsNoControlCharacter(
      String kind, String fileName, @TempDir Path directory) {
    assertNoControlCharacter(loadedLogLineFor(existingFile(pathNamed(directory, fileName))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("fileNames")
  @DisplayName("Start-up log: the line for a loaded file shows the path with '?' for controls")
  void theStartUpLogLineForALoadedFileShowsEachControlCharacterAsAQuestionMark(
      String kind, String fileName, @TempDir Path directory) {
    Path file = existingFile(pathNamed(directory, fileName));
    assertThat(loadedLogLineFor(file)).contains(withQuestionMarks(file.toString()));
  }

  // The bound is not pinned to 80, the other quoted text's: a macOS temporary directory gives the
  // existing "names the path" tests 92 characters, which must stay whole.

  @Test
  @DisplayName("Rules path: a missing path far longer than the bound is shown shortened")
  void aMissingPathFarLongerThanTheBoundIsShownShortenedInTheRefusal(@TempDir Path directory) {
    Path missing = longPath(directory);
    assertShownShortened(refusalMessageFor(missing), missing);
  }

  @Test
  @DisplayName("Start-up log: a loaded path far longer than the bound is shown shortened")
  void aLoadedPathFarLongerThanTheBoundIsShownShortenedInTheStartUpLog(@TempDir Path directory) {
    Path file = existingFile(longPath(directory));
    assertShownShortened(loadedLogLineFor(file), file);
  }

  // A path with NUL is not a path for the JDK (InvalidPathException), so no file is looked at. The
  // message of that exception holds the raw path, so the refusal takes its reason only.
  private static final String PATH_THE_JDK_REFUSES = "/etc/intent-secret/r\0f.yaml";

  @Test
  @DisplayName("Rules path: a path the JDK refuses is refused without showing the path")
  void aPathTheJdkRefusesIsRefusedWithoutShowingThePath() {
    String message = startUpRefusalFor(PATH_THE_JDK_REFUSES).getMessage();

    assertThat(message).doesNotContain("intent-secret").doesNotContain("f.yaml");
    assertNoControlCharacter(message);
  }

  @Test
  @DisplayName("Rules path: a path the JDK refuses is refused with the reason the JDK gives")
  void aPathTheJdkRefusesIsRefusedWithTheReasonTheJdkGives() {
    String reason = reasonTheJdkGivesFor(PATH_THE_JDK_REFUSES);

    assertThat(startUpRefusalFor(PATH_THE_JDK_REFUSES).getMessage())
        .contains(RULES_PATH_PROPERTY)
        .contains(reason);
  }

  @Test
  @DisplayName("Rules path: the refusal for a path the JDK refuses has no cause")
  void theRefusalForAPathTheJdkRefusesHasNoCause() {
    assertThat(startUpRefusalFor(PATH_THE_JDK_REFUSES)).hasNoCause();
  }

  @Test
  @DisplayName("Start-up: a path the JDK refuses leaves its text and controls out of every cause")
  void theStartUpFailureForAPathTheJdkRefusesHoldsNeitherThePathNorAControlCharacter() {
    runner(null, RULES_PATH_PROPERTY + "=" + PATH_THE_JDK_REFUSES)
        .run(
            context -> {
              assertThat(context).hasFailed();
              Throwable failure = context.getStartupFailure();
              assertThat(causeOfType(failure, InvalidGroupRulesException.class)).isPresent();
              assertThat(causeOfType(failure, InvalidPathException.class)).isEmpty();
              messagesInTheCauseChain(failure)
                  .forEach(
                      message -> {
                        assertThat(message).doesNotContain("intent-secret");
                        assertNoControlCharacter(message);
                      });
            });
  }

  private static InvalidGroupRulesException startUpRefusalFor(String rulesPath) {
    Throwable refusal =
        catchThrowable(
            () ->
                new GroupAuthorizationConfiguration()
                    .groupPolicy(new GroupAuthorizationProperties(rulesPath)));
    assertThat(refusal).isInstanceOf(InvalidGroupRulesException.class);
    return (InvalidGroupRulesException) refusal;
  }

  private static String reasonTheJdkGivesFor(String rulesPath) {
    Throwable rejection = catchThrowable(() -> Path.of(rulesPath));
    assertThat(rejection).isInstanceOf(InvalidPathException.class);
    String reason = ((InvalidPathException) rejection).getReason();
    assertThat(reason).isNotBlank();
    return reason;
  }

  private static Path longPath(Path directory) {
    return directory.resolve("d".repeat(200)).resolve("e".repeat(200)).resolve("rules-MARK.yaml");
  }

  private static void assertShownShortened(String message, Path path) {
    String full = path.toString();
    assertThat(message)
        .as("the beginning of the path is still shown")
        .contains(full.substring(0, 60))
        .as("its end is not")
        .doesNotContain("MARK")
        .as("and no more than the largest scalar the loader quotes")
        .doesNotContain(full.substring(0, GroupRulesLoader.MAX_SCALAR_LENGTH + 4));
  }

  private static String refusalMessageFor(Path rulesFile) {
    Throwable refusal = catchThrowable(() -> GroupRulesLoader.load(rulesFile));
    assertThat(refusal).isInstanceOf(InvalidGroupRulesException.class);
    return refusal.getMessage();
  }

  private static String loadedLogLineFor(Path rulesFile) {
    try (GroupAuthorizationLogCapture logs = new GroupAuthorizationLogCapture()) {
      runnerFor(rulesFile).run(context -> assertThat(context).hasNotFailed());

      List<String> lines = logs.messages().stream().filter(m -> m.contains("sha256")).toList();
      assertThat(lines).hasSize(1);
      return lines.get(0);
    }
  }

  private static List<String> messagesInTheCauseChain(Throwable failure) {
    List<String> messages = new ArrayList<>();
    for (Throwable c = failure; c != null && messages.size() < 20; c = c.getCause()) {
      messages.add(String.valueOf(c.getMessage()));
    }
    return messages;
  }

  private static void assertNoControlCharacter(String text) {
    assertThat(text.chars().anyMatch(Character::isISOControl))
        .as("a control character in (shown with '?'): %s", withQuestionMarks(text))
        .isFalse();
  }

  private static String withQuestionMarks(String text) {
    return text.chars()
        .mapToObj(c -> Character.isISOControl(c) ? "?" : Character.toString(c))
        .collect(Collectors.joining());
  }

  private static Path pathNamed(Path directory, String fileName) {
    try {
      return directory.resolve(fileName);
    } catch (InvalidPathException e) {
      assumeTrue(false, "the file system refuses the file name: " + e.getReason());
      throw e;
    }
  }

  private static Path existingFile(Path file) {
    try {
      Files.createDirectories(file.getParent());
      return Files.writeString(file, OFF_FILE);
    } catch (IOException | InvalidPathException e) {
      assumeTrue(false, "the file system refuses the file name: " + e);
      throw new IllegalStateException(e);
    }
  }
}

package com.intentplatform.intentintelligencems.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opentest4j.AssertionFailedError;
import org.opentest4j.TestAbortedException;

/**
 * Pins the decision of {@link ChartAvailability#requireChartOrSkip}, by what exists directly under
 * the module folder, checked in this order: a {@code helm} directory lets the caller run helm,
 * whatever else exists; no regular {@code pom.xml} means the folder is not the module folder (the
 * tests were started from the wrong working directory), which fails; no {@code helm} directory but
 * a {@code Dockerfile} file is a source tree that lost its chart, which fails; none of these is the
 * CI mirror, which does not publish the chart folder, which skips.
 */
class ChartAvailabilityTest {

  /** The module folder as it is left by the call, to prove that the guard only checks existence. */
  private static List<String> snapshot(Path directory) throws IOException {
    if (!Files.exists(directory)) {
      return List.of();
    }
    try (Stream<Path> paths = Files.walk(directory)) {
      return paths.map(path -> describe(directory, path)).sorted().toList();
    }
  }

  private static String describe(Path directory, Path path) {
    try {
      String kind =
          Files.isDirectory(path) ? "directory" : "file of " + Files.size(path) + " bytes";
      return directory.relativize(path) + " " + kind + " " + Files.getLastModifiedTime(path);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Calls the guard, proves it changed nothing under the folder, and returns what it threw. */
  private static Throwable callAndCheckNothingChanged(Path moduleDir) throws IOException {
    List<String> before = snapshot(moduleDir);

    Throwable thrown = catchThrowable(() -> ChartAvailability.requireChartOrSkip(moduleDir));

    assertThat(snapshot(moduleDir))
        .as("the guard creates, deletes and writes nothing")
        .isEqualTo(before);
    return thrown;
  }

  /** Every ii-ms module folder has a pom.xml, and so does the CI mirror. */
  private static Path writePomXml(Path moduleDir) throws IOException {
    return Files.writeString(moduleDir.resolve("pom.xml"), "<project/>\n");
  }

  /** The failure of a folder that is not the module folder: it names the working directory. */
  private static void assertFailsAsAWrongWorkingDirectory(Throwable thrown) {
    assertThat(thrown)
        .isInstanceOf(AssertionFailedError.class)
        .isNotInstanceOf(TestAbortedException.class);
    assertThat(thrown.getMessage())
        .containsIgnoringCase("pom.xml")
        .containsIgnoringCase("module folder")
        .containsIgnoringCase("working directory")
        .contains("helm")
        .as("not the message of a chart missing from a source tree")
        .doesNotContainIgnoringCase("source tree");
  }

  // Rule 1: a helm directory exists, the caller then runs helm, whatever else exists.

  @Test
  void aHelmDirectoryLetsTheCallerRunHelm(@TempDir Path moduleDir) throws IOException {
    Path chart = Files.createDirectory(moduleDir.resolve("helm"));
    Files.writeString(chart.resolve("Chart.yaml"), "apiVersion: v2\nname: test\n");

    assertThat(callAndCheckNothingChanged(moduleDir)).isNull();
  }

  @Test
  void anEmptyHelmDirectoryAlsoLetsTheCallerRunHelmWhichThenFailsOnItsOwn(@TempDir Path moduleDir)
      throws IOException {
    Files.createDirectory(moduleDir.resolve("helm"));

    assertThat(callAndCheckNothingChanged(moduleDir)).isNull();
  }

  // Both exist, the chart wins.

  @Test
  void theChartWinsWhenTheDockerfileIsThereToo(@TempDir Path moduleDir) throws IOException {
    Files.createDirectory(moduleDir.resolve("helm"));
    Files.writeString(moduleDir.resolve("Dockerfile"), "FROM scratch\n");

    assertThat(callAndCheckNothingChanged(moduleDir)).isNull();
  }

  // The chart wins over the pom.xml rule too: the helm directory is checked first.

  @Test
  void aHelmDirectoryWinsEvenWhenThereIsNoPomXml(@TempDir Path moduleDir) throws IOException {
    Path chart = Files.createDirectory(moduleDir.resolve("helm"));
    Files.writeString(chart.resolve("Chart.yaml"), "apiVersion: v2\nname: test\n");
    Files.writeString(moduleDir.resolve("README.md"), "text\n");
    Files.createDirectory(moduleDir.resolve("src"));

    assertThat(callAndCheckNothingChanged(moduleDir)).isNull();
  }

  // Rule 2: no regular pom.xml, so the folder is not the module folder, a failure naming the
  // working directory, however the other markers look. A repository root has no pom.xml.

  @Test
  void aFolderWithNoPomXmlFailsAsAWrongWorkingDirectoryInsteadOfSkipping(@TempDir Path moduleDir)
      throws IOException {
    assertFailsAsAWrongWorkingDirectory(callAndCheckNothingChanged(moduleDir));
  }

  @Test
  void aFolderWithOtherFilesButNoPomXmlFailsAsAWrongWorkingDirectory(@TempDir Path moduleDir)
      throws IOException {
    Files.writeString(moduleDir.resolve("README.md"), "text\n");
    Files.createDirectory(moduleDir.resolve("src"));
    Files.createDirectory(moduleDir.resolve("codebases"));

    assertFailsAsAWrongWorkingDirectory(callAndCheckNothingChanged(moduleDir));
  }

  @Test
  void aDockerfileWithNoPomXmlFailsWithTheWorkingDirectoryMessageNotTheMissingChartOne(
      @TempDir Path moduleDir) throws IOException {
    Files.writeString(moduleDir.resolve("Dockerfile"), "FROM scratch\n");

    assertFailsAsAWrongWorkingDirectory(callAndCheckNothingChanged(moduleDir));
  }

  @Test
  void aPomXmlThatIsAFolderCountsAsAbsentSoTheGuardFailsAsAWrongWorkingDirectory(
      @TempDir Path moduleDir) throws IOException {
    Files.createDirectory(moduleDir.resolve("pom.xml"));

    assertFailsAsAWrongWorkingDirectory(callAndCheckNothingChanged(moduleDir));
  }

  @Test
  void aModuleFolderThatDoesNotExistFailsAsAWrongWorkingDirectoryAndIsNotCreated(
      @TempDir Path tempDir) throws IOException {
    Path moduleDir = tempDir.resolve("no-such-module");

    assertFailsAsAWrongWorkingDirectory(callAndCheckNothingChanged(moduleDir));

    assertThat(moduleDir).doesNotExist();
  }

  // Rule 3: a pom.xml, no helm directory but a Dockerfile: the source tree lost its chart.

  @Test
  void aDockerfileWithoutAHelmFolderFailsAsAChartMissingFromASourceTree(@TempDir Path moduleDir)
      throws IOException {
    writePomXml(moduleDir);
    Files.writeString(moduleDir.resolve("Dockerfile"), "FROM scratch\n");

    Throwable thrown = callAndCheckNothingChanged(moduleDir);

    assertThat(thrown)
        .isInstanceOf(AssertionFailedError.class)
        .isNotInstanceOf(TestAbortedException.class);
    assertThat(thrown.getMessage())
        .containsIgnoringCase("chart")
        .contains("helm")
        .containsIgnoringCase("missing")
        .containsIgnoringCase("source tree");
  }

  @Test
  void aRegularFileNamedHelmIsNotTheChartFolderSoTheDockerfileMakesItAFailure(
      @TempDir Path moduleDir) throws IOException {
    writePomXml(moduleDir);
    Files.writeString(moduleDir.resolve("helm"), "not a directory\n");
    Files.writeString(moduleDir.resolve("Dockerfile"), "FROM scratch\n");

    Throwable thrown = callAndCheckNothingChanged(moduleDir);

    assertThat(thrown)
        .isInstanceOf(AssertionFailedError.class)
        .isNotInstanceOf(TestAbortedException.class);
    assertThat(thrown.getMessage()).containsIgnoringCase("chart").contains("helm");
  }

  // Rule 4: a pom.xml and neither a helm directory nor a Dockerfile: the CI mirror does not
  // publish the chart folder, a skip.

  @Test
  void aModuleFolderWithOnlyAPomXmlSkipsBecauseTheCiMirrorDoesNotPublishTheChart(
      @TempDir Path moduleDir) throws IOException {
    writePomXml(moduleDir);

    Throwable thrown = callAndCheckNothingChanged(moduleDir);

    assertThat(thrown)
        .isInstanceOf(TestAbortedException.class)
        .isNotInstanceOf(AssertionFailedError.class);
    assertThat(thrown.getMessage())
        .contains("CI mirror")
        .contains("helm")
        .containsIgnoringCase("not published");
    try (Stream<Path> entries = Files.list(moduleDir)) {
      assertThat(entries.toList())
          .as("the folder keeps only its pom.xml")
          .containsExactly(moduleDir.resolve("pom.xml"));
    }
  }

  @Test
  void aRegularFileNamedHelmWithoutADockerfileSkips(@TempDir Path moduleDir) throws IOException {
    writePomXml(moduleDir);
    Files.writeString(moduleDir.resolve("helm"), "not a directory\n");

    assertThat(callAndCheckNothingChanged(moduleDir)).isInstanceOf(TestAbortedException.class);
  }

  @Test
  void aDockerfileThatIsAFolderIsNotADockerfileSoTheGuardSkips(@TempDir Path moduleDir)
      throws IOException {
    writePomXml(moduleDir);
    Files.createDirectory(moduleDir.resolve("Dockerfile"));

    assertThat(callAndCheckNothingChanged(moduleDir)).isInstanceOf(TestAbortedException.class);
  }

  @Test
  void otherFilesInTheModuleFolderDoNotCountAsTheChartOrTheDockerfile(@TempDir Path moduleDir)
      throws IOException {
    writePomXml(moduleDir);
    Files.writeString(moduleDir.resolve("README.md"), "text\n");
    Files.createDirectory(moduleDir.resolve("src"));
    Files.createDirectory(moduleDir.resolve("helm-charts"));

    assertThat(callAndCheckNothingChanged(moduleDir)).isInstanceOf(TestAbortedException.class);
  }

  // The guard checks existence only, it never reads a file or lists the chart folder.

  @Test
  void aPomXmlThatCannotBeReadStillCountsAsPresent(@TempDir Path moduleDir) throws IOException {
    Path pom = writePomXml(moduleDir);
    assumeTrue(
        Files.getFileAttributeView(pom, PosixFileAttributeView.class) != null,
        "the file system has no POSIX permissions");
    Files.setPosixFilePermissions(pom, Set.<PosixFilePermission>of());
    assumeTrue(!Files.isReadable(pom), "the user can read a file that has no permission");

    Throwable thrown = catchThrowable(() -> ChartAvailability.requireChartOrSkip(moduleDir));

    assertThat(thrown)
        .as("a pom.xml that is there but cannot be read is not a wrong working directory")
        .isInstanceOf(TestAbortedException.class);
    assertThat(thrown.getMessage()).contains("CI mirror");
  }

  @Test
  void aDockerfileThatCannotBeReadStillCountsAsPresent(@TempDir Path moduleDir) throws IOException {
    writePomXml(moduleDir);
    Path dockerfile = Files.writeString(moduleDir.resolve("Dockerfile"), "FROM scratch\n");
    assumeTrue(
        Files.getFileAttributeView(dockerfile, PosixFileAttributeView.class) != null,
        "the file system has no POSIX permissions");
    Files.setPosixFilePermissions(dockerfile, Set.<PosixFilePermission>of());
    assumeTrue(!Files.isReadable(dockerfile), "the user can read a file that has no permission");

    Throwable thrown = catchThrowable(() -> ChartAvailability.requireChartOrSkip(moduleDir));

    assertThat(thrown).isInstanceOf(AssertionFailedError.class);
    assertThat(thrown.getMessage()).containsIgnoringCase("chart");
  }

  @Test
  void aHelmFolderThatCannotBeListedStillCountsAsPresent(@TempDir Path moduleDir)
      throws IOException {
    Path chart = Files.createDirectory(moduleDir.resolve("helm"));
    assumeTrue(
        Files.getFileAttributeView(chart, PosixFileAttributeView.class) != null,
        "the file system has no POSIX permissions");
    Files.setPosixFilePermissions(chart, Set.<PosixFilePermission>of());
    try {
      assumeTrue(!Files.isReadable(chart), "the user can list a folder that has no permission");

      assertThat(catchThrowable(() -> ChartAvailability.requireChartOrSkip(moduleDir))).isNull();
    } finally {
      Files.setPosixFilePermissions(
          chart,
          Set.of(
              PosixFilePermission.OWNER_READ,
              PosixFilePermission.OWNER_WRITE,
              PosixFilePermission.OWNER_EXECUTE));
    }
  }
}

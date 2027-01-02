package com.intentplatform.intentintelligencems.config;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Decides whether the chart tests can run in the tree they are started from, by what exists
 * directly under the module folder, checked in this order.
 *
 * <ol>
 *   <li>A {@code helm} directory (empty or not): the caller runs helm, and a missing helm program
 *       or a broken chart still fails there.
 *   <li>No regular {@code pom.xml}: the folder is not the module folder, because the tests were
 *       started from the wrong working directory, so the call fails. This keeps a wrong working
 *       directory from looking like the CI mirror and skipping.
 *   <li>No {@code helm} directory but a {@code Dockerfile} file: a source tree that lost its chart,
 *       so the call fails.
 *   <li>None of these: the CI mirror, which publishes the {@code pom.xml} but not the chart folder,
 *       so the call skips.
 * </ol>
 *
 * <p>Only existence is checked: the chart folder is never listed, no file is read, and nothing is
 * created.
 */
final class ChartAvailability {

  private static final String CHART_FOLDER = "helm";
  private static final String MODULE_MARKER = "pom.xml";
  private static final String SOURCE_TREE_MARKER = "Dockerfile";

  private ChartAvailability() {}

  /**
   * Returns when the chart folder exists, fails when the folder is not the module folder or a
   * source tree has lost its chart, and skips the calling test when the tree is the CI mirror.
   *
   * @param moduleDir the service module folder, the working folder of the test run
   */
  static void requireChartOrSkip(Path moduleDir) {
    if (Files.isDirectory(moduleDir.resolve(CHART_FOLDER))) {
      return;
    }
    if (!Files.isRegularFile(moduleDir.resolve(MODULE_MARKER))) {
      fail(
          "No pom.xml here, so this is not the ii-ms module folder: check the working directory"
              + " of the tests (the helm chart is looked up in the module folder)");
    }
    if (Files.isRegularFile(moduleDir.resolve(SOURCE_TREE_MARKER))) {
      fail("The helm chart is missing from a source tree: the helm folder is not there");
    }
    assumeTrue(false, "The helm folder is not published in the CI mirror");
  }
}

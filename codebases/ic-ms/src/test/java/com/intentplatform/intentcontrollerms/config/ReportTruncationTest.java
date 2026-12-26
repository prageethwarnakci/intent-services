package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Codex CR-003: {@link PackagedJarStartupIT#report(List)} must not exceed its stated {@link
 * PackagedJarStartupIT#REPORT_CHARS} cap. A plain unit test (not an {@code *IT}) so it runs under
 * {@code surefire} without packaging the jar.
 */
class ReportTruncationTest {

  @Test
  void truncatesFromTheFailureMarkerWithinTheStatedCap() {
    String longLine = "x".repeat(PackagedJarStartupIT.REPORT_CHARS + 1_000);
    List<String> lines = List.of("APPLICATION FAILED TO START", longLine);

    String reported = PackagedJarStartupIT.report(lines);

    assertThat(reported.length()).isLessThanOrEqualTo(PackagedJarStartupIT.REPORT_CHARS);
    assertThat(reported).endsWith("...");
  }

  @Test
  void truncatesTheTailWithinTheStatedCapWhenNoFailureMarkerIsPresent() {
    String longLine = "y".repeat(PackagedJarStartupIT.REPORT_CHARS + 1_000);
    List<String> lines = List.of(longLine);

    String reported = PackagedJarStartupIT.report(lines);

    assertThat(reported.length()).isLessThanOrEqualTo(PackagedJarStartupIT.REPORT_CHARS);
    assertThat(reported).startsWith("...");
  }

  @Test
  void leavesAShortReportUntouched() {
    List<String> lines = List.of("short line one", "short line two");

    String reported = PackagedJarStartupIT.report(lines);

    assertThat(reported).isEqualTo("short line one" + System.lineSeparator() + "short line two");
  }
}

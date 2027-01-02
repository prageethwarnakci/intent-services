package com.intentplatform.intentcontrollerms.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The {@code Cache-Control} value of a GET answer (OpenSpec change {@code
 * cache-refresh-at-lifecycle}, task 2.5; ADR-019): {@code max-age} is the time the entry has left,
 * and the full configured time when that is unknown.
 */
class CacheControlHeadersTest {

  @Test
  @DisplayName("ADR-019: a known time left is the max-age")
  void usesTheTimeLeft() {
    assertThat(CacheControlHeaders.privateMaxAge(42L, 300)).isEqualTo("private, max-age=42");
  }

  @Test
  @DisplayName("ADR-019: an unknown time left falls back to the configured time")
  void fallsBackToTheConfiguredTime() {
    assertThat(CacheControlHeaders.privateMaxAge(null, 300)).isEqualTo("private, max-age=300");
  }

  @Test
  @DisplayName("ADR-019: a time left of zero seconds is served as zero, not as the configured time")
  void zeroSecondsLeftIsNotReplacedByTheConfiguredTime() {
    assertThat(CacheControlHeaders.privateMaxAge(0L, 60)).isEqualTo("private, max-age=0");
  }
}

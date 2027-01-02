package com.intentplatform.intentdefinitionms.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class HttpDatesTest {

  @Test
  void aSingleDigitDayHasTwoDigits() {
    assertThat(HttpDates.format(Instant.parse("2027-01-02T03:04:05Z")))
        .isEqualTo("Sat, 02 Jan 2027 03:04:05 GMT");
  }

  @Test
  void aTwoDigitDayAndTheEndOfADayAreTheFixedForm() {
    assertThat(HttpDates.format(Instant.parse("2026-04-18T23:59:59.999Z")))
        .isEqualTo("Sat, 18 Apr 2026 23:59:59 GMT");
  }

  @Test
  void theFormIsTheSameInEveryDefaultLocale() {
    java.util.Locale before = java.util.Locale.getDefault();
    try {
      java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"));
      assertThat(HttpDates.format(Instant.parse("2027-01-02T03:04:05Z")))
          .isEqualTo("Sat, 02 Jan 2027 03:04:05 GMT");
    } finally {
      java.util.Locale.setDefault(before);
    }
  }
}

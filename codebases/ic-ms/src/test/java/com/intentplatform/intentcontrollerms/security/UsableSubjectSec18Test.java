package com.intentplatform.intentcontrollerms.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * SEC-18 (issue 603): a usable {@code sub} is a JSON string as received with at least one code
 * point outside Unicode {@code White_Space} and the general categories {@code Cc} and {@code Cf}.
 * Written against the signature {@code UsableSubject.isUsable(Object)}, the shape ID MS already
 * has: the argument is the raw claim value, so a number or any other non-string is unusable.
 */
class UsableSubjectSec18Test {

  private static String cp(int codePoint) {
    return new String(Character.toChars(codePoint));
  }

  static List<Object> unusable() {
    return List.of(
        "",
        " ",
        "\t",
        " ",
        "　",
        "\u0085",
        " ​ ﻿\t",
        // Cf: zero-width and other format characters
        "​",
        "‌",
        "‍",
        "⁠",
        "﻿",
        "­",
        "‎",
        "‮",
        cp(0xE0001),
        "​‌‍⁠﻿",
        // Cc: control characters
        "\u0000",
        "\u0001",
        "\u001C",
        "\u007F",
        "\u009F",
        "\u0001\u007F\u009F",
        // Cc, Cf and White_Space together
        "\u0001 ​ \u007F",
        // not strings
        42,
        12345,
        -7,
        1.5,
        1.0,
        new BigInteger("123456789012345678901234567890"),
        true,
        false,
        List.of("a"),
        Map.of("a", "b"));
  }

  static List<Object> usable() {
    return List.of(
        "a",
        "ana‍maria",
        "mah‌moud",
        "​a",
        "a\u0001",
        "\u007Fa",
        " a-b ",
        "山田太郎",
        "route.wide@example.test",
        "urn:example:subject:raw-sub-7",
        "3f2b8c1e-9d4a-4e6b-8a57-1c0d2e9f4b36",
        // supplementary code points: a surrogate pair of a visible character is one visible code
        // point
        cp(0x1F600),
        "​" + cp(0x1F600) + "​",
        // symbols and marks outside Cc, Cf and White_Space stay usable
        "̀");
  }

  @ParameterizedTest
  @MethodSource("unusable")
  void rejectsSubjectWithoutAVisibleCodePointOrThatIsNotAString(Object subject) {
    assertThat(UsableSubject.isUsable(subject)).isFalse();
  }

  @Test
  void rejectsNull() {
    assertThat(UsableSubject.isUsable((Object) null)).isFalse();
  }

  @ParameterizedTest
  @MethodSource("usable")
  void acceptsSubjectWithAtLeastOneVisibleCodePoint(Object subject) {
    assertThat(UsableSubject.isUsable(subject)).isTrue();
  }
}

package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class UsableSubjectTest {

  static List<Object> unusable() {
    return List.of(
        "",
        " ",
        "\t",
        "\u00A0",
        "\u3000",
        "\u0085",
        "\u200B",
        "\uFEFF",
        "\u2060",
        "\u00AD",
        "\u202E",
        new String(Character.toChars(0xE0001)),
        "\u0000",
        " \u200B\u2003\uFEFF\t",
        42,
        1.5,
        -7,
        1.0,
        new BigInteger("123456789012345678901234567890"),
        true,
        List.of("a"),
        Map.of("a", "b"));
  }

  static List<Object> usable() {
    return List.of(
        "ana\u200Dmaria",
        "mah\u200Cmoud",
        "山田太郎",
        "route.wide@example.test",
        "urn:example:subject:route-wide-7",
        "3f2b8c1e-9d4a-4e6b-8a57-1c0d2e9f4b36",
        "a");
  }

  @ParameterizedTest
  @MethodSource("unusable")
  void rejectsSubjectWithoutAVisibleCharacterOrThatIsNotAString(Object subject) {
    assertThat(UsableSubject.isUsable(subject)).isFalse();
  }

  @Test
  void rejectsNull() {
    assertThat(UsableSubject.isUsable(null)).isFalse();
  }

  @ParameterizedTest
  @MethodSource("usable")
  void acceptsSubjectWithAtLeastOneOtherCharacter(Object subject) {
    assertThat(UsableSubject.isUsable(subject)).isTrue();
  }
}

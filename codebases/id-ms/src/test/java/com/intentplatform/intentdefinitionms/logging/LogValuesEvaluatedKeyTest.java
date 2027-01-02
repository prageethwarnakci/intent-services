package com.intentplatform.intentdefinitionms.logging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * How the key a group decision evaluated is stored (ID-AC-122; ID MS Design Brief section 7.7,
 * {@code specKey}): cut at 256 characters, each control character (U+0000 to U+001F and U+007F to
 * U+009F) replaced by {@code ?}, every other character kept. The log-line cleaning, {@link
 * LogValues#storable(String)}, still replaces everything outside printable ASCII.
 */
class LogValuesEvaluatedKeyTest {

  @Test
  @DisplayName("Each control character of both ranges becomes a question mark, at both ends")
  void eachControlCharacterBecomesAQuestionMark() {
    String key = "\u0000a\u001fb\u007fc\u0080d\u009f";

    assertThat(LogValues.withoutControlCharacters(key, 256)).isEqualTo("?a?b?c?d?");
  }

  @Test
  @DisplayName("The characters beside the control ranges and non-ASCII letters are kept")
  void charactersThatAreNotControlCharactersAreKept() {
    String key = " ~\u00a0\u00e9\u043a\u2028\ud83d\ude00";

    assertThat(LogValues.withoutControlCharacters(key, 256)).isEqualTo(key);
    assertThat(LogValues.storable(key)).as("the log line still cleans them").isEqualTo(" ~??????");
  }

  @Test
  @DisplayName("A key is cut at 256 characters, counted as code points, never inside a pair")
  void aKeyIsCutAt256CodePoints() {
    String pair = "\ud83d\ude00";
    String key = "k".repeat(255) + pair + pair;

    String stored = LogValues.withoutControlCharacters(key, 256);

    assertThat(stored).isEqualTo("k".repeat(255) + pair);
    assertThat(stored.codePointCount(0, stored.length())).isEqualTo(256);
  }

  @Test
  @DisplayName("A key within the limit is stored whole, and null stays null")
  void aKeyWithinTheLimitIsStoredWhole() {
    assertThat(LogValues.withoutControlCharacters("k".repeat(256), 256)).hasSize(256);
    assertThat(LogValues.withoutControlCharacters("", 256)).isEmpty();
    assertThat(LogValues.withoutControlCharacters(null, 256)).isNull();
  }
}

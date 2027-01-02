package com.intentplatform.intentdefinitionms.persistence;

/**
 * Text rules of ID MS specification section 3.3 that Java's own {@code trim} and {@code
 * Character.isWhitespace} do not give: trimming by the Unicode {@code White_Space} property, and
 * the two kinds of character the database cannot store.
 */
final class UnicodeText {

  private UnicodeText() {}

  /** True for a code point of the Unicode {@code White_Space} property. */
  static boolean isWhiteSpace(int codePoint) {
    return (codePoint >= 0x0009 && codePoint <= 0x000D)
        || codePoint == 0x0020
        || codePoint == 0x0085
        || codePoint == 0x00A0
        || codePoint == 0x1680
        || (codePoint >= 0x2000 && codePoint <= 0x200A)
        || codePoint == 0x2028
        || codePoint == 0x2029
        || codePoint == 0x202F
        || codePoint == 0x205F
        || codePoint == 0x3000;
  }

  /** Removes the leading and trailing {@code White_Space} characters. */
  static String trim(String value) {
    int start = 0;
    int end = value.length();
    while (start < end && isWhiteSpace(value.charAt(start))) {
      start++;
    }
    while (end > start && isWhiteSpace(value.charAt(end - 1))) {
      end--;
    }
    return value.substring(start, end);
  }

  /** True when the value is empty once trimmed. */
  static boolean isBlank(String value) {
    return trim(value).isEmpty();
  }

  /** True when the value holds U+0000 or a surrogate that is not half of a pair. */
  static boolean hasUnstorableCharacter(String value) {
    for (int index = 0; index < value.length(); index++) {
      char current = value.charAt(index);
      if (current == 0) {
        return true;
      }
      if (Character.isHighSurrogate(current)) {
        if (index + 1 < value.length() && Character.isLowSurrogate(value.charAt(index + 1))) {
          index++;
        } else {
          return true;
        }
      } else if (Character.isLowSurrogate(current)) {
        return true;
      }
    }
    return false;
  }
}

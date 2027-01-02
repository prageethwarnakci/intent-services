package com.intentplatform.intentcontrollerms.authorization;

import java.util.regex.Pattern;

/**
 * The one definition of the group id syntax (ADR-021 section 10.1): 2 to 128 characters after
 * lower-casing, which applies to ASCII letters only. The rules loader, the lookup group setting and
 * every later reader of the {@code x-group-id} header ask here, so they accept, refuse and fold
 * exactly the same values.
 */
public final class GroupIdSyntax {

  private static final Pattern SYNTAX = Pattern.compile("[a-z0-9][a-z0-9._-]{1,127}");

  private GroupIdSyntax() {}

  /**
   * Whether {@code received} is a group id once lower-cased by {@link #lowerCaseAscii}; {@code
   * null} is not. A non-ASCII character is never folded, so it always makes the value invalid.
   */
  public static boolean isValid(String received) {
    return received != null && SYNTAX.matcher(lowerCaseAscii(received)).matches();
  }

  /**
   * {@code value} with the ASCII letters {@code A} to {@code Z} lower-cased and every other
   * character unchanged. Unlike {@link String#toLowerCase}, no locale and no Unicode case mapping
   * applies, so a look-alike such as the Kelvin sign (U+212A) is never folded into {@code k}.
   */
  public static String lowerCaseAscii(String value) {
    char[] chars = value.toCharArray();
    for (int i = 0; i < chars.length; i++) {
      if (chars[i] >= 'A' && chars[i] <= 'Z') {
        chars[i] = (char) (chars[i] + ('a' - 'A'));
      }
    }
    return new String(chars);
  }
}

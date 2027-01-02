package com.intentplatform.intentcontrollerms.security;

import java.util.regex.Pattern;

/**
 * Single definition of a usable token {@code sub} (SEC-18): a JSON string as received, with at
 * least one character outside Unicode {@code White_Space} and the general categories Cc (control)
 * and Cf (format). Numbers, booleans, arrays, objects and null are never usable. This differs from
 * {@link String#isBlank()}, which follows {@link Character#isWhitespace(int)} and so accepts
 * U+0085, U+00A0, U+2007 and U+202F as visible while rejecting the control characters U+001C to
 * U+001F.
 */
public final class UsableSubject {

  private static final Pattern VISIBLE_CHARACTER =
      Pattern.compile("[^\\p{IsWhite_Space}\\p{Cc}\\p{Cf}]");

  private UsableSubject() {}

  public static boolean isUsable(Object subject) {
    return subject instanceof String value && VISIBLE_CHARACTER.matcher(value).find();
  }
}

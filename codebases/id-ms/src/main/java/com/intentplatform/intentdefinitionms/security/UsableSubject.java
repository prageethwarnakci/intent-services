package com.intentplatform.intentdefinitionms.security;

import java.util.regex.Pattern;

/**
 * A token subject is usable when it is a string with at least one character outside Unicode
 * White_Space and the general categories Cc and Cf.
 */
public final class UsableSubject {

  private static final Pattern VISIBLE_CHARACTER =
      Pattern.compile("[^\\p{IsWhite_Space}\\p{Cc}\\p{Cf}]");

  private UsableSubject() {}

  public static boolean isUsable(Object subject) {
    return subject instanceof String value && VISIBLE_CHARACTER.matcher(value).find();
  }
}

package com.intentplatform.intentdefinitionms.functional.support;

/**
 * Builds {@code specKey} values whose slug has an exact length, for the tests of the draft id and
 * ETag limits. The slug of a {@code specKey} is the lower-cased key with every run of characters
 * other than {@code a} to {@code z} and {@code 0} to {@code 9} replaced by one hyphen and the
 * hyphens at both ends removed, so a key of {@code n} copies of one lower-case letter has a slug of
 * exactly {@code n} characters. The draft id is the slug plus 18 characters.
 *
 * <p>The tests of one class pass a different letter for each test: the slug is part of the draft id
 * and of the lineage id, and the application context (and its database) is shared by every
 * functional test class in the same run, so two tests must not create drafts for the same key.
 */
public final class SlugLengthSpecKeys {

  private SlugLengthSpecKeys() {}

  /** A {@code specKey} of {@code slugLength} copies of {@code letter}; its slug is the same. */
  public static String ofSlugLength(char letter, int slugLength) {
    return String.valueOf(letter).repeat(slugLength);
  }
}

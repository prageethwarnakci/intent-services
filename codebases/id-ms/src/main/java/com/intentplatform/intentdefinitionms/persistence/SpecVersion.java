package com.intentplatform.intentdefinitionms.persistence;

import java.math.BigInteger;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The whole version of a specification, {@code v<MAJOR>.<MINOR>.<PATCH>}, as the author sends it
 * (ID MS Specification section 3.11). Each part is a whole number in decimal digits with no leading
 * zero, the major is above zero, and the text is at most {@value #MAX_LENGTH} characters, with no
 * pre-release or build label. The parts are held as {@link BigInteger} so that versions compare as
 * numbers, part by part, and a long part never overflows: {@code v1.10.0} is above {@code v1.9.0}.
 *
 * <p>ID MS stores the version as sent and never derives or rewrites one.
 */
public record SpecVersion(BigInteger major, BigInteger minor, BigInteger patch)
    implements Comparable<SpecVersion> {

  /** Maximum length of a version; matches the persisted version column size. */
  public static final int MAX_LENGTH = 64;

  // ASCII digits only: the class is spelled out so that no other script's digit is read as one.
  private static final Pattern FORM =
      Pattern.compile("v([1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)");

  public SpecVersion {
    Objects.requireNonNull(major, "major");
    Objects.requireNonNull(minor, "minor");
    Objects.requireNonNull(patch, "patch");
  }

  /** Reads a version, or returns empty for a missing value and for any text that is not one. */
  public static Optional<SpecVersion> parse(String text) {
    if (text == null || text.length() > MAX_LENGTH) {
      return Optional.empty();
    }
    Matcher matcher = FORM.matcher(text);
    if (!matcher.matches()) {
      return Optional.empty();
    }
    return Optional.of(
        new SpecVersion(
            new BigInteger(matcher.group(1)),
            new BigInteger(matcher.group(2)),
            new BigInteger(matcher.group(3))));
  }

  /** The version in the form the author sends it. */
  public String text() {
    return "v" + major + "." + minor + "." + patch;
  }

  @Override
  public int compareTo(SpecVersion other) {
    int byMajor = major.compareTo(other.major);
    if (byMajor != 0) {
      return byMajor;
    }
    int byMinor = minor.compareTo(other.minor);
    return byMinor != 0 ? byMinor : patch.compareTo(other.patch);
  }

  @Override
  public String toString() {
    return text();
  }
}

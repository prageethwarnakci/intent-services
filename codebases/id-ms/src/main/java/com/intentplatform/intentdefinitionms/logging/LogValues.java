package com.intentplatform.intentdefinitionms.logging;

/**
 * The one definition of how text chosen by a caller, such as the path of a request, is bounded and
 * cleaned before it is written to a log line or stored in an audit column: it is cut at a maximum
 * length and every character outside printable ASCII ({@code 0x20} to {@code 0x7e}) is replaced by
 * {@code ?}. A long path can then neither flood the log nor overflow a column, and a line feed, a
 * carriage return or another control character can neither split a log line nor forge one. The key
 * a group decision evaluated is stored by a rule of its own, {@link
 * #withoutControlCharacters(String, int)}, which keeps non-ASCII letters.
 *
 * <p>The class has no dependency on any other package of the service, so the error handling, the
 * security and the persistence packages can all use it.
 */
public final class LogValues {

  /** The length of the audit {@code operation} and {@code resource_id} columns. */
  public static final int PATH_LENGTH = 128;

  private LogValues() {}

  /**
   * A value derived from the request path, cut at {@link #PATH_LENGTH} and with every character
   * outside printable ASCII replaced. A space and {@code =} are kept, so an ordinary path is
   * unchanged.
   */
  public static String storable(String value) {
    return storable(value, PATH_LENGTH);
  }

  /**
   * {@code value} cut at {@code maxLength} and with every character outside printable ASCII
   * replaced.
   */
  public static String storable(String value, int maxLength) {
    if (value == null) {
      return null;
    }
    return printable(value.length() > maxLength ? value.substring(0, maxLength) : value);
  }

  /**
   * A key a group decision evaluated, as the audit {@code spec_key} column stores it: cut at {@code
   * maxLength} characters (code points, as the column counts them) and with each control character,
   * U+0000 to U+001F and U+007F to U+009F, replaced by {@code ?}. Every other character is kept, a
   * non-ASCII letter included (ID MS Design Brief section 7.7, {@code specKey}). A log line cleans
   * the key with {@link #storable(String)} instead.
   */
  public static String withoutControlCharacters(String value, int maxLength) {
    if (value == null) {
      return null;
    }
    StringBuilder result = new StringBuilder(Math.min(value.length(), maxLength * 2));
    int count = 0;
    for (int i = 0; i < value.length() && count < maxLength; count++) {
      int codePoint = value.codePointAt(i);
      if (Character.isISOControl(codePoint)) {
        result.append('?');
      } else {
        result.appendCodePoint(codePoint);
      }
      i += Character.charCount(codePoint);
    }
    return result.toString();
  }

  /**
   * {@code value} whole, with every character outside printable ASCII replaced. Used where a line
   * must carry the full value so a record can be rebuilt from it.
   */
  public static String printable(String value) {
    if (value == null) {
      return null;
    }
    StringBuilder result = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      result.append(c >= 0x20 && c <= 0x7e ? c : '?');
    }
    return result.toString();
  }
}

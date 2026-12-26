package com.intentplatform.intentdefinitionms.logging;

/**
 * The one definition of how text chosen by a caller, such as the path of a request, is bounded and
 * cleaned before it is written to a log line or stored in an audit column: it is cut at a maximum
 * length and every character outside printable ASCII ({@code 0x20} to {@code 0x7e}) is replaced by
 * {@code ?}. A long path can then neither flood the log nor overflow a column, and a line feed, a
 * carriage return or another control character can neither split a log line nor forge one.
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
    String bounded = value.length() > maxLength ? value.substring(0, maxLength) : value;
    StringBuilder result = new StringBuilder(bounded.length());
    for (int i = 0; i < bounded.length(); i++) {
      char c = bounded.charAt(i);
      result.append(c >= 0x20 && c <= 0x7e ? c : '?');
    }
    return result.toString();
  }
}

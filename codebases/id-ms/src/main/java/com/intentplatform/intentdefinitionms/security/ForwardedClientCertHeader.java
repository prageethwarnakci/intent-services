package com.intentplatform.intentdefinitionms.security;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Reads the peer identity from one {@code X-Forwarded-Client-Cert} value, the header that the ID MS
 * sidecar replaces on every request (ID MS Specification section 3.15, Gateway call; decision D2 of
 * the OpenSpec change {@code feat-1774-platform-binding-gateway-calls}).
 *
 * <p>The value is a list of elements separated by commas; an element is a list of {@code key=value}
 * fields separated by semicolons. A comma or a semicolon inside double quotes is text, and inside
 * double quotes a backslash makes the next character text. The value names a peer only when it
 * holds exactly one element with exactly one {@code URI} field (compared without regard to the case
 * of the key, and then written exactly {@code URI}) whose value is not empty. A value that cannot
 * be read this way (an unterminated quote, an empty field, a field without {@code =}) names no
 * peer. The URI is returned as written, quotes included, so it is compared byte for byte.
 */
final class ForwardedClientCertHeader {

  /** The header name; header names are case-insensitive. */
  static final String NAME = "X-Forwarded-Client-Cert";

  private static final String URI_KEY = "URI";

  private ForwardedClientCertHeader() {}

  /** The URI of the one element of {@code value}, or empty when the value names no one peer. */
  static Optional<String> uriOfSingleElement(String value) {
    if (value == null) {
      return Optional.empty();
    }
    List<String> elements = split(value, ',');
    if (elements == null || elements.size() != 1) {
      return Optional.empty();
    }
    List<String> fields = split(elements.get(0), ';');
    if (fields == null) {
      return Optional.empty();
    }
    String uri = null;
    for (String field : fields) {
      int equals = field.indexOf('=');
      if (equals <= 0) {
        return Optional.empty();
      }
      String key = field.substring(0, equals);
      if (key.toUpperCase(Locale.ROOT).equals(URI_KEY)) {
        if (uri != null || !key.equals(URI_KEY)) {
          return Optional.empty();
        }
        uri = field.substring(equals + 1);
      }
    }
    return uri == null || uri.isEmpty() ? Optional.empty() : Optional.of(uri);
  }

  /**
   * Splits {@code text} on {@code separator} outside double quotes, keeping empty parts. Returns
   * null when a quote is not closed or a backslash inside quotes escapes nothing.
   */
  private static List<String> split(String text, char separator) {
    List<String> parts = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    boolean quoted = false;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (quoted && c == '\\') {
        if (i + 1 == text.length()) {
          return null;
        }
        current.append(c).append(text.charAt(++i));
        continue;
      }
      if (c == '"') {
        quoted = !quoted;
      } else if (c == separator && !quoted) {
        parts.add(current.toString());
        current.setLength(0);
        continue;
      }
      current.append(c);
    }
    if (quoted) {
      return null;
    }
    parts.add(current.toString());
    return parts;
  }
}

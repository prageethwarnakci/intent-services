package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Reply;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;
import org.junit.jupiter.params.provider.Arguments;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;

/**
 * Requests whose {@code x-group-id} value is a sequence of bytes chosen by the test, sent over a
 * socket as written. An HTTP client library cannot send them: it refuses or rewrites a character
 * above U+00FF (the Kelvin sign, U+212A, is one), so over the client the header of such a test
 * reaches the service already mangled to a plain malformed value, which proves nothing about
 * non-ASCII characters. Written bytes are what a client that does not check its headers sends: the
 * UTF-8 form of a character, or one Latin-1 byte.
 *
 * <p>Every non-ASCII character in this file is a unicode escape.
 */
public final class GroupRawWire {

  private GroupRawWire() {}

  /** A group header value to send, with the name of the case. */
  public record HeaderValue(String name, byte[] bytes) {
    @Override
    public String toString() {
      return name;
    }
  }

  private static HeaderValue utf8(String name, String text) {
    return new HeaderValue(name, text.getBytes(StandardCharsets.UTF_8));
  }

  /** A value of printable ASCII characters only, as written. */
  public static HeaderValue ascii(String text) {
    return new HeaderValue("the ASCII value " + text, text.getBytes(StandardCharsets.US_ASCII));
  }

  /**
   * The Kelvin sign (U+212A) inside the id of an entry, as UTF-8: {@code String.toLowerCase} folds
   * it into {@code k}, so the value would resolve the entry {@code gk1} of the {@code
   * ASCII_LOOKUP_*} rules files.
   */
  public static final HeaderValue KELVIN_IN_ENTRY_ID =
      utf8("the Kelvin sign inside the id of an entry, as UTF-8", "g\u212A1");

  /**
   * The non-ASCII values of the lower-casing decision (answer 12), each as bytes a client would
   * send. The first folds into {@code gk1} under {@code String.toLowerCase}, the entry of the
   * {@code ASCII_LOOKUP_*} rules files; the others are named by the decision (the dotted capital I
   * and a fullwidth letter) or stand for any other non-ASCII character.
   */
  public static Stream<Arguments> nonAsciiValues() {
    return Stream.of(
        Arguments.of(utf8("the Kelvin sign inside the id of an entry, as UTF-8", "g\u212A1")),
        Arguments.of(
            utf8("the Kelvin sign and upper-case ASCII around it, as UTF-8", "G\u212A1-A")),
        Arguments.of(utf8("the Turkish dotted capital I, as UTF-8", "\u0130ab")),
        Arguments.of(utf8("a fullwidth capital A, as UTF-8", "g\uFF21")),
        Arguments.of(utf8("a katakana word, as UTF-8", "\u30B0\u30EB\u30FC\u30D7")),
        Arguments.of(
            new HeaderValue(
                "u with a diaeresis, as one Latin-1 byte",
                "gr\u00FCp".getBytes(StandardCharsets.ISO_8859_1))));
  }

  /** A {@code GET} with the given group header value; a {@code null} value sends no header. */
  public static Reply get(
      int port, String target, String token, String correlationId, HeaderValue group) {
    return exchange(port, "GET", target, token, correlationId, group, null);
  }

  /** A {@code POST} of a JSON body with the given group header value. */
  public static Reply post(
      int port,
      String target,
      String token,
      String correlationId,
      HeaderValue group,
      String jsonBody) {
    return exchange(port, "POST", target, token, correlationId, group, jsonBody);
  }

  /**
   * One request with the headers and the body of a {@link GroupFunctionalTestBase.Request}, sent
   * exactly once over a socket. The HTTP client of the functional tests re-sends a request after a
   * {@code 503} that carries {@code Retry-After}, after waiting that long, which is neither wanted
   * nor visible when a test asserts that a request failed.
   */
  public static Reply sendOnce(
      int port,
      String method,
      String target,
      HttpHeaders headers,
      String jsonBody,
      String correlationId) {
    byte[] body = jsonBody == null ? new byte[0] : jsonBody.getBytes(StandardCharsets.UTF_8);
    ByteArrayOutputStream request = new ByteArrayOutputStream();
    ascii(request, method + " " + target + " HTTP/1.1\r\n");
    ascii(request, "Host: localhost:" + port + "\r\n");
    headers.forEach(
        (name, values) -> values.forEach(value -> ascii(request, name + ": " + value + "\r\n")));
    if (jsonBody != null) {
      ascii(request, "Content-Length: " + body.length + "\r\n");
    }
    ascii(request, "Connection: close\r\n\r\n");
    request.writeBytes(body);
    try (Socket socket = new Socket("localhost", port)) {
      socket.setSoTimeout(15_000);
      socket.getOutputStream().write(request.toByteArray());
      socket.getOutputStream().flush();
      return parse(socket.getInputStream().readAllBytes(), correlationId);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Reply exchange(
      int port,
      String method,
      String target,
      String token,
      String correlationId,
      HeaderValue group,
      String jsonBody) {
    byte[] body = jsonBody == null ? new byte[0] : jsonBody.getBytes(StandardCharsets.UTF_8);
    ByteArrayOutputStream request = new ByteArrayOutputStream();
    ascii(request, method + " " + target + " HTTP/1.1\r\n");
    ascii(request, "Host: localhost:" + port + "\r\n");
    ascii(request, "Authorization: Bearer " + token + "\r\n");
    ascii(request, "X-Correlation-Id: " + correlationId + "\r\n");
    if (group != null) {
      ascii(request, "x-group-id: ");
      request.writeBytes(group.bytes());
      ascii(request, "\r\n");
    }
    if (jsonBody != null) {
      ascii(request, "Content-Type: application/json\r\n");
      ascii(request, "Content-Length: " + body.length + "\r\n");
    }
    ascii(request, "Connection: close\r\n\r\n");
    request.writeBytes(body);

    try (Socket socket = new Socket("localhost", port)) {
      socket.setSoTimeout(15_000);
      socket.getOutputStream().write(request.toByteArray());
      socket.getOutputStream().flush();
      return parse(socket.getInputStream().readAllBytes(), correlationId);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void ascii(ByteArrayOutputStream out, String text) {
    out.writeBytes(text.getBytes(StandardCharsets.ISO_8859_1));
  }

  private static Reply parse(byte[] all, String correlationId) {
    int split = indexOfBlankLine(all);
    String head = new String(all, 0, split < 0 ? all.length : split, StandardCharsets.ISO_8859_1);
    byte[] rawBody = split < 0 ? new byte[0] : slice(all, split + 4);
    String[] lines = head.split("\r\n");
    int status = Integer.parseInt(lines[0].split(" ", 3)[1]);
    HttpHeaders headers = new HttpHeaders();
    for (int i = 1; i < lines.length; i++) {
      int colon = lines[i].indexOf(':');
      if (colon > 0) {
        headers.add(lines[i].substring(0, colon).trim(), lines[i].substring(colon + 1).trim());
      }
    }
    byte[] decoded =
        "chunked".equalsIgnoreCase(headers.getFirst(HttpHeaders.TRANSFER_ENCODING))
            ? dechunk(rawBody)
            : rawBody;
    String text = new String(decoded, StandardCharsets.UTF_8);
    return new Reply(
        new ResponseEntity<>(text, headers, HttpStatusCode.valueOf(status)), correlationId);
  }

  private static int indexOfBlankLine(byte[] all) {
    for (int i = 0; i + 3 < all.length; i++) {
      if (all[i] == '\r' && all[i + 1] == '\n' && all[i + 2] == '\r' && all[i + 3] == '\n') {
        return i;
      }
    }
    return -1;
  }

  private static byte[] slice(byte[] bytes, int from) {
    byte[] out = new byte[Math.max(0, bytes.length - from)];
    System.arraycopy(bytes, from, out, 0, out.length);
    return out;
  }

  private static byte[] dechunk(byte[] chunked) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int position = 0;
    while (position < chunked.length) {
      int lineEnd = position;
      while (lineEnd < chunked.length && chunked[lineEnd] != '\n') {
        lineEnd++;
      }
      String sizeLine =
          new String(chunked, position, lineEnd - position, StandardCharsets.ISO_8859_1);
      String hex = sizeLine.split(";", 2)[0].trim();
      int length = hex.isEmpty() ? 0 : Integer.parseInt(hex, 16);
      if (length == 0) {
        break;
      }
      out.write(chunked, lineEnd + 1, length);
      position = lineEnd + 1 + length + 2; // the chunk and the CRLF after it
    }
    return out.toByteArray();
  }
}

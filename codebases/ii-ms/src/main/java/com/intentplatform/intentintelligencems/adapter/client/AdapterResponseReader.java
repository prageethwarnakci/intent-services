package com.intentplatform.intentintelligencems.adapter.client;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads an adapter response body in a fixed order: decode the content coding, pass the decoded
 * stream through the size seam, check structural depth without recursion, then parse.
 *
 * <p>The depth check is a byte scanner over the stream the seam returns. It runs while the body is
 * buffered and stops reading as soon as the 65th level opens, so a hostile body is neither drained
 * nor handed to the parser. Buffering the seam-limited stream once is what lets the check precede
 * the parse without a second read of the connection. The reader holds no state between calls; one
 * instance serves many threads.
 */
public final class AdapterResponseReader {

  /** The content coding is present and not gzip, or the body is not the gzip it declares. */
  public static final String RESP_ENCODING = "RESP_ENCODING";

  /** The decoded body is larger than the size cap. */
  public static final String RESP_SIZE_LIMIT = "RESP_SIZE_LIMIT";

  /** The decoded body is nested more than 64 levels deep. */
  public static final String RESP_DEPTH_LIMIT = "RESP_DEPTH_LIMIT";

  /** The decoded body is empty or only whitespace. */
  public static final String RESP_EMPTY = "RESP_EMPTY";

  /** The decoded body is not one well-formed UTF-8 JSON document. */
  public static final String RESP_MALFORMED = "RESP_MALFORMED";

  private static final int MAX_DEPTH = 64;
  private static final int CHUNK_BYTES = 8 * 1024;

  /** The stage between decoding and the depth check, which bounds how much of the body is read. */
  @FunctionalInterface
  public interface SizeSeam {
    SizeSeam PASS_THROUGH = decoded -> decoded;

    InputStream apply(InputStream decoded);

    /**
     * A seam that rejects a stream with RESP_SIZE_LIMIT as soon as it yields more than {@code
     * capBytes}, having taken no more than one byte past the cap from it.
     */
    static SizeSeam capped(long capBytes) {
      if (capBytes <= 0) {
        throw new IllegalArgumentException("the size cap must be positive");
      }
      return decoded -> new CappedInputStream(decoded, capBytes);
    }
  }

  /** A body rejected by the read, with the rule that rejected it (for example RESP_DEPTH_LIMIT). */
  public static final class ResponseRejectedException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final String rule;

    public ResponseRejectedException(String rule, String message) {
      super(message);
      this.rule = rule;
    }

    public String rule() {
      return rule;
    }
  }

  private final SizeSeam sizeSeam;
  private final JsonMapper mapper =
      JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

  public AdapterResponseReader(SizeSeam sizeSeam) {
    this.sizeSeam = Objects.requireNonNull(sizeSeam, "sizeSeam");
  }

  /**
   * Decodes (gzip, or no content coding at all; any other value is rejected), passes the decoded
   * stream through the size seam, checks depth without recursion, then parses.
   *
   * @throws ResponseRejectedException when the body is rejected; the rule names the check
   * @throws UncheckedIOException when the stream itself fails, for example because the caller
   *     closed it at its deadline; this is a transport failure, not a rejection of the body
   */
  public JsonNode read(InputStream body, String contentEncoding) {
    boolean gzip = decodesGzip(contentEncoding);
    SourceGuard source = new SourceGuard(body);
    InputStream decoded = null;
    InputStream checked = null;
    try {
      decoded = gzip ? new GZIPInputStream(source) : source;
      checked = sizeSeam.apply(decoded);
      return parse(bufferWhileScanningDepth(checked));
    } catch (IOException e) {
      throw failure(e, source, gzip);
    } finally {
      closeQuietly(checked);
      closeQuietly(decoded);
    }
  }

  private static boolean decodesGzip(String contentEncoding) {
    // Only an absent header is a plain body; a present header that is not gzip, identity and empty
    // values included, is outside the contract.
    if (contentEncoding == null) {
      return false;
    }
    if (contentEncoding.equalsIgnoreCase("gzip")) {
      return true;
    }
    throw new ResponseRejectedException(RESP_ENCODING, "the content encoding is not supported");
  }

  private static byte[] bufferWhileScanningDepth(InputStream in) throws IOException {
    DepthScanner depth = new DepthScanner();
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    byte[] chunk = new byte[CHUNK_BYTES];
    int count;
    while ((count = in.read(chunk)) != -1) {
      depth.scan(chunk, count);
      buffer.write(chunk, 0, count);
    }
    return buffer.toByteArray();
  }

  private JsonNode parse(byte[] bytes) {
    if (isBlank(bytes)) {
      throw new ResponseRejectedException(RESP_EMPTY, "the response body is empty");
    }
    // Strict UTF-8 decoding keeps the byte scanner and the parser reading the same characters.
    String text;
    try {
      text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(bytes))
              .toString();
    } catch (CharacterCodingException e) {
      throw new ResponseRejectedException(RESP_MALFORMED, "the response body is not valid UTF-8");
    }
    try {
      return mapper.readTree(text);
    } catch (JacksonException e) {
      throw new ResponseRejectedException(RESP_MALFORMED, "the response body is not valid JSON");
    }
  }

  private static boolean isBlank(byte[] bytes) {
    for (byte b : bytes) {
      if (b != ' ' && b != '\t' && b != '\n' && b != '\r') {
        return false;
      }
    }
    return true;
  }

  /**
   * A failure of the underlying stream is a transport failure. Only a gzip layer that finds its own
   * input invalid, while the stream beneath it was healthy, is a rejected body.
   */
  private static RuntimeException failure(IOException e, SourceGuard source, boolean gzip) {
    boolean invalidGzip = e instanceof ZipException || e instanceof EOFException;
    if (gzip && invalidGzip && source.failure == null) {
      return new ResponseRejectedException(RESP_ENCODING, "the body is not valid gzip");
    }
    return new UncheckedIOException("the response body could not be read", e);
  }

  private static void closeQuietly(InputStream stream) {
    if (stream == null) {
      return;
    }
    try {
      stream.close();
    } catch (IOException closeFailure) {
      // The result of the read is already decided; a failing close adds nothing to it.
    }
  }

  /**
   * Iterative structural scan of JSON bytes: brackets and braces count, strings (with escapes) and
   * keys do not. Multi-byte UTF-8 sequences never contain a structural byte, so the scan is exact
   * on valid UTF-8; a body the parser would reject is rejected there.
   */
  private static final class DepthScanner {
    private int depth;
    private boolean inString;
    private boolean escaped;

    void scan(byte[] chunk, int length) {
      for (int i = 0; i < length; i++) {
        byte b = chunk[i];
        if (inString) {
          if (escaped) {
            escaped = false;
          } else if (b == '\\') {
            escaped = true;
          } else if (b == '"') {
            inString = false;
          }
        } else if (b == '"') {
          inString = true;
        } else if (b == '{' || b == '[') {
          depth++;
          if (depth > MAX_DEPTH) {
            throw new ResponseRejectedException(
                RESP_DEPTH_LIMIT, "the response body is nested deeper than " + MAX_DEPTH);
          }
        } else if ((b == '}' || b == ']') && depth > 0) {
          depth--;
        }
      }
    }
  }

  /**
   * Remembers a failure of the caller's stream so a transport error is never mistaken for a bad
   * body, and leaves closing to the caller, which owns the connection and its deadline.
   */
  private static final class SourceGuard extends FilterInputStream {
    private IOException failure;

    SourceGuard(InputStream in) {
      super(in);
    }

    @Override
    public int read() throws IOException {
      try {
        return super.read();
      } catch (IOException e) {
        throw remember(e);
      }
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      try {
        return super.read(buffer, offset, length);
      } catch (IOException e) {
        throw remember(e);
      }
    }

    @Override
    public int available() throws IOException {
      try {
        return super.available();
      } catch (IOException e) {
        throw remember(e);
      }
    }

    @Override
    public void close() {
      // The caller closes the body it handed in.
    }

    private IOException remember(IOException e) {
      failure = e;
      return e;
    }
  }
}

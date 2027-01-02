package com.intentplatform.intentintelligencems.adapter.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentintelligencems.adapter.client.AdapterResponseReader.ResponseRejectedException;
import com.intentplatform.intentintelligencems.adapter.client.AdapterResponseReader.SizeSeam;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/**
 * The read of a response body, in the order decode, size seam, depth, parse (II-AC-051, II-AC-056;
 * plan B5, design S1 to S3). The reader checks depth over the decoded bytes without recursion and
 * stops as soon as the depth passes 64.
 */
class AdapterResponseReaderTest {

  private static final String RESP_DEPTH_LIMIT = "RESP_DEPTH_LIMIT";
  private static final int DEPTH_LIMIT = 64;
  private static final int CAP = 100_000;

  private static final byte[] HOSPITAL_RESPONSE = bytesOf("resolve-response-hospital.json");

  private final AdapterResponseReader reader = new AdapterResponseReader(SizeSeam.PASS_THROUGH);

  // ---- depth [II-AC-051] ----

  @Test
  void depth64Accepted_depth65RejectedEarly_noRecursion() {
    // Exactly 64 levels, top-level value counting as level 1: read, whatever the container mix.
    for (String shape : new String[] {"arrays", "objects", "mixed"}) {
      byte[] at64 = nested(shape, DEPTH_LIMIT, "1");
      assertThat(reader.read(stream(at64), null))
          .as("%s at depth 64", shape)
          .isEqualTo(ContractFiles.MAPPER.readTree(at64));
    }

    // 65 levels: rejected with the depth rule, whatever the container mix.
    for (String shape : new String[] {"arrays", "objects", "mixed"}) {
      byte[] at65 = nested(shape, DEPTH_LIMIT + 1, "1");
      assertThatThrownBy(() -> reader.read(stream(at65), null))
          .as("%s at depth 65", shape)
          .isInstanceOfSatisfying(
              ResponseRejectedException.class,
              e -> assertThat(e.rule()).isEqualTo(RESP_DEPTH_LIMIT));
    }

    // The contract's own 64-level example is read in full.
    byte[] depth64Example = bytesOf("resolve-response-box-migration-depth-64.json");
    assertThat(reader.read(stream(depth64Example), null))
        .isEqualTo(ContractFiles.MAPPER.readTree(depth64Example));
  }

  @Test
  void depth65_rejectedAsSoonAsDepthPasses64_theRestOfTheBodyIsNotRead() {
    // 65 opening brackets followed by a 4 MiB tail the reader must never ask for.
    CountingStream body = new CountingStream(DEPTH_LIMIT + 1, 4L * 1024 * 1024);

    assertThatThrownBy(() -> reader.read(body, null))
        .isInstanceOfSatisfying(
            ResponseRejectedException.class, e -> assertThat(e.rule()).isEqualTo(RESP_DEPTH_LIMIT));

    // Buffers aside, the read stopped at the 65th level instead of draining the body first.
    assertThat(body.delivered()).as("bytes taken from the body").isLessThan(128 * 1024);
  }

  @Test
  void depth10000_cleanRejectionNotAStackOverflow_inAThreadWithASmallStack() throws Exception {
    for (String shape : new String[] {"arrays", "objects", "mixed"}) {
      byte[] deep = nested(shape, 10_000, "1");
      AtomicReference<Throwable> outcome = new AtomicReference<>();
      Thread thread =
          new Thread(
              null,
              () -> {
                try {
                  reader.read(stream(deep), null);
                } catch (Throwable t) {
                  outcome.set(t);
                }
              },
              "small-stack-reader",
              256 * 1024);
      thread.start();
      thread.join(15_000);

      assertThat(thread.isAlive()).as("%s: the read finished", shape).isFalse();
      assertThat(outcome.get())
          .as("%s at depth 10000", shape)
          .isInstanceOfSatisfying(
              ResponseRejectedException.class,
              e -> assertThat(e.rule()).isEqualTo(RESP_DEPTH_LIMIT));
    }
  }

  @Test
  void depthCountsStructureOnly_bracketsQuotesAndBackslashesInStringsAndKeysDoNotCount() {
    // A string and a key full of brackets, an escaped quote and an escaped backslash right before
    // the closing quote: none of it is structure.
    String noisyValue = "\"[[[[{{{{ \\\" [[[[ \\\\\"";
    String noisyKey = "\"k[[[{{ \\\" ]]\"";
    byte[] at64 = nestedObjects(DEPTH_LIMIT, noisyKey, noisyValue);
    byte[] at65 = nestedObjects(DEPTH_LIMIT + 1, noisyKey, noisyValue);

    assertThat(reader.read(stream(at64), null)).isEqualTo(ContractFiles.MAPPER.readTree(at64));
    assertThatThrownBy(() -> reader.read(stream(at65), null))
        .isInstanceOfSatisfying(
            ResponseRejectedException.class, e -> assertThat(e.rule()).isEqualTo(RESP_DEPTH_LIMIT));

    // A shallow body whose strings hold hundreds of brackets is not deep.
    String shallow = "{\"a\":\"" + "[".repeat(500) + "\",\"b\":\"" + "{".repeat(500) + "\"}";
    assertThat(reader.read(stream(shallow.getBytes(StandardCharsets.UTF_8)), null))
        .isEqualTo(ContractFiles.MAPPER.readTree(shallow));
  }

  @Test
  void malformedBody_rejectedAsAResponse_notLeakedAsAParserException() {
    for (String malformed : new String[] {"{\"a\":", "not json", ""}) {
      assertThatThrownBy(
              () -> reader.read(stream(malformed.getBytes(StandardCharsets.UTF_8)), null))
          .as("body [%s]", malformed)
          .isInstanceOfSatisfying(
              ResponseRejectedException.class, e -> assertThat(e.rule()).isNotBlank());
    }
  }

  // ---- content encoding and the size seam [II-AC-056] ----

  @Test
  void gzipDecoded_absentHeaderIsPlain_otherEncodingRejected_seamSeesDecodedBytes() {
    JsonNode expected = ContractFiles.MAPPER.readTree(HOSPITAL_RESPONSE);

    // gzip is decoded, and the seam is handed the DECODED stream, not the compressed bytes.
    RecordingSeam gzipSeam = new RecordingSeam();
    byte[] compressed = gzip(HOSPITAL_RESPONSE);
    assertThat(compressed).isNotEqualTo(HOSPITAL_RESPONSE);
    assertThat(new AdapterResponseReader(gzipSeam).read(stream(compressed), "gzip"))
        .isEqualTo(expected);
    assertThat(gzipSeam.seen).hasSize(1);
    assertThat(gzipSeam.seen.get(0)).isEqualTo(HOSPITAL_RESPONSE);

    // Only an ABSENT Content-Encoding (null) is plain: accepted, the seam sees the bytes as sent.
    // Contract section 3 and the section 8 Encoding row: a value that is neither gzip nor absent
    // is rejected, `identity` and an empty value included.
    RecordingSeam plainSeam = new RecordingSeam();
    assertThat(new AdapterResponseReader(plainSeam).read(stream(HOSPITAL_RESPONSE), null))
        .isEqualTo(expected);
    assertThat(plainSeam.seen).hasSize(1);
    assertThat(plainSeam.seen.get(0)).isEqualTo(HOSPITAL_RESPONSE);
  }

  @ParameterizedTest
  @ValueSource(strings = {"gzip", "GZip", "GZIP"})
  void gzip_contentCodingIsCaseInsensitive(String encoding) {
    assertThat(reader.read(stream(gzip(HOSPITAL_RESPONSE)), encoding))
        .isEqualTo(ContractFiles.MAPPER.readTree(HOSPITAL_RESPONSE));
  }

  @ParameterizedTest
  @NullSource
  void plainBody_acceptedOnlyWhenTheContentEncodingIsAbsent(String encoding) {
    assertThat(reader.read(stream(HOSPITAL_RESPONSE), encoding))
        .isEqualTo(ContractFiles.MAPPER.readTree(HOSPITAL_RESPONSE));
  }

  // CR-005: contract section 3 and the section 8 Encoding row reject "a Content-Encoding that is
  // neither gzip nor absent", so identity, an empty value and a blank value are rejected too.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "identity",
        "Identity",
        "IDENTITY",
        "",
        " ",
        "\t",
        "x-gzip",
        "X-Gzip",
        "br",
        "deflate",
        "zstd",
        "compress",
        "unknown",
        "gzip, br",
        "br, gzip",
        "gzip, gzip",
        "identity, gzip",
        "gzip, identity"
      })
  void anyOtherContentEncoding_rejectedWithRespEncoding_beforeTheSeamIsReached(String encoding) {
    RecordingSeam seam = new RecordingSeam();
    AdapterResponseReader strict = new AdapterResponseReader(seam);

    assertThatThrownBy(() -> strict.read(stream(HOSPITAL_RESPONSE), encoding))
        .as("encoding [%s]", encoding)
        .isInstanceOfSatisfying(
            ResponseRejectedException.class,
            e -> assertThat(e.rule()).isEqualTo(AdapterResponseReader.RESP_ENCODING));
    assertThat(seam.seen).as("the seam was not called").isEmpty();
  }

  @Test
  void gzipDeclaredButBodyNotGzip_rejected() {
    assertThatThrownBy(() -> reader.read(stream(HOSPITAL_RESPONSE), "gzip"))
        .isInstanceOfSatisfying(
            ResponseRejectedException.class, e -> assertThat(e.rule()).isNotBlank());
  }

  @Test
  void seamRunsBetweenDecodingAndDepth_itsOutputIsWhatIsChecked_itsRejectionPropagates() {
    // The seam's output is what the depth check and the parse see.
    SizeSeam swap = decoded -> stream("{\"replaced\":true}".getBytes(StandardCharsets.UTF_8));
    assertThat(new AdapterResponseReader(swap).read(stream(HOSPITAL_RESPONSE), null))
        .isEqualTo(ContractFiles.MAPPER.readTree("{\"replaced\":true}"));

    // A body that is shallow when decoded but deep after the seam is rejected for depth: the
    // depth check runs after the seam, on the seam's stream.
    byte[] deep = nested("arrays", DEPTH_LIMIT + 1, "1");
    SizeSeam deepen = decoded -> stream(deep);
    assertThatThrownBy(
            () -> new AdapterResponseReader(deepen).read(stream(HOSPITAL_RESPONSE), null))
        .isInstanceOfSatisfying(
            ResponseRejectedException.class, e -> assertThat(e.rule()).isEqualTo(RESP_DEPTH_LIMIT));

    // A deep body still passes through the seam first, so a later size cap sees every body.
    RecordingSeam seam = new RecordingSeam();
    assertThatThrownBy(() -> new AdapterResponseReader(seam).read(stream(deep), null))
        .isInstanceOf(ResponseRejectedException.class);
    assertThat(seam.seen).hasSize(1);

    // A rejection raised by the seam (the size cap of a later change) reaches the caller as is.
    ResponseRejectedException tooBig =
        new ResponseRejectedException("RESP_SIZE_LIMIT", "over the cap");
    SizeSeam cap =
        decoded -> {
          throw tooBig;
        };
    assertThatThrownBy(() -> new AdapterResponseReader(cap).read(stream(HOSPITAL_RESPONSE), null))
        .isSameAs(tooBig);
  }

  // ---- size cap [II-AC-032, II-AC-056] ----

  @Test
  void sizeCap_decodedBodyOfExactlyTheCapAccepted_plainAndGzip() {
    AdapterResponseReader capped = new AdapterResponseReader(SizeSeam.capped(CAP));
    byte[] atCap = jsonOfSize(CAP);
    JsonNode expected = ContractFiles.MAPPER.readTree(atCap);

    assertThat(capped.read(stream(atCap), null)).as("plain").isEqualTo(expected);
    assertThat(capped.read(stream(gzip(atCap)), "gzip")).as("gzip").isEqualTo(expected);
  }

  @Test
  void sizeCap_decodedBodyOneByteOverRejected_plainAndGzip() {
    AdapterResponseReader capped = new AdapterResponseReader(SizeSeam.capped(CAP));
    byte[] overCap = jsonOfSize(CAP + 1);
    byte[] compressed = gzip(overCap);
    // The compressed body is far below the cap: only the decoded count can reject it.
    assertThat(compressed.length).isLessThan(CAP / 100);

    assertSizeRejected(() -> capped.read(stream(overCap), null));
    assertSizeRejected(() -> capped.read(stream(compressed), "gzip"));
  }

  @Test
  void sizeCap_readingStopsAtCapPlusOne_theRestOfThePlainBodyIsNotRead() {
    // "[1,1,1,..." for 4 MiB: shallow, so only the size cap can stop the read.
    CountingStream body = new CountingStream(1, 4L * 1024 * 1024);

    assertSizeRejected(() -> new AdapterResponseReader(SizeSeam.capped(CAP)).read(body, null));

    assertThat(body.delivered()).as("bytes taken from the body").isEqualTo(CAP + 1L);
  }

  @Test
  void sizeCap_readingStopsAtCapPlusOne_ofTheDecodedStream() {
    CountingStream decodedBytes = new CountingStream(1, 4L * 1024 * 1024);
    SizeSeam instrumented = ignored -> SizeSeam.capped(CAP).apply(decodedBytes);

    assertSizeRejected(
        () -> new AdapterResponseReader(instrumented).read(stream(HOSPITAL_RESPONSE), null));

    assertThat(decodedBytes.delivered()).as("decoded bytes taken").isEqualTo(CAP + 1L);
  }

  @Test
  void sizeCap_smallCompressedBodyExpandingFarPastTheCap_rejectedAfterCapPlusOneDecodedBytes() {
    byte[] bomb = gzip(jsonOfSize(16 * 1024 * 1024));
    assertThat(bomb.length).isLessThan(64 * 1024);
    AtomicLong decodedTaken = new AtomicLong();
    SizeSeam counted =
        decoded ->
            SizeSeam.capped(CAP)
                .apply(
                    new FilterInputStream(decoded) {
                      @Override
                      public int read() throws IOException {
                        int next = super.read();
                        decodedTaken.addAndGet(next < 0 ? 0 : 1);
                        return next;
                      }

                      @Override
                      public int read(byte[] buffer, int offset, int length) throws IOException {
                        int count = super.read(buffer, offset, length);
                        decodedTaken.addAndGet(Math.max(count, 0));
                        return count;
                      }
                    });

    assertSizeRejected(() -> new AdapterResponseReader(counted).read(stream(bomb), "gzip"));

    assertThat(decodedTaken.get()).as("decoded bytes taken").isEqualTo(CAP + 1L);
  }

  @Test
  void sizeCap_singleByteReads_acceptExactlyTheCapAndRejectOneByteOver() throws IOException {
    SizeSeam seam = SizeSeam.capped(3);

    try (InputStream atCap = seam.apply(stream(new byte[3]))) {
      for (int i = 0; i < 3; i++) {
        assertThat(atCap.read()).isZero();
      }
      assertThat(atCap.read()).as("end of the body").isEqualTo(-1);
    }
    try (InputStream overCap = seam.apply(stream(new byte[4]))) {
      for (int i = 0; i < 3; i++) {
        assertThat(overCap.read()).isZero();
      }
      assertSizeRejected(overCap::read);
    }
  }

  // ---- helpers ----

  private static void assertSizeRejected(ThrowingCallable read) {
    assertThatThrownBy(read)
        .isInstanceOfSatisfying(
            ResponseRejectedException.class,
            e -> assertThat(e.rule()).isEqualTo(AdapterResponseReader.RESP_SIZE_LIMIT));
  }

  /** A JSON object of exactly {@code size} bytes. */
  private static byte[] jsonOfSize(int size) {
    String open = "{\"pad\":\"";
    String close = "\"}";
    return (open + "a".repeat(size - open.length() - close.length()) + close)
        .getBytes(StandardCharsets.UTF_8);
  }

  private static InputStream stream(byte[] bytes) {
    return new ByteArrayInputStream(bytes);
  }

  private static byte[] bytesOf(String validExample) {
    try {
      return Files.readAllBytes(ContractFiles.VALID.resolve(validExample));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + validExample, e);
    }
  }

  private static byte[] gzip(byte[] plain) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
      gz.write(plain);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  /**
   * A body of exactly {@code depth} levels around {@code leaf}; the top-level value is level 1.
   * Shapes are arrays only, objects only, or objects and arrays alternating.
   */
  private static byte[] nested(String shape, int depth, String leaf) {
    StringBuilder open = new StringBuilder();
    List<String> closers = new ArrayList<>();
    for (int level = 1; level <= depth; level++) {
      boolean array = shape.equals("arrays") || (shape.equals("mixed") && level % 2 == 1);
      open.append(array ? "[" : "{\"a\":");
      closers.add(array ? "]" : "}");
    }
    StringBuilder close = new StringBuilder();
    for (int i = closers.size() - 1; i >= 0; i--) {
      close.append(closers.get(i));
    }
    return (open + leaf + close).getBytes(StandardCharsets.UTF_8);
  }

  /** Objects nested to {@code depth} levels, the innermost one holding {@code key: value}. */
  private static byte[] nestedObjects(int depth, String key, String value) {
    StringBuilder body = new StringBuilder();
    for (int level = 1; level < depth; level++) {
      body.append('{').append(key).append(':');
    }
    body.append('{').append(key).append(':').append(value).append('}');
    body.append("}".repeat(depth - 1));
    return body.toString().getBytes(StandardCharsets.UTF_8);
  }

  /** A seam that records the bytes handed to it and passes them on unchanged. */
  private static final class RecordingSeam implements SizeSeam {
    private final List<byte[]> seen = new ArrayList<>();

    @Override
    public InputStream apply(InputStream decoded) {
      try {
        byte[] all = decoded.readAllBytes();
        seen.add(all);
        return new ByteArrayInputStream(all);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  /** {@code opening} bracket characters, then {@code tail} filler bytes, counting what is taken. */
  private static final class CountingStream extends InputStream {
    private final int opening;
    private final long total;
    private long delivered;

    CountingStream(int opening, long tail) {
      this.opening = opening;
      this.total = opening + tail;
    }

    long delivered() {
      return delivered;
    }

    @Override
    public int read() {
      if (delivered >= total) {
        return -1;
      }
      int next = delivered < opening ? '[' : (delivered % 2 == 0 ? '1' : ',');
      delivered++;
      return next;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) {
      if (length == 0) {
        return 0;
      }
      int count = 0;
      while (count < length) {
        int next = read();
        if (next < 0) {
          break;
        }
        buffer[offset + count++] = (byte) next;
      }
      return count == 0 ? -1 : count;
    }
  }
}

package com.intentplatform.intentcontrollerms.persistence;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;
import org.apache.kafka.common.compress.Compression;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.record.CompressionType;
import org.apache.kafka.common.record.MemoryRecords;
import org.apache.kafka.common.record.MemoryRecordsBuilder;
import org.apache.kafka.common.record.Record;
import org.apache.kafka.common.record.RecordBatch;
import org.apache.kafka.common.record.TimestampType;
import org.apache.kafka.common.utils.BufferSupplier;
import org.apache.kafka.common.utils.CloseableIterator;
import org.apache.kafka.common.utils.Utils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Round-trips LZ4, Snappy and Zstandard record batches through Kafka's own record API.
 *
 * <p>The codec libraries (lz4-java, snappy-java, zstd-jni) are transitive runtime dependencies of
 * kafka-clients, pinned in the pom for security fixes. {@link IntentProjectionEventListener} is a
 * live Kafka consumer, and a consumer decompresses whatever codec the producer chose, so this
 * proves that Kafka's compress and decompress path works with the pinned library versions. The
 * payloads are large enough to span several compression blocks.
 */
class KafkaCodecRoundTripTest {

  private static final long BASE_OFFSET = 100L;
  private static final long BASE_TIMESTAMP = 1_700_000_000_000L;
  private static final int RECORD_COUNT = 5;
  private static final int PAYLOAD_REPEATS = 300;

  @ParameterizedTest
  @EnumSource(
      value = CompressionType.class,
      names = {"LZ4", "SNAPPY", "ZSTD"})
  @DisplayName("a compressed batch reads back with every offset, key, value and header intact")
  void compressedBatchReadsBackUnchanged(CompressionType codec) {
    MemoryRecordsBuilder builder =
        MemoryRecords.builder(
            ByteBuffer.allocate(64 * 1024),
            Compression.of(codec).build(),
            TimestampType.CREATE_TIME,
            BASE_OFFSET);
    for (int i = 0; i < RECORD_COUNT; i++) {
      builder.append(BASE_TIMESTAMP + i, key(i), value(i), headers(i));
    }
    MemoryRecords records = builder.build();

    RecordBatch batch = records.batches().iterator().next();
    batch.ensureValid();
    assertThat(batch.compressionType()).isEqualTo(codec);
    assertThat(records.sizeInBytes()).isLessThan(builder.uncompressedBytesWritten());

    int read = 0;
    try (CloseableIterator<Record> iterator = batch.streamingIterator(BufferSupplier.create())) {
      while (iterator.hasNext()) {
        assertRecord(iterator.next(), read++);
      }
    }
    assertThat(read).isEqualTo(RECORD_COUNT);
  }

  /**
   * The native library is what CVE-2026-106451 concerns. This proves that it loads on the build
   * platform and works, by compressing and decompressing one block through the native classes
   * directly.
   *
   * <p>It does not show which implementation Kafka's LZ4 path selects. Kafka calls {@code
   * LZ4Factory.fastestInstance()}, which uses the native library only when lz4-java is loaded by
   * the system class loader, as it is in these tests. In the packaged jar, where Spring Boot's own
   * class loader loads it, {@code fastestInstance()} uses the pure-Java codec unless something
   * loads the native library first. That was reproduced with a probe and is recorded in the
   * evidence pack.
   */
  @Test
  @DisplayName(
      "the native lz4 codec loads on this platform and compresses and decompresses a block")
  void lz4NativeCodecLoadsAndRoundTripsABlock() {
    LZ4Factory nativeFactory = LZ4Factory.nativeInstance();
    LZ4Compressor compressor = nativeFactory.fastCompressor();
    LZ4SafeDecompressor decompressor = nativeFactory.safeDecompressor();

    assertThat(nativeFactory.toString()).as("native lz4 factory").contains("JNI");
    assertThat(compressor.getClass().getSimpleName())
        .as("native fast compressor")
        .startsWith("LZ4JNI");
    assertThat(decompressor.getClass().getSimpleName())
        .as("native safe decompressor")
        .startsWith("LZ4JNI");

    byte[] original = value(0);
    byte[] compressed = compressor.compress(original);
    byte[] restored = new byte[original.length];
    int restoredLength = decompressor.decompress(compressed, restored);

    assertThat(compressed.length).as("compressed block size").isLessThan(original.length);
    assertThat(restoredLength).as("decompressed length").isEqualTo(original.length);
    assertThat(restored).as("decompressed block").isEqualTo(original);
  }

  private static void assertRecord(Record record, int index) {
    assertThat(record.offset()).isEqualTo(BASE_OFFSET + index);
    assertThat(record.timestamp()).isEqualTo(BASE_TIMESTAMP + index);
    assertThat(Utils.toArray(record.key())).isEqualTo(key(index));
    assertThat(Utils.toArray(record.value())).isEqualTo(value(index));
    assertThat(record.headers()).containsExactly(headers(index));
  }

  private static byte[] key(int index) {
    return ("INT-HOSP-2026-00" + index).getBytes(UTF_8);
  }

  private static byte[] value(int index) {
    String event =
        "{\"body\":{\"intentId\":\"INT-HOSP-2026-00"
            + index
            + "\",\"lifecycleStatus\":\"ACTIVE\",\"report\":\"assurance report\"}}";
    return event.repeat(PAYLOAD_REPEATS).getBytes(UTF_8);
  }

  private static Header[] headers(int index) {
    return new Header[] {
      new RecordHeader("ce-type", "IntentAssuranceEvent".getBytes(UTF_8)),
      new RecordHeader("ce-id", ("evt-assurance-" + index).getBytes(UTF_8))
    };
  }
}

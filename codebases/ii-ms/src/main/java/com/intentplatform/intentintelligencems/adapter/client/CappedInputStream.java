package com.intentplatform.intentintelligencems.adapter.client;

import com.intentplatform.intentintelligencems.adapter.client.AdapterResponseReader.ResponseRejectedException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/**
 * Counts the bytes of a stream as they are read and rejects it once the count passes the cap. Each
 * read asks for no more than one byte past the cap, so an endless or oversized body is never
 * drained. It extends InputStream directly so that every bulk read and skip goes through the
 * counted reads.
 */
final class CappedInputStream extends InputStream {

  private final InputStream in;
  private final long capBytes;
  private long count;

  CappedInputStream(InputStream in, long capBytes) {
    this.in = Objects.requireNonNull(in, "in");
    this.capBytes = capBytes;
  }

  @Override
  public int read() throws IOException {
    rejectIfOverCap();
    int next = in.read();
    if (next != -1) {
      count++;
      rejectIfOverCap();
    }
    return next;
  }

  @Override
  public int read(byte[] buffer, int offset, int length) throws IOException {
    rejectIfOverCap();
    long remaining = capBytes - count;
    // remaining + 1 is only computed when it is at most length, so it cannot overflow.
    int limit = remaining < length ? (int) remaining + 1 : length;
    int read = in.read(buffer, offset, limit);
    if (read > 0) {
      count += read;
      rejectIfOverCap();
    }
    return read;
  }

  @Override
  public int available() throws IOException {
    return in.available();
  }

  @Override
  public void close() throws IOException {
    in.close();
  }

  private void rejectIfOverCap() {
    if (count > capBytes) {
      throw new ResponseRejectedException(
          AdapterResponseReader.RESP_SIZE_LIMIT,
          "the response body is larger than " + capBytes + " bytes");
    }
  }
}

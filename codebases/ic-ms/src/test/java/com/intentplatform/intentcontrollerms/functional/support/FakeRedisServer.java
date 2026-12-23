package com.intentplatform.intentcontrollerms.functional.support;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Test-only stand-in for a Redis server, speaking just enough RESP2 for Spring Data Redis'
 * non-locking {@code RedisCacheWriter} (via Lettuce) to read, write, evict and clear cache entries.
 * Non-production scaffolding per {@code sdd/core/testing/mocking-policy.md}: it lives under {@code
 * src/test}, models only the command shapes the real cache stack emits ({@code GET}, {@code
 * SET}/{@code PSETEX}, {@code DEL}/{@code UNLINK}, {@code SCAN ... MATCH}), and owns no
 * source-of-truth data.
 *
 * <p>Because the whole real Lettuce + Spring Data Redis stack sits in front of it, tests that use
 * it prove the Redis cache circuit-breaker behaviour without assuming where in the service the
 * breaker is wired. It can be switched between failure {@link Mode}s that reproduce the three
 * governed failure classes -- connection failure, timeout, and server/saturation error -- and it
 * counts every data command it receives, so "Redis is not called while the breaker is open" is
 * observable as a fact rather than inferred.
 *
 * <p>Handshake and housekeeping commands ({@code HELLO}, {@code CLIENT}, {@code PING}, {@code
 * SELECT}, {@code AUTH}) are answered in every mode except {@link Mode#DROP_CONNECTIONS} and are
 * never counted as data commands.
 */
public final class FakeRedisServer implements AutoCloseable {

  /** How the server currently behaves. */
  public enum Mode {
    /** Serves every command normally. */
    HEALTHY,
    /**
     * Connection failure: new connections are closed on accept, and an existing connection is
     * closed the moment it sends a data command, without a reply.
     */
    DROP_CONNECTIONS,
    /**
     * Timeout: data commands are applied but their reply is held back for {@link #STALL_MILLIS},
     * far beyond the command timeouts the tests configure. Replies stay in order.
     */
    STALL,
    /**
     * Server or saturation error: every data command is answered with a {@code -LOADING} error, as
     * a Redis that is loading its dataset or out of memory would.
     */
    SERVER_ERROR,
    /**
     * Only the commands that clear a cache ({@code SCAN}, {@code DEL}, {@code UNLINK}) are answered
     * with a server error; reads and writes stay healthy.
     */
    CLEAR_ERROR,
    /**
     * Only the commands that write a cache entry ({@code SET}, {@code PSETEX}, {@code SETEX}) are
     * answered with a server error; reads and clears stay healthy.
     */
    WRITE_ERROR
  }

  /** Delay applied to replies while in {@link Mode#STALL}. */
  public static final long STALL_MILLIS = 600;

  private static final Set<String> HOUSEKEEPING =
      Set.of("HELLO", "CLIENT", "PING", "SELECT", "AUTH", "COMMAND", "INFO");

  private final ServerSocket serverSocket;
  private final Map<String, byte[]> store = new ConcurrentHashMap<>();

  /** Absolute expiry per key in fake-clock milliseconds; a key with no entry never expires. */
  private final Map<String, Long> expiresAtMillis = new ConcurrentHashMap<>();

  /** Time added to the wall clock, so a test can age entries without sleeping. */
  private volatile long clockOffsetMillis;

  private final List<String> dataCommands = new CopyOnWriteArrayList<>();
  private final List<String> scanPatterns = new CopyOnWriteArrayList<>();
  private final List<Socket> connections = new CopyOnWriteArrayList<>();
  private final List<ConnectionHandler> handlers = new CopyOnWriteArrayList<>();
  private final AtomicBoolean closed = new AtomicBoolean();
  private volatile Mode mode = Mode.HEALTHY;

  /** Called with the upper-case name of every data command, just before it is applied. */
  private volatile Consumer<String> dataCommandHook;

  private FakeRedisServer(ServerSocket serverSocket) {
    this.serverSocket = serverSocket;
  }

  public static FakeRedisServer start() {
    try {
      ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
      FakeRedisServer server = new FakeRedisServer(socket);
      Thread acceptor = new Thread(server::acceptLoop, "fake-redis-acceptor");
      acceptor.setDaemon(true);
      acceptor.start();
      return server;
    } catch (IOException exception) {
      throw new IllegalStateException("Could not start the fake Redis server", exception);
    }
  }

  public int port() {
    return serverSocket.getLocalPort();
  }

  public void setMode(Mode newMode) {
    this.mode = newMode;
  }

  /**
   * Registers a hook run on the server's reader thread for every data command (never for handshake
   * or housekeeping traffic), after it is logged and before it is applied or answered. A test uses
   * it to look at the world at the moment a command arrives, for example the database state when
   * the first cache command of a request is received. A hook that throws is ignored; {@link
   * #reset()} removes it.
   */
  public void onDataCommand(Consumer<String> hook) {
    this.dataCommandHook = hook;
  }

  public Mode mode() {
    return mode;
  }

  /**
   * Back to {@link Mode#HEALTHY}, empty data, empty command history. Waits for any replies still
   * held back by {@link Mode#STALL} to be flushed first, so a late reply can never be mistaken by
   * the client for the reply to a later command.
   */
  public void reset() {
    this.mode = Mode.HEALTHY;
    this.dataCommandHook = null;
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (handlers.stream().anyMatch(ConnectionHandler::hasPendingReplies)
        && System.nanoTime() < deadline) {
      sleepQuietly(20);
    }
    store.clear();
    expiresAtMillis.clear();
    clockOffsetMillis = 0;
    dataCommands.clear();
    scanPatterns.clear();
  }

  /**
   * Moves the fake clock forward, so entries written with a time to live have that much less left
   * ({@code PTTL}) and are gone once it reaches zero, without the test waiting.
   */
  public void advanceClock(Duration amount) {
    clockOffsetMillis += amount.toMillis();
  }

  private long nowMillis() {
    return System.currentTimeMillis() + clockOffsetMillis;
  }

  private void purgeExpired() {
    long now = nowMillis();
    expiresAtMillis
        .entrySet()
        .removeIf(
            entry -> {
              if (entry.getValue() <= now) {
                store.remove(entry.getKey());
                return true;
              }
              return false;
            });
  }

  /** Forgets the command history only; the mode and the stored entries are left as they are. */
  public void resetCommandHistory() {
    dataCommands.clear();
    scanPatterns.clear();
  }

  /** Number of data commands (everything but handshake and housekeeping) received so far. */
  public int dataCommandCount() {
    return dataCommands.size();
  }

  /** Names of the data commands received so far, in order; handy in assertion messages. */
  public List<String> dataCommandNames() {
    return List.copyOf(dataCommands);
  }

  /** Number of received data commands with the given upper-case name, e.g. {@code "GET"}. */
  public long commandCount(String name) {
    String upper = name.toUpperCase(Locale.ROOT);
    return dataCommands.stream().filter(upper::equals).count();
  }

  /**
   * Number of {@code SCAN} commands issued whose {@code MATCH} pattern targets the given cache
   * name. {@code RedisCache#clear()} issues exactly one cursor-0 scan per cache when the cache has
   * fewer keys than the batch size, so this is the number of times that cache was cleared.
   */
  public long clearCountFor(String cacheName) {
    return scanPatterns.stream().filter(pattern -> pattern.contains(cacheName + "::")).count();
  }

  /**
   * The {@code MATCH} pattern of every {@code SCAN} received so far, in order. Added for ic-ms (not
   * in the id-ms original) so a test can prove a clear only ever scans under its own key prefix.
   */
  public List<String> scanPatterns() {
    return List.copyOf(scanPatterns);
  }

  /** Number of keys currently stored. */
  public int keyCount() {
    purgeExpired();
    return store.size();
  }

  /** Keys currently stored whose name contains the given fragment. */
  public List<String> keysContaining(String fragment) {
    purgeExpired();
    List<String> matching = new ArrayList<>();
    for (String key : store.keySet()) {
      if (key.contains(fragment)) {
        matching.add(key);
      }
    }
    Collections.sort(matching);
    return matching;
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    closeQuietly(serverSocket);
    connections.forEach(FakeRedisServer::closeQuietly);
  }

  private void acceptLoop() {
    while (!closed.get()) {
      try {
        Socket socket = serverSocket.accept();
        if (mode == Mode.DROP_CONNECTIONS) {
          closeQuietly(socket);
          continue;
        }
        connections.add(socket);
        ConnectionHandler handler = new ConnectionHandler(socket);
        handlers.add(handler);
        handler.start();
      } catch (IOException exception) {
        if (closed.get()) {
          return;
        }
      }
    }
  }

  private final class ConnectionHandler {

    private final Socket socket;
    private final LinkedBlockingQueue<PendingReply> replies = new LinkedBlockingQueue<>();
    private volatile long lastDueNanos = System.nanoTime();
    private volatile boolean writing;

    ConnectionHandler(Socket socket) {
      this.socket = socket;
    }

    void start() {
      Thread reader = new Thread(this::readLoop, "fake-redis-reader");
      reader.setDaemon(true);
      reader.start();
      Thread writer = new Thread(this::writeLoop, "fake-redis-writer");
      writer.setDaemon(true);
      writer.start();
    }

    boolean hasPendingReplies() {
      return !replies.isEmpty() || writing || System.nanoTime() < lastDueNanos;
    }

    private void readLoop() {
      try (InputStream in = new BufferedInputStream(socket.getInputStream())) {
        while (!socket.isClosed()) {
          List<byte[]> command = readCommand(in);
          if (command == null) {
            return;
          }
          handle(command);
        }
      } catch (IOException exception) {
        // The client hung up or the server is shutting down; nothing to report.
      } finally {
        closeQuietly(socket);
      }
    }

    private void handle(List<byte[]> command) throws IOException {
      String name = new String(command.get(0), StandardCharsets.UTF_8).toUpperCase(Locale.ROOT);
      boolean housekeeping = HOUSEKEEPING.contains(name);
      if (!housekeeping) {
        dataCommands.add(name);
        if ("SCAN".equals(name)) {
          scanPatterns.add(scanPattern(command));
        }
        runHook(name);
      }
      if (mode == Mode.DROP_CONNECTIONS) {
        closeQuietly(socket);
        return;
      }
      byte[] reply;
      if (housekeeping) {
        reply = housekeepingReply(name);
      } else if (mode == Mode.SERVER_ERROR) {
        reply = error("LOADING Redis is loading the dataset in memory");
      } else if ((mode == Mode.CLEAR_ERROR && isClearCommand(name))
          || (mode == Mode.WRITE_ERROR && isWriteCommand(name))) {
        reply = error("OOM command not allowed when used memory > 'maxmemory'.");
      } else {
        reply = execute(name, command);
      }
      long delayMillis = (!housekeeping && mode == Mode.STALL) ? STALL_MILLIS : 0;
      long due =
          Math.max(lastDueNanos, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMillis));
      lastDueNanos = due;
      replies.add(new PendingReply(due, reply));
    }

    private void writeLoop() {
      try {
        OutputStream out = socket.getOutputStream();
        while (!socket.isClosed()) {
          PendingReply pending = replies.poll(200, TimeUnit.MILLISECONDS);
          if (pending == null) {
            continue;
          }
          writing = true;
          long waitNanos = pending.dueNanos() - System.nanoTime();
          if (waitNanos > 0) {
            TimeUnit.NANOSECONDS.sleep(waitNanos);
          }
          out.write(pending.bytes());
          out.flush();
          writing = false;
        }
      } catch (IOException | InterruptedException exception) {
        // Connection closed or server shutting down.
      } finally {
        closeQuietly(socket);
      }
    }
  }

  private void runHook(String name) {
    Consumer<String> hook = dataCommandHook;
    if (hook == null) {
      return;
    }
    try {
      hook.accept(name);
    } catch (RuntimeException exception) {
      // A faulty test hook must not break the connection it observes.
    }
  }

  private record PendingReply(long dueNanos, byte[] bytes) {}

  private static boolean isClearCommand(String name) {
    return "SCAN".equals(name) || "DEL".equals(name) || "UNLINK".equals(name);
  }

  private static boolean isWriteCommand(String name) {
    return "SET".equals(name) || "PSETEX".equals(name) || "SETEX".equals(name);
  }

  private static byte[] housekeepingReply(String name) {
    return switch (name) {
      case "PING" -> simple("PONG");
      case "HELLO" -> error("ERR unknown command 'HELLO'");
      default -> simple("OK");
    };
  }

  private byte[] execute(String name, List<byte[]> command) {
    purgeExpired();
    switch (name) {
      case "GET":
        {
          byte[] value = store.get(text(command.get(1)));
          return value == null ? NIL : bulk(value);
        }
      case "SET":
        {
          String key = text(command.get(1));
          store.put(key, command.get(2));
          expiresAtMillis.remove(key);
          for (int i = 3; i + 1 < command.size(); i++) {
            String option = text(command.get(i)).toUpperCase(Locale.ROOT);
            if ("PX".equals(option)) {
              expiresAtMillis.put(key, nowMillis() + Long.parseLong(text(command.get(i + 1))));
            } else if ("EX".equals(option)) {
              expiresAtMillis.put(
                  key, nowMillis() + 1000 * Long.parseLong(text(command.get(i + 1))));
            }
          }
          return simple("OK");
        }
      case "PSETEX":
      case "SETEX":
        {
          // PSETEX key millis value / SETEX key seconds value.
          String key = text(command.get(1));
          long amount = Long.parseLong(text(command.get(2)));
          store.put(key, command.get(3));
          expiresAtMillis.put(key, nowMillis() + ("SETEX".equals(name) ? 1000 * amount : amount));
          return simple("OK");
        }
      case "PTTL":
      case "TTL":
        {
          String key = text(command.get(1));
          if (!store.containsKey(key)) {
            return integer(-2);
          }
          Long expiresAt = expiresAtMillis.get(key);
          if (expiresAt == null) {
            return integer(-1);
          }
          long left = Math.max(0, expiresAt - nowMillis());
          return integer("TTL".equals(name) ? (left + 999) / 1000 : left);
        }
      case "DEL":
      case "UNLINK":
        {
          long removed = 0;
          for (int i = 1; i < command.size(); i++) {
            expiresAtMillis.remove(text(command.get(i)));
            if (store.remove(text(command.get(i))) != null) {
              removed++;
            }
          }
          return integer(removed);
        }
      case "EXISTS":
        return integer(store.containsKey(text(command.get(1))) ? 1 : 0);
      case "SCAN":
        return scan(command);
      default:
        return error("ERR unknown command '" + name + "'");
    }
  }

  private static String scanPattern(List<byte[]> command) {
    String pattern = "*";
    for (int i = 2; i + 1 < command.size(); i++) {
      if ("MATCH".equalsIgnoreCase(text(command.get(i)))) {
        pattern = text(command.get(i + 1));
      }
    }
    return pattern;
  }

  private byte[] scan(List<byte[]> command) {
    Pattern regex = globToRegex(scanPattern(command));
    List<String> matching = new ArrayList<>();
    for (String key : store.keySet()) {
      if (regex.matcher(key).matches()) {
        matching.add(key);
      }
    }
    // Everything is returned in one page, with the terminating cursor 0.
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    write(out, "*2\r\n$1\r\n0\r\n*" + matching.size() + "\r\n");
    for (String key : matching) {
      byte[] bytes = key.getBytes(StandardCharsets.ISO_8859_1);
      write(out, "$" + bytes.length + "\r\n");
      out.writeBytes(bytes);
      write(out, "\r\n");
    }
    return out.toByteArray();
  }

  private static Pattern globToRegex(String glob) {
    StringBuilder regex = new StringBuilder();
    for (char c : glob.toCharArray()) {
      switch (c) {
        case '*' -> regex.append(".*");
        case '?' -> regex.append('.');
        default -> regex.append(Pattern.quote(String.valueOf(c)));
      }
    }
    return Pattern.compile(regex.toString(), Pattern.DOTALL);
  }

  private static final byte[] NIL = "$-1\r\n".getBytes(StandardCharsets.UTF_8);

  private static byte[] simple(String text) {
    return ("+" + text + "\r\n").getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] error(String text) {
    return ("-" + text + "\r\n").getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] integer(long value) {
    return (":" + value + "\r\n").getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] bulk(byte[] value) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    write(out, "$" + value.length + "\r\n");
    out.writeBytes(value);
    write(out, "\r\n");
    return out.toByteArray();
  }

  private static void write(ByteArrayOutputStream out, String text) {
    out.writeBytes(text.getBytes(StandardCharsets.UTF_8));
  }

  /** Keys are matched as ISO-8859-1 so binary-safe key bytes round-trip unchanged. */
  private static String text(byte[] bytes) {
    return new String(bytes, StandardCharsets.ISO_8859_1);
  }

  /** Reads one RESP array of bulk strings; {@code null} when the client closed the stream. */
  private static List<byte[]> readCommand(InputStream in) throws IOException {
    String header = readLine(in);
    if (header == null) {
      return null;
    }
    if (!header.startsWith("*")) {
      throw new IOException("Unsupported RESP frame: " + header);
    }
    int count = Integer.parseInt(header.substring(1));
    List<byte[]> parts = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      String lengthLine = readLine(in);
      if (lengthLine == null || !lengthLine.startsWith("$")) {
        throw new IOException("Unsupported RESP bulk header: " + lengthLine);
      }
      int length = Integer.parseInt(lengthLine.substring(1));
      byte[] payload = in.readNBytes(length);
      if (payload.length != length || in.read() != '\r' || in.read() != '\n') {
        throw new IOException("Truncated RESP bulk string");
      }
      parts.add(payload);
    }
    return parts;
  }

  private static String readLine(InputStream in) throws IOException {
    ByteArrayOutputStream line = new ByteArrayOutputStream();
    int previous = -1;
    while (true) {
      int next = in.read();
      if (next < 0) {
        return line.size() == 0 ? null : line.toString(StandardCharsets.ISO_8859_1);
      }
      if (previous == '\r' && next == '\n') {
        byte[] bytes = line.toByteArray();
        return new String(bytes, 0, bytes.length - 1, StandardCharsets.ISO_8859_1);
      }
      line.write(next);
      previous = next;
    }
  }

  private static void closeQuietly(AutoCloseable closeable) {
    try {
      closeable.close();
    } catch (Exception exception) {
      // Best-effort test scaffolding teardown.
    }
  }

  private static void sleepQuietly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
    }
  }
}

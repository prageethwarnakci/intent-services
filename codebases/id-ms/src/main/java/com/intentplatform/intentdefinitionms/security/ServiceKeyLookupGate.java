package com.intentplatform.intentdefinitionms.security;

import java.security.PublicKey;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The bounds on the public key lookups of a deployed tier (ID MS Specification section 3.15,
 * Service JWT). It stands between the key cache and the key source, so only a cache miss reaches
 * it: a token whose key is cached is verified without passing here, and no flood of unknown key ids
 * can hold it up.
 *
 * <p>For a {@code kid} that is not cached:
 *
 * <ul>
 *   <li>A {@code kid} the key store answered does not exist or may not be read is remembered for
 *       {@code keyRejectedTtl}, in a memory of at most {@code keyRejectedMaxEntries} key ids that
 *       drops the oldest when full. While it is remembered its tokens are refused with no lookup.
 *       Only that answer is remembered; a lookup that timed out, was throttled or met a server
 *       error is refused and forgotten, so the next token with that {@code kid} is looked up again.
 *   <li>Concurrent misses for one {@code kid} are merged into one lookup, and every caller waiting
 *       on it gets its answer. A key the lookup finds is cached before the lookup is released, and
 *       the caller that leads a lookup looks at the cache again before it starts one, so a miss
 *       that comes after the key was found never starts a second lookup for that {@code kid}.
 *   <li>A lookup starts only while fewer than {@code keyLookupMaxConcurrent} are in flight and
 *       fewer than {@code keyLookupMaxPerSecond} started in the second before; otherwise it is
 *       refused at once, as a throttled lookup. A lookup holds its place until the key source
 *       returns, so a lookup given up at its timeout still counts until it really ends.
 *   <li>A caller waits for a lookup at most {@code keyLookupTimeout}; a lookup not answered by then
 *       is refused and its thread interrupted.
 * </ul>
 *
 * <p>Every refusal is an empty key for the decoder, so the token is an invalid token. A {@code kid}
 * without the multi-Region key id shape never reaches the gate, as the decoder checks it first; the
 * gate refuses one anyway, without a lookup or a count. The meters are those of {@link
 * ServiceKeyMetrics}. Time for the rate and the memory is read from {@code nanoClock}, in
 * nanoseconds, as {@link System#nanoTime()} gives it.
 */
public final class ServiceKeyLookupGate implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(ServiceKeyLookupGate.class);

  private final ServicePublicKeySource source;
  private final ServiceKeyMetrics metrics;
  private final LongSupplier nanoClock;
  private final long timeoutNanos;
  private final Semaphore inFlightPlaces;
  private final StartRate startRate;
  private final RejectedKids rejectedKids;
  private final ConcurrentMap<String, CompletableFuture<PublicKeyLookup>> inFlight =
      new ConcurrentHashMap<>();
  private final ExecutorService lookups =
      Executors.newThreadPerTaskExecutor(
          Thread.ofVirtual().name("service-key-lookup-", 0).factory());

  public ServiceKeyLookupGate(
      ServicePublicKeySource source,
      ServiceJwtProperties settings,
      ServiceKeyMetrics metrics,
      LongSupplier nanoClock) {
    this.source = source;
    this.metrics = metrics;
    this.nanoClock = nanoClock;
    this.timeoutNanos = settings.keyLookupTimeout().toNanos();
    this.inFlightPlaces = new Semaphore(settings.keyLookupMaxConcurrent());
    this.startRate = new StartRate(settings.keyLookupMaxPerSecond());
    this.rejectedKids =
        new RejectedKids(settings.keyRejectedTtl().toNanos(), settings.keyRejectedMaxEntries());
  }

  /** The gate of a running service, on the system's monotonic clock. */
  static ServiceKeyLookupGate of(
      ServicePublicKeySource source, ServiceJwtProperties settings, ServiceKeyMetrics metrics) {
    return new ServiceKeyLookupGate(source, settings, metrics, System::nanoTime);
  }

  /**
   * The answer for a {@code kid} that is not cached: found, rejectable (rejected now or
   * remembered), or not rememberable (refused by a bound, timed out or failed).
   */
  public PublicKeyLookup publicKeyFor(String kid) {
    return publicKeyFor(kid, key -> true);
  }

  /**
   * As {@link #publicKeyFor(String, Supplier, Predicate)}, for a caller with no cache to look at
   * again.
   */
  public PublicKeyLookup publicKeyFor(String kid, Predicate<PublicKey> publish) {
    return publicKeyFor(kid, Optional::empty, publish);
  }

  /**
   * As {@link #publicKeyFor(String)}, and a key the lookup finds is handed to {@code publish}
   * before the lookup stops merging the misses for {@code kid}, so a miss that comes after the key
   * was found either finds it where {@code publish} put it or waits on this lookup; it never starts
   * a second one. Only the caller that leads the lookup publishes; the callers merged into it get
   * its answer. When {@code publish} answers false, or throws, the key is refused to every one of
   * them, as a lookup that did not finish (not remembered).
   *
   * <p>A caller that missed the cache may reach the gate only after another caller's lookup has
   * published the key and ended. So the caller that takes the lead asks {@code cached} first,
   * before it spends a limit or calls the key source; a key it answers is the answer of this
   * lookup, for the leader and every caller merged into it, with no source call and no count beyond
   * the cache miss of each caller. An empty answer, or a {@code cached} that throws, lets the
   * lookup go on as usual.
   */
  public PublicKeyLookup publicKeyFor(
      String kid, Supplier<Optional<PublicKey>> cached, Predicate<PublicKey> publish) {
    if (!ServiceTokenKeySelector.hasMultiRegionKeyIdShape(kid)) {
      return PublicKeyLookup.notRememberable();
    }
    if (rejectedKids.remembers(kid, nanoClock.getAsLong())) {
      metrics.recordCacheMiss();
      metrics.recordRejectedKid();
      return PublicKeyLookup.rejectable();
    }
    CompletableFuture<PublicKeyLookup> mine = new CompletableFuture<>();
    CompletableFuture<PublicKeyLookup> running = inFlight.putIfAbsent(kid, mine);
    metrics.recordCacheMiss();
    if (running != null) {
      return awaitShared(running);
    }
    PublicKeyLookup outcome = PublicKeyLookup.notRememberable();
    try {
      Optional<PublicKey> already = cachedNow(cached);
      outcome =
          already.isPresent()
              ? PublicKeyLookup.found(already.get())
              : published(lead(kid), publish);
    } finally {
      // Removed only now, after a found key was published and before the waiters are answered, so
      // a token that comes after the answer of a lookup that did not finish starts a lookup of its
      // own, and one that comes after a found key finds it published.
      inFlight.remove(kid, mine);
      mine.complete(outcome);
    }
    return outcome;
  }

  /** The key {@code cached} answers now; empty when it has none or fails. */
  private static Optional<PublicKey> cachedNow(Supplier<Optional<PublicKey>> cached) {
    try {
      Optional<PublicKey> key = cached.get();
      return key == null ? Optional.empty() : key;
    } catch (RuntimeException failure) {
      LOG.warn(
          "service key cache re-check failed errorType={}", failure.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  private static PublicKeyLookup published(PublicKeyLookup outcome, Predicate<PublicKey> publish) {
    if (outcome.outcome() != PublicKeyLookup.Outcome.FOUND) {
      return outcome;
    }
    boolean kept;
    try {
      kept = publish.test(outcome.key());
    } catch (RuntimeException failure) {
      LOG.warn("service key publication failed errorType={}", failure.getClass().getSimpleName());
      kept = false;
    }
    return kept ? outcome : PublicKeyLookup.notRememberable();
  }

  /** The meters this gate moves, for the cache in front of it. */
  ServiceKeyMetrics metrics() {
    return metrics;
  }

  /** Stops the lookup threads; a lookup still running is interrupted. */
  @Override
  public void close() {
    lookups.shutdownNow();
  }

  private PublicKeyLookup awaitShared(CompletableFuture<PublicKeyLookup> running) {
    try {
      PublicKeyLookup outcome = running.get(timeoutNanos, TimeUnit.NANOSECONDS);
      if (outcome.outcome() == PublicKeyLookup.Outcome.REJECTABLE) {
        metrics.recordRejectedKid();
      }
      return outcome;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return PublicKeyLookup.notRememberable();
    } catch (TimeoutException | ExecutionException e) {
      return PublicKeyLookup.notRememberable();
    }
  }

  private PublicKeyLookup lead(String kid) {
    long now = nanoClock.getAsLong();
    if (rejectedKids.remembers(kid, now)) {
      // Rejected by a lookup that ended after this caller first asked.
      metrics.recordRejectedKid();
      return PublicKeyLookup.rejectable();
    }
    if (!inFlightPlaces.tryAcquire()) {
      return throttled("concurrent");
    }
    if (!startRate.tryStart(now)) {
      inFlightPlaces.release();
      return throttled("rate");
    }
    PublicKeyLookup outcome = run(kid);
    switch (outcome.outcome()) {
      case FOUND -> {
        // published by the caller, before the lookup is released
      }
      case REJECTABLE -> {
        rejectedKids.remember(kid, nanoClock.getAsLong());
        metrics.recordRejectedKid();
      }
      case NOT_REMEMBERABLE -> metrics.recordLookupFailure();
    }
    return outcome;
  }

  private PublicKeyLookup throttled(String limit) {
    metrics.recordLookupThrottled();
    metrics.recordLookupFailure();
    LOG.debug("service key lookup refused: the {} limit is reached", limit);
    return PublicKeyLookup.notRememberable();
  }

  /** Runs one lookup in a place already taken, and waits for it at most the timeout. */
  private PublicKeyLookup run(String kid) {
    Lookup lookup = new Lookup(kid);
    Future<?> task;
    try {
      task = lookups.submit(lookup);
    } catch (RejectedExecutionException closed) {
      lookup.giveUpIfNotStarted();
      return PublicKeyLookup.notRememberable();
    }
    try {
      return lookup.answer.get(timeoutNanos, TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      LOG.warn(
          "service key lookup refused: no answer within {} ms",
          TimeUnit.NANOSECONDS.toMillis(timeoutNanos));
      giveUp(lookup, task);
      return PublicKeyLookup.notRememberable();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      giveUp(lookup, task);
      return PublicKeyLookup.notRememberable();
    } catch (ExecutionException e) {
      return PublicKeyLookup.notRememberable();
    }
  }

  private static void giveUp(Lookup lookup, Future<?> task) {
    if (!lookup.giveUpIfNotStarted()) {
      task.cancel(true);
    }
  }

  /**
   * One call of the key source. It frees its place when the source returns; a lookup given up
   * before it started frees its place at once and never calls the source.
   */
  private final class Lookup implements Runnable {

    private final String kid;
    private final CompletableFuture<PublicKeyLookup> answer = new CompletableFuture<>();
    private final AtomicBoolean claimed = new AtomicBoolean();

    Lookup(String kid) {
      this.kid = kid;
    }

    @Override
    public void run() {
      if (!claimed.compareAndSet(false, true)) {
        return;
      }
      try {
        PublicKeyLookup found = source.publicKeyFor(kid);
        answer.complete(found == null ? PublicKeyLookup.notRememberable() : found);
      } catch (RuntimeException failure) {
        LOG.warn("service key lookup failed errorType={}", failure.getClass().getSimpleName());
        answer.complete(PublicKeyLookup.notRememberable());
      } finally {
        inFlightPlaces.release();
      }
    }

    /** Whether the lookup had not started; if so its place is freed here and it never runs. */
    boolean giveUpIfNotStarted() {
      if (claimed.compareAndSet(false, true)) {
        inFlightPlaces.release();
        return true;
      }
      return false;
    }
  }

  /**
   * At most {@code limit} starts in any one second: the start times of the last {@code limit}
   * starts, oldest first, in a ring. A start is allowed while fewer than {@code limit} are held or
   * the oldest is at least one second old, which it then replaces.
   */
  private static final class StartRate {

    private static final long ONE_SECOND = TimeUnit.SECONDS.toNanos(1);

    private final long[] starts;
    private int oldest;
    private int size;

    StartRate(int limit) {
      starts = new long[limit];
    }

    synchronized boolean tryStart(long now) {
      if (size < starts.length) {
        starts[(oldest + size) % starts.length] = now;
        size++;
        return true;
      }
      if (now - starts[oldest] >= ONE_SECOND) {
        starts[oldest] = now;
        oldest = (oldest + 1) % starts.length;
        return true;
      }
      return false;
    }
  }

  /**
   * The key ids the key store rejected, each until its time to live ends, in the order they were
   * remembered; when full, the oldest is dropped.
   */
  private static final class RejectedKids {

    private final long ttlNanos;
    private final int maxEntries;
    private final Map<String, Long> expiries = new LinkedHashMap<>();

    RejectedKids(long ttlNanos, int maxEntries) {
      this.ttlNanos = ttlNanos;
      this.maxEntries = maxEntries;
    }

    synchronized boolean remembers(String kid, long now) {
      Long expiresAt = expiries.get(kid);
      if (expiresAt == null) {
        return false;
      }
      if (now - expiresAt >= 0) {
        expiries.remove(kid);
        return false;
      }
      return true;
    }

    synchronized void remember(String kid, long now) {
      Iterator<Long> oldestFirst = expiries.values().iterator();
      while (oldestFirst.hasNext() && now - oldestFirst.next() >= 0) {
        oldestFirst.remove();
      }
      expiries.remove(kid);
      expiries.put(kid, now + ttlNanos);
      Iterator<String> eldest = expiries.keySet().iterator();
      while (expiries.size() > maxEntries && eldest.hasNext()) {
        eldest.next();
        eldest.remove();
      }
    }
  }
}

package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FakeServicePublicKeySource;
import com.intentplatform.intentdefinitionms.functional.support.ServiceEs256Tokens;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A caller that becomes the leader of a lookup looks at the key cache again before it spends a
 * limit or calls the key source (issue 1773, review finding CR-003; ID-AC-111: concurrent misses
 * for one {@code kid} make one lookup). A caller can miss the cache, pause, and resume after
 * another caller has looked the key up, cached it and released its lookup; it then leads a lookup
 * of its own, and without the second look it would call the key source again.
 *
 * <p>The pause sits at the gate's first step, its first clock read, which comes before the caller
 * joins a running lookup or takes the lead: the same point in the race as a pause between the cache
 * miss and the call to the gate. It is a latch; no test sleeps.
 */
class ServiceKeyLookupRecheckTest {

  private static final String CACHE_MISSES = "id_ms_service_jwt_key_cache_miss_count";
  private static final String REJECTED = "id_ms_service_jwt_key_rejected_kid_count";
  private static final String THROTTLED = "id_ms_service_jwt_key_lookup_throttled_count";
  private static final String FAILURES = "id_ms_service_jwt_key_lookup_failure_count";
  private static final String KID = ServiceEs256Tokens.KID_GREEN;

  private final AtomicLong nanos = new AtomicLong(TimeUnit.HOURS.toNanos(7));
  private final PausingClock clock = new PausingClock(nanos);
  private final KeyPair pair = ServiceEs256Tokens.newKeyPair();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final FakeServicePublicKeySource source = new FakeServicePublicKeySource();
  private final ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor();
  private ServiceKeyLookupGate gate;

  @AfterEach
  void tearDown() {
    clock.resume();
    callers.shutdownNow();
    if (gate != null) {
      gate.close();
    }
  }

  /**
   * The gate's clock. Once {@link #pauseNextRead()} is called, the next read holds its caller until
   * {@link #resume()}; every other read answers at once.
   */
  static final class PausingClock implements LongSupplier {

    private final AtomicLong nanos;
    private final AtomicReference<CountDownLatch> armed = new AtomicReference<>();
    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);

    PausingClock(AtomicLong nanos) {
      this.nanos = nanos;
    }

    void pauseNextRead() {
      armed.set(resume);
    }

    boolean awaitPaused() throws InterruptedException {
      return reached.await(10, TimeUnit.SECONDS);
    }

    void resume() {
      resume.countDown();
    }

    @Override
    public long getAsLong() {
      CountDownLatch hold = armed.getAndSet(null);
      if (hold != null) {
        reached.countDown();
        try {
          hold.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return nanos.get();
    }
  }

  private ServiceKeyCache cacheWithLimits(int maxConcurrent, int maxPerSecond) {
    gate =
        new ServiceKeyLookupGate(
            source,
            new ServiceJwtProperties(
                null,
                null,
                Duration.ofSeconds(10),
                maxConcurrent,
                maxPerSecond,
                Duration.ofMinutes(5),
                1024),
            new ServiceKeyMetrics(registry),
            clock);
    return new ServiceKeyCache(gate);
  }

  private double count(String name) {
    return registry.get(name).counter().count();
  }

  /**
   * A first caller misses and pauses; a second caller looks the key up and caches it; then the
   * first goes on. Answers the first caller's key.
   */
  private Optional<PublicKey> pauseAFirstCallerAcrossASecondLookup(ServiceKeyCache cache)
      throws Exception {
    clock.pauseNextRead();
    Future<Optional<PublicKey>> first = callers.submit(() -> cache.keyFor(KID));
    assertThat(clock.awaitPaused()).as("the first caller missed and is paused").isTrue();

    assertThat(cache.keyFor(KID)).as("the second caller").contains(pair.getPublic());
    assertThat(cache.cachedKeyIds()).containsExactly(KID);

    clock.resume();
    return first.get(10, TimeUnit.SECONDS);
  }

  @Test
  @DisplayName(
      "Lookup re-check: a caller paused between its miss and the gate finds the key another"
          + " caller cached, one source call in all")
  void aCallerPausedBetweenItsMissAndTheGateMakesNoSecondLookup() throws Exception {
    source.key(KID, pair.getPublic());
    ServiceKeyCache cache = cacheWithLimits(4, 10);

    Optional<PublicKey> first = pauseAFirstCallerAcrossASecondLookup(cache);

    assertThat(first).as("the first caller gets the key").contains(pair.getPublic());
    assertThat(source.callsFor(KID)).as("one source call for the two misses").isEqualTo(1);
    assertThat(source.totalCalls()).isEqualTo(1);
    assertThat(count(CACHE_MISSES)).as("each token that missed counts once").isEqualTo(2.0);
    assertThat(count(FAILURES)).isZero();
    assertThat(count(THROTTLED)).isZero();
    assertThat(count(REJECTED)).isZero();
  }

  @Test
  @DisplayName(
      "Lookup re-check: a leader that finds the key cached spends no lookup limit, so it is not"
          + " throttled when the limit is used up")
  void aLeaderThatFindsTheKeyCachedSpendsNoLookupLimit() throws Exception {
    source.key(KID, pair.getPublic());
    // one lookup per second: the second caller's lookup uses it up, the clock does not move
    ServiceKeyCache cache = cacheWithLimits(1, 1);

    Optional<PublicKey> first = pauseAFirstCallerAcrossASecondLookup(cache);

    assertThat(first).as("the first caller gets the cached key").contains(pair.getPublic());
    assertThat(source.totalCalls()).isEqualTo(1);
    assertThat(count(THROTTLED)).as("the re-check is not a throttled lookup").isZero();
    assertThat(count(FAILURES)).as("the re-check is not a failed lookup").isZero();
    assertThat(count(REJECTED)).isZero();
    assertThat(count(CACHE_MISSES)).isEqualTo(2.0);
  }
}

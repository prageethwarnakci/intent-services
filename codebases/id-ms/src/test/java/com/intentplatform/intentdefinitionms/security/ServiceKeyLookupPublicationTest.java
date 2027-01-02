package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.HeldServicePublicKeySource;
import com.intentplatform.intentdefinitionms.functional.support.ServiceEs256Tokens;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A key a lookup found is published to the key cache before the lookup stops merging the misses for
 * its {@code kid} (issue 1773, review finding CR-003; ID-AC-111: concurrent misses for one {@code
 * kid} make one lookup). So a miss that comes after the key is found either finds it in the cache
 * or waits on the same lookup, and never starts a second one. The publication keeps the
 * reconciliation rule of the cache (review finding CR-001): a key the cache refuses is refused to
 * every caller merged into the lookup. No test sleeps; the pause is a latch.
 */
class ServiceKeyLookupPublicationTest {

  private static final String CACHE_MISSES = "id_ms_service_jwt_key_cache_miss_count";
  private static final String KID = ServiceEs256Tokens.KID_GREEN;

  private final AtomicLong nanos = new AtomicLong(TimeUnit.HOURS.toNanos(7));
  private final KeyPair pair = ServiceEs256Tokens.newKeyPair();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final HeldServicePublicKeySource held = new HeldServicePublicKeySource(nanos::get);
  private final ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor();
  private final ServiceKeyLookupGate gate =
      new ServiceKeyLookupGate(
          held,
          new ServiceJwtProperties(
              null, null, Duration.ofSeconds(10), 4, 10, Duration.ofMinutes(5), 1024),
          new ServiceKeyMetrics(registry),
          nanos::get);

  @AfterEach
  void tearDown() {
    held.release();
    callers.shutdownNow();
    gate.close();
  }

  private double misses() {
    return registry.get(CACHE_MISSES).counter().count();
  }

  private void awaitMisses(double expected) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (misses() < expected) {
      assertThat(System.nanoTime()).as("misses counted in time").isLessThan(deadline);
      Thread.yield();
    }
  }

  @Test
  @DisplayName(
      "Lookup publication: a miss between the key's arrival and its caching joins the lookup,"
          + " one source call in all")
  void aMissWhileAFoundKeyIsBeingPublishedMakesNoSecondLookup() throws Exception {
    held.key(KID, pair.getPublic());
    CountDownLatch publishing = new CountDownLatch(1);
    CountDownLatch proceed = new CountDownLatch(1);

    Future<PublicKeyLookup> first =
        callers.submit(
            () ->
                gate.publicKeyFor(
                    KID,
                    key -> {
                      publishing.countDown();
                      try {
                        return proceed.await(10, TimeUnit.SECONDS);
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                      }
                    }));
    assertThat(publishing.await(10, TimeUnit.SECONDS))
        .as("the lookup has its key and is publishing it")
        .isTrue();

    Future<PublicKeyLookup> second = callers.submit(() -> gate.publicKeyFor(KID, key -> true));
    awaitMisses(2);
    proceed.countDown();

    assertThat(first.get(10, TimeUnit.SECONDS).foundKey()).contains(pair.getPublic());
    assertThat(second.get(10, TimeUnit.SECONDS).foundKey()).contains(pair.getPublic());
    assertThat(held.callsFor(KID)).as("one source call for the two misses").isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Lookup publication: through the cache, a found key is cached before the next miss can"
          + " start a lookup")
  void aFoundKeyIsCachedBeforeTheLookupIsReleased() throws Exception {
    held.key(KID, pair.getPublic());
    ServiceKeyCache cache = new ServiceKeyCache(gate);

    assertThat(cache.keyFor(KID)).contains(pair.getPublic());
    assertThat(cache.cachedKeyIds()).containsExactly(KID);
    assertThat(cache.keyFor(KID)).contains(pair.getPublic());
    assertThat(held.callsFor(KID)).isEqualTo(1);
    assertThat(misses()).as("the second use is served from the cache").isEqualTo(1.0);
  }

  @Test
  @DisplayName(
      "Lookup publication: a key the cache refuses after a complete reconciliation is refused to"
          + " every merged caller, and not cached")
  void aKeyTheCacheRefusesIsRefusedToEveryMergedCaller() throws Exception {
    held.key(KID, pair.getPublic()).holdLookups();
    ServiceKeyCache cache = new ServiceKeyCache(gate);

    List<Future<Optional<PublicKey>>> answers = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      answers.add(callers.submit(() -> cache.keyFor(KID)));
    }
    assertThat(held.awaitStarted(1)).isTrue();
    awaitMisses(3);
    // a complete reconciliation that finds the kid under no alias ends while the lookup runs
    assertThat(cache.reconciled(Set.of(ServiceEs256Tokens.KID_BLUE))).isEmpty();
    held.release();

    for (Future<Optional<PublicKey>> answer : answers) {
      assertThat(answer.get(10, TimeUnit.SECONDS)).isEmpty();
    }
    assertThat(cache.cachedKeyIds()).isEmpty();
    assertThat(cache.keyFor(KID)).isEmpty();
    assertThat(held.callsFor(KID)).isEqualTo(1);
  }
}

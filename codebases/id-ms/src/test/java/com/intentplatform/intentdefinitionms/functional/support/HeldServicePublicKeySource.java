package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.security.PublicKeyLookup;
import com.intentplatform.intentdefinitionms.security.ServicePublicKeySource;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * An in-process {@link ServicePublicKeySource} whose lookups a test can hold open, for the tests of
 * the bounds on key lookups. It records how many lookups were in flight at once (the largest number
 * too), the time each one started on the clock the test drives, and the calls per {@code kid}. A
 * held lookup waits until {@link #release()}, or until its thread is interrupted, which is how a
 * lookup that timed out is given up; an interrupted lookup answers not rememberable. A {@code kid}
 * without a scripted answer is answered as rejectable (the key store does not know it).
 */
public final class HeldServicePublicKeySource implements ServicePublicKeySource {

  /** The longest a held lookup waits, so a test that forgets to release cannot hang the build. */
  private static final long SAFETY_SECONDS = 30;

  private final LongSupplier clock;
  private final Map<String, PublicKeyLookup> answers = new ConcurrentHashMap<>();
  private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
  private final List<Long> startTimes = new CopyOnWriteArrayList<>();
  private final AtomicInteger inFlight = new AtomicInteger();
  private final AtomicInteger mostInFlight = new AtomicInteger();
  private final AtomicInteger interrupted = new AtomicInteger();
  private final Semaphore started = new Semaphore(0);
  private final Semaphore finished = new Semaphore(0);
  private volatile CountDownLatch hold;

  /** {@code clock} is read, in nanoseconds, when each lookup starts. */
  public HeldServicePublicKeySource(LongSupplier clock) {
    this.clock = clock;
  }

  /** Scripts a found key for {@code kid}. */
  public HeldServicePublicKeySource key(String kid, PublicKey key) {
    answers.put(kid, PublicKeyLookup.found(key));
    return this;
  }

  /** Scripts the answer for {@code kid}. */
  public HeldServicePublicKeySource answer(String kid, PublicKeyLookup lookup) {
    answers.put(kid, lookup);
    return this;
  }

  /** Every lookup that starts from now on waits until {@link #release()}. */
  public HeldServicePublicKeySource holdLookups() {
    hold = new CountDownLatch(1);
    return this;
  }

  /** Lets every held lookup answer; later lookups answer at once. */
  public void release() {
    CountDownLatch current = hold;
    hold = null;
    if (current != null) {
      current.countDown();
    }
  }

  @Override
  public PublicKeyLookup publicKeyFor(String kid) {
    calls.computeIfAbsent(kid, k -> new AtomicInteger()).incrementAndGet();
    startTimes.add(clock.getAsLong());
    int now = inFlight.incrementAndGet();
    mostInFlight.accumulateAndGet(now, Math::max);
    started.release();
    try {
      CountDownLatch current = hold;
      if (current != null && !current.await(SAFETY_SECONDS, TimeUnit.SECONDS)) {
        return PublicKeyLookup.notRememberable();
      }
      return answers.getOrDefault(kid, PublicKeyLookup.rejectable());
    } catch (InterruptedException e) {
      interrupted.incrementAndGet();
      Thread.currentThread().interrupt();
      return PublicKeyLookup.notRememberable();
    } finally {
      inFlight.decrementAndGet();
      finished.release();
    }
  }

  /** Waits until {@code count} more lookups have started; false if they did not within 10 s. */
  public boolean awaitStarted(int count) throws InterruptedException {
    return started.tryAcquire(count, 10, TimeUnit.SECONDS);
  }

  /** Waits until {@code count} more lookups have ended; false if they did not within 10 s. */
  public boolean awaitFinished(int count) throws InterruptedException {
    return finished.tryAcquire(count, 10, TimeUnit.SECONDS);
  }

  /** How many lookups were made for {@code kid}. */
  public int callsFor(String kid) {
    AtomicInteger count = calls.get(kid);
    return count == null ? 0 : count.get();
  }

  /** How many lookups were made in all. */
  public int totalCalls() {
    return startTimes.size();
  }

  /** The largest number of lookups that were in flight at the same time. */
  public int mostInFlight() {
    return mostInFlight.get();
  }

  /** How many held lookups ended because their thread was interrupted. */
  public int interruptedLookups() {
    return interrupted.get();
  }

  /**
   * The largest number of lookups that started within any one second of the clock: for each start,
   * the starts from it up to, but not including, one second later.
   */
  public int mostStartedInOneSecond() {
    List<Long> sorted = new ArrayList<>(startTimes);
    Collections.sort(sorted);
    int most = 0;
    int from = 0;
    for (int to = 0; to < sorted.size(); to++) {
      while (sorted.get(to) - sorted.get(from) >= TimeUnit.SECONDS.toNanos(1)) {
        from++;
      }
      most = Math.max(most, to - from + 1);
    }
    return most;
  }
}

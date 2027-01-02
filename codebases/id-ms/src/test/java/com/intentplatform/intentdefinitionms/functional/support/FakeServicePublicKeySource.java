package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.security.PublicKeyLookup;
import com.intentplatform.intentdefinitionms.security.ServicePublicKeySource;
import java.security.PublicKey;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An in-process {@link ServicePublicKeySource} with scripted answers, a call count per {@code kid}
 * and an optional delay, so tests can hold lookups open. A {@code kid} without a scripted answer is
 * answered as rejectable (the key store does not know it).
 */
public final class FakeServicePublicKeySource implements ServicePublicKeySource {

  private final Map<String, PublicKeyLookup> answers = new ConcurrentHashMap<>();
  private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
  private final List<String> callLog = new CopyOnWriteArrayList<>();
  private volatile Duration delay = Duration.ZERO;

  /** Scripts the answer for {@code kid}. */
  public FakeServicePublicKeySource answer(String kid, PublicKeyLookup lookup) {
    answers.put(kid, lookup);
    return this;
  }

  /** Scripts a found key for {@code kid}. */
  public FakeServicePublicKeySource key(String kid, PublicKey key) {
    return answer(kid, PublicKeyLookup.found(key));
  }

  /** Every later lookup waits this long before it answers. */
  public FakeServicePublicKeySource delay(Duration delay) {
    this.delay = delay;
    return this;
  }

  @Override
  public PublicKeyLookup publicKeyFor(String kid) {
    calls.computeIfAbsent(kid, k -> new AtomicInteger()).incrementAndGet();
    callLog.add(kid);
    Duration wait = delay;
    if (!wait.isZero()) {
      try {
        Thread.sleep(wait.toMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    return answers.getOrDefault(kid, PublicKeyLookup.rejectable());
  }

  /** How many lookups were made for {@code kid}. */
  public int callsFor(String kid) {
    AtomicInteger count = calls.get(kid);
    return count == null ? 0 : count.get();
  }

  /** How many lookups were made in all. */
  public int totalCalls() {
    return callLog.size();
  }
}

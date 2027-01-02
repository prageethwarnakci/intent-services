package com.intentplatform.intentdefinitionms.security;

import java.security.PublicKey;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Public keys of the service signing keys, cached by {@code kid} (ID MS Specification section 3.15,
 * Service JWT). A key is fetched from the key source on its first use and served from the cache
 * afterwards. Only a key the source returned is cached; a {@code kid} the source does not find, or
 * whose lookup did not finish, is not, so its next use asks the source again. Nothing is fetched at
 * start-up.
 *
 * <p>A key is kept only while it sits under one of the three signing aliases. {@link
 * #reconciled(Set)} takes the key ids a complete reconciliation found under the aliases: at once it
 * evicts every cached key outside them and sets its {@code kid} aside. A {@code kid} set aside is
 * refused without a lookup, even where the key source still returns its key, until a later complete
 * reconciliation finds it under an alias again; each such refusal counts one cache miss. A lookup
 * that began before a complete reconciliation ended may bring back a key that reconciliation found
 * under no alias; such a key is not cached, its {@code kid} is set aside too, and its own token is
 * refused. A key found under an alias is cached as usual, and a reconciliation that is not complete
 * changes none of this.
 *
 * <p>Insertion, eviction, the set-aside ids and the reconciliation count change together under one
 * lock, so no lookup can insert a key between a reconciliation's eviction and its end. A cached key
 * is read without the lock. The ids set aside are of keys the key source returned, so they are
 * bounded by the keys ID MS's role may read, not by the key ids tokens carry.
 */
public final class ServiceKeyCache implements ServiceKeyProvider {

  private final KeyLookup lookup;

  /** Counts one token refused because its {@code kid} is set aside, a cache miss. */
  private final Runnable setAsideMiss;

  private final Map<String, PublicKey> keys = new ConcurrentHashMap<>();
  private final Set<String> setAside = ConcurrentHashMap.newKeySet();
  private final Object lock = new Object();

  /** The key ids under the aliases at the last complete reconciliation; guarded by the lock. */
  private Set<String> underAnAlias = Set.of();

  /** How many complete reconciliations have ended; moved under the lock. */
  private final AtomicLong reconciliations = new AtomicLong();

  /**
   * A cache that asks {@code source} directly on each miss and caches what it finds afterwards. It
   * has no meters, so it counts no miss.
   */
  public ServiceKeyCache(ServicePublicKeySource source) {
    this.setAsideMiss = () -> {};
    this.lookup =
        (kid, cached, publish) -> {
          PublicKeyLookup answer = source.publicKeyFor(kid);
          return answer.outcome() == PublicKeyLookup.Outcome.FOUND && !publish.test(answer.key())
              ? PublicKeyLookup.notRememberable()
              : answer;
        };
  }

  /**
   * The cache of a deployed tier: a miss asks {@code gate}, which looks at the cache again before
   * it starts a lookup and caches a key it finds before it stops merging the misses for that {@code
   * kid} (see {@link ServiceKeyLookupGate#publicKeyFor(String, Supplier, Predicate)}). The gate
   * counts the misses that reach it; a token refused because its {@code kid} is set aside never
   * reaches it, and the cache counts it in {@code metrics}, once, as a cache miss and nothing else.
   */
  public ServiceKeyCache(ServiceKeyLookupGate gate, ServiceKeyMetrics metrics) {
    this.setAsideMiss = metrics::recordCacheMiss;
    this.lookup = gate::publicKeyFor;
  }

  /** As {@link #ServiceKeyCache(ServiceKeyLookupGate, ServiceKeyMetrics)}, on the gate's meters. */
  public ServiceKeyCache(ServiceKeyLookupGate gate) {
    this(gate, gate.metrics());
  }

  /**
   * A lookup that may first ask {@code cached} whether the key is cached by now, and hands a key it
   * finds to {@code publish}, which answers whether it was kept.
   */
  @FunctionalInterface
  private interface KeyLookup {
    PublicKeyLookup find(
        String kid, Supplier<Optional<PublicKey>> cached, Predicate<PublicKey> publish);
  }

  @Override
  public Optional<PublicKey> keyFor(String kid) {
    PublicKey cached = keys.get(kid);
    if (cached != null) {
      return Optional.of(cached);
    }
    if (setAside.contains(kid)) {
      setAsideMiss.run();
      return Optional.empty();
    }
    long startedAfter = reconciliations.get();
    return lookup
        .find(kid, () -> Optional.ofNullable(keys.get(kid)), key -> admit(kid, key, startedAfter))
        .foundKey();
  }

  /**
   * Caches the key a lookup found, unless its {@code kid} is set aside, or a complete
   * reconciliation ended after the lookup began ({@code startedAfter} is the count read before it)
   * and found the {@code kid} under no alias; then the {@code kid} is set aside.
   *
   * @return whether the key was cached
   */
  boolean admit(String kid, PublicKey key, long startedAfter) {
    synchronized (lock) {
      if (setAside.contains(kid)) {
        return false;
      }
      if (reconciliations.get() != startedAfter && !underAnAlias.contains(kid)) {
        setAside.add(kid);
        return false;
      }
      keys.putIfAbsent(kid, key);
      return true;
    }
  }

  /**
   * Applies a complete reconciliation: evicts every cached key whose {@code kid} is not in {@code
   * keyIdsUnderTheAliases} and sets it aside, takes back every {@code kid} set aside that is in it,
   * and counts the reconciliation. Only a reconciliation in which all three alias reads succeeded
   * may call this.
   *
   * @return the key ids evicted
   */
  public Set<String> reconciled(Set<String> keyIdsUnderTheAliases) {
    Set<String> aliased = Set.copyOf(keyIdsUnderTheAliases);
    synchronized (lock) {
      Set<String> evicted = new HashSet<>();
      for (String kid : keys.keySet()) {
        if (!aliased.contains(kid)) {
          keys.remove(kid);
          setAside.add(kid);
          evicted.add(kid);
        }
      }
      setAside.removeAll(aliased);
      underAnAlias = aliased;
      reconciliations.incrementAndGet();
      return Set.copyOf(evicted);
    }
  }

  /** The key ids now cached. */
  public Set<String> cachedKeyIds() {
    synchronized (lock) {
      return Set.copyOf(keys.keySet());
    }
  }

  /**
   * Removes the key of {@code kid} without setting it aside, so its next use fetches it again. The
   * reconciliation does not use this; it uses {@link #reconciled(Set)}.
   */
  public void evict(String kid) {
    synchronized (lock) {
      keys.remove(kid);
    }
  }
}

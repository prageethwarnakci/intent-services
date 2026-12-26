package com.intentplatform.intentdefinitionms.config;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;

/**
 * {@link ConcurrentMapCacheManager} whose caches expire entries after a configured TTL, instead of
 * never expiring. This is the non-Redis (dev/test/single-node) fallback; the "prod" profile
 * requires Redis (see {@link ReadCacheConfiguration}) for cross-replica consistency. Without this,
 * a local/test run without Redis would silently never honor {@code intent.cache.*}'s documented
 * TTLs, masking cache-invalidity bugs that only surface once Redis is in the loop.
 */
class TtlConcurrentMapCacheManager extends ConcurrentMapCacheManager {

  private final Map<String, Duration> ttlByCacheName;

  TtlConcurrentMapCacheManager(String[] cacheNames, Map<String, Duration> ttlByCacheName) {
    // Deliberately use the no-arg super constructor, not super(cacheNames): that overload eagerly
    // calls the overridden createConcurrentMapCache() via setCacheNames() before this subclass's
    // field initializers run, so ttlByCacheName would still be null. Assign the field first, then
    // trigger cache creation explicitly via setCacheNames().
    super();
    this.ttlByCacheName = Map.copyOf(ttlByCacheName);
    setCacheNames(List.of(cacheNames));
  }

  @Override
  protected Cache createConcurrentMapCache(String name) {
    Duration ttl = ttlByCacheName.get(name);
    if (ttl == null) {
      return super.createConcurrentMapCache(name);
    }
    return new TtlConcurrentMapCache(name, isAllowNullValues(), ttl);
  }

  private static final class TtlConcurrentMapCache extends ConcurrentMapCache {

    private final Duration ttl;
    private final ConcurrentHashMap<Object, Instant> expiryByKey = new ConcurrentHashMap<>();

    TtlConcurrentMapCache(String name, boolean allowNullValues, Duration ttl) {
      super(name, new ConcurrentHashMap<>(256), allowNullValues);
      this.ttl = ttl;
    }

    @Override
    protected Object lookup(Object key) {
      Instant expiresAt = expiryByKey.get(key);
      if (expiresAt != null && Instant.now().isAfter(expiresAt)) {
        evict(key);
        return null;
      }
      return super.lookup(key);
    }

    @Override
    public void put(Object key, Object value) {
      expiryByKey.put(key, Instant.now().plus(ttl));
      super.put(key, value);
    }

    @Override
    public ValueWrapper putIfAbsent(Object key, Object value) {
      expiryByKey.putIfAbsent(key, Instant.now().plus(ttl));
      return super.putIfAbsent(key, value);
    }

    @Override
    public void evict(Object key) {
      expiryByKey.remove(key);
      super.evict(key);
    }

    @Override
    public void clear() {
      expiryByKey.clear();
      super.clear();
    }
  }
}

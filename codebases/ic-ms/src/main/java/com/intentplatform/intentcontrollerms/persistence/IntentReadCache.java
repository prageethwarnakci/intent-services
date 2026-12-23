package com.intentplatform.intentcontrollerms.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.config.ReadCacheConfiguration;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.cache.RedisCache;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.stereotype.Service;

/**
 * The read cache for the GET routes (ADR-019), a copy of the source of truth that is never a hard
 * dependency: every call to the cache backend runs behind the {@code ic-ms-redis-cache} circuit
 * breaker, and a failed, skipped or corrupt cache call is answered as a miss so the caller reads
 * PostgreSQL.
 *
 * <p>Two caches hold the entries: {@code ic-ms-single-resource} (one entry per intent and one per
 * report, holding the full item so a {@code fields} projection is applied after the read) and
 * {@code ic-ms-list} (one entry per request shape, {@code fields} included). Keys carry only the
 * request shape, never the caller. Inside the list cache the key prefix tells the kinds apart:
 * {@value #INTENT_LIST_PREFIX} for intent lists and {@value #REPORT_LIST_PREFIX} for report lists,
 * so a removal can target intent lists alone.
 *
 * <p>Nothing here is logged except a failed read: a skipped or failed write, removal or clear is
 * counted instead (bypass, write, eviction and invalidation failure), because an open breaker or a
 * Redis outage would otherwise flood the log with one line per call.
 */
@Service
public class IntentReadCache {

  private static final Logger log = LoggerFactory.getLogger(IntentReadCache.class);

  /** Circuit breaker instance configured in application.yml (ADR-001 naming). */
  static final String CACHE_BREAKER_NAME = "ic-ms-redis-cache";

  static final String INTENT_LIST_PREFIX = "intent-list:";
  static final String REPORT_LIST_PREFIX = "intent-report-list:";

  /**
   * A single item as stored: the full body, before any {@code fields} projection. {@code
   * remainingSeconds} is the whole seconds a cached entry has left, or null for an answer from the
   * source (or when the time cannot be read).
   */
  public record CachedObject(
      ObjectNode body, String etag, String lastModified, Long remainingSeconds) {
    public CachedObject(ObjectNode body, String etag, String lastModified) {
      this(body, etag, lastModified, null);
    }
  }

  /** A list page as stored: the projected items with the total the page was cut from. */
  public record CachedList(ArrayNode body, long total, String etag, Long remainingSeconds) {
    public CachedList(ArrayNode body, long total, String etag) {
      this(body, total, etag, null);
    }
  }

  private final CacheManager cacheManager;
  private final ObjectMapper objectMapper;
  private final IcMsMetricsService metricsService;
  private final CircuitBreaker cacheBreaker;
  private final CacheEntryTimeToLive timeToLive;

  public IntentReadCache(
      CacheManager cacheManager,
      ObjectMapper objectMapper,
      CircuitBreakerRegistry circuitBreakerRegistry,
      IcMsMetricsService metricsService,
      ObjectProvider<CacheEntryTimeToLive> timeToLive) {
    this.cacheManager = cacheManager;
    this.objectMapper = objectMapper;
    this.metricsService = metricsService;
    this.timeToLive = timeToLive.getIfAvailable();
    this.cacheBreaker = circuitBreakerRegistry.circuitBreaker(CACHE_BREAKER_NAME);
    // Refreshes and removals skipped while the breaker was open can leave a superseded entry
    // behind, so recovery clears both caches once; no write clears a whole cache.
    this.cacheBreaker
        .getEventPublisher()
        .onStateTransition(
            event -> {
              if (event.getStateTransition()
                  == CircuitBreaker.StateTransition.HALF_OPEN_TO_CLOSED) {
                clearBothCaches();
              }
            });
  }

  static String intentKey(String intentId) {
    return "intent:" + intentId;
  }

  static String reportKey(String intentId, String reportId) {
    return "intent-report:" + intentId + "/" + reportId;
  }

  static String intentListKey(String requestShape) {
    return INTENT_LIST_PREFIX + requestShape;
  }

  static String reportListKey(String intentId, String fields) {
    return REPORT_LIST_PREFIX + intentId + ":fields=" + fields;
  }

  public Optional<CachedObject> getObject(String key) {
    return read(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE, key, false)
        .map(
            node ->
                new CachedObject(
                    (ObjectNode) node.path("body"),
                    text(node, "etag"),
                    text(node, "lastModified"),
                    remainingSeconds(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE, key)));
  }

  public void putObject(String key, CachedObject entry) {
    ObjectNode payload = objectMapper.createObjectNode();
    payload.set("body", entry.body());
    payload.put("etag", entry.etag());
    payload.put("lastModified", entry.lastModified());
    write(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE, key, payload);
  }

  public Optional<CachedList> getList(String key) {
    return read(ReadCacheConfiguration.LIST_CACHE, key, true)
        .map(
            node ->
                new CachedList(
                    (ArrayNode) node.path("body"),
                    node.path("total").asLong(),
                    text(node, "etag"),
                    remainingSeconds(ReadCacheConfiguration.LIST_CACHE, key)));
  }

  public void putList(String key, CachedList entry) {
    ObjectNode payload = objectMapper.createObjectNode();
    payload.set("body", entry.body());
    payload.put("total", entry.total());
    payload.put("etag", entry.etag());
    write(ReadCacheConfiguration.LIST_CACHE, key, payload);
  }

  /** Removes one single-item entry by its exact key; a skipped or failed removal is counted. */
  public void evictObject(String key) {
    evict(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE, key);
  }

  /** Removes one list entry by its exact key; a skipped or failed removal is counted. */
  public void evictList(String key) {
    evict(ReadCacheConfiguration.LIST_CACHE, key);
  }

  /**
   * Removes every cached Intent list entry with a SCAN limited to the {@value #INTENT_LIST_PREFIX}
   * key prefix under this service's own list cache name. IntentReport lists share the cache and are
   * left alone. A skipped or failed removal is counted as an invalidation failure.
   */
  public void removeIntentLists() {
    try {
      Cache cache = requiredCache(ReadCacheConfiguration.LIST_CACHE);
      cacheBreaker.executeRunnable(() -> removeKeysWithPrefix(cache, INTENT_LIST_PREFIX));
    } catch (CallNotPermittedException | DataAccessException | SerializationException failure) {
      metricsService.recordCacheInvalidationFailure();
    } catch (RuntimeException defect) {
      logDefect("invalidation", ReadCacheConfiguration.LIST_CACHE, defect);
    }
  }

  private static void removeKeysWithPrefix(Cache cache, String prefix) {
    if (cache instanceof RedisCache redisCache) {
      redisCache.clear(prefix + "*");
    } else if (cache.getNativeCache() instanceof Map<?, ?> entries) {
      for (Object key : List.copyOf(entries.keySet())) {
        if (key instanceof String text && text.startsWith(prefix)) {
          cache.evict(key);
        }
      }
    } else {
      cache.clear();
    }
  }

  private void clearBothCaches() {
    clearCache(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE);
    clearCache(ReadCacheConfiguration.LIST_CACHE);
  }

  private void clearCache(String cacheName) {
    try {
      Cache cache = requiredCache(cacheName);
      cacheBreaker.executeRunnable(cache::clear);
    } catch (CallNotPermittedException | DataAccessException | SerializationException failure) {
      metricsService.recordCacheInvalidationFailure();
    } catch (RuntimeException defect) {
      logDefect("invalidation", cacheName, defect);
    }
  }

  private void evict(String cacheName, String key) {
    try {
      Cache cache = requiredCache(cacheName);
      cacheBreaker.executeRunnable(() -> cache.evict(key));
    } catch (CallNotPermittedException | DataAccessException | SerializationException failure) {
      metricsService.recordCacheEvictionFailure();
    } catch (RuntimeException defect) {
      logDefect("removal", cacheName, defect);
    }
  }

  /**
   * Reads and shape-checks one entry: the payload must be an object whose {@code body} is an array
   * for a list and an object for a single item. Anything else is corrupt and is answered as a miss,
   * like an unreadable payload.
   */
  private Optional<JsonNode> read(String cacheName, String key, boolean listBody) {
    Cache cache = requiredCache(cacheName);
    try {
      Cache.ValueWrapper cached = cacheBreaker.executeSupplier(() -> cache.get(key));
      if (cached != null && cached.get() instanceof String payload) {
        try {
          JsonNode node = objectMapper.readTree(payload);
          JsonNode body = node == null ? null : node.get("body");
          if (body != null && (listBody ? body.isArray() : body.isObject())) {
            return Optional.of(node);
          }
          evictCorruptEntry(cache, key);
        } catch (Exception corrupt) {
          evictCorruptEntry(cache, key);
        }
      }
    } catch (CallNotPermittedException skippedWhileOpen) {
      // The breaker is open: nothing reached the backend; the caller reads the source.
      metricsService.recordCacheBypass();
    } catch (DataAccessException | SerializationException failure) {
      metricsService.recordCacheReadFailure();
      log.warn(
          "cache read failed, falling back to the source of truth: cache={} errorType={}"
              + " errorMessage={}",
          cacheName,
          failure.getClass().getSimpleName(),
          failure.getMessage());
      if (failure instanceof SerializationException) {
        evictCorruptEntry(cache, key);
      }
    }
    return Optional.empty();
  }

  /** Whole seconds the entry has left, or null when unknown (the caller uses the full time). */
  private Long remainingSeconds(String cacheName, String key) {
    if (timeToLive == null) {
      return null;
    }
    try {
      OptionalLong millis =
          cacheBreaker.executeSupplier(() -> timeToLive.remainingMillis(cacheName, key));
      return millis.isPresent() ? millis.getAsLong() / 1000 : null;
    } catch (RuntimeException unreadable) {
      return null;
    }
  }

  private static String text(JsonNode node, String field) {
    return node.hasNonNull(field) ? node.get(field).asText() : null;
  }

  /**
   * Runs a cache write. The read that triggered it has already succeeded, so a skipped or failed
   * write is counted and dropped: the entry expires on its own time to live.
   */
  private void write(String cacheName, String key, ObjectNode payload) {
    Consumer<Cache> store =
        cache -> {
          String serialised;
          try {
            serialised = objectMapper.writeValueAsString(payload);
          } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Unable to serialise the cache entry", failure);
          }
          cacheBreaker.executeRunnable(() -> cache.put(key, serialised));
        };
    try {
      store.accept(requiredCache(cacheName));
    } catch (CallNotPermittedException skippedWhileOpen) {
      // The breaker is open: nothing reached the backend.
      metricsService.recordCacheBypass();
    } catch (DataAccessException | SerializationException failure) {
      metricsService.recordCacheWriteFailure();
    } catch (RuntimeException defect) {
      logDefect("write", cacheName, defect);
    }
  }

  private void logDefect(String operation, String cacheName, RuntimeException defect) {
    log.error(
        "cache {} failed due to a non-cache defect: cache={} errorType={} errorMessage={}",
        operation,
        cacheName,
        defect.getClass().getSimpleName(),
        defect.getMessage(),
        defect);
  }

  private void evictCorruptEntry(Cache cache, String key) {
    try {
      cacheBreaker.executeRunnable(() -> cache.evict(key));
    } catch (RuntimeException evictionFailure) {
      // The entry stays until its time to live ends; nothing more to do on a read path.
    }
  }

  private Cache requiredCache(String name) {
    Cache cache = cacheManager.getCache(name);
    if (cache == null) {
      throw new IllegalStateException("Required cache is not configured: " + name);
    }
    return cache;
  }
}

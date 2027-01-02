package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.config.ReadCacheConfiguration;
import com.intentplatform.intentdefinitionms.error.ResourceNotFoundException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.core.NestedRuntimeException;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.stereotype.Service;

@Service
public class IntentSpecificationReadCache {

  private static final Logger log = LoggerFactory.getLogger(IntentSpecificationReadCache.class);

  /** Circuit breaker instance configured in application.yml (ADR-001 naming). */
  static final String CACHE_BREAKER_NAME = "id-ms-redis-cache";

  private final CacheManager cacheManager;
  private final ObjectMapper objectMapper;
  private final IdMsMetricsService metricsService;
  private final CircuitBreaker cacheBreaker;
  private final CacheEntryTimeToLive timeToLive;

  /**
   * Standalone form with an unconfigured default breaker, for callers that do not have the governed
   * registry; the application uses the registry-taking constructor.
   */
  public IntentSpecificationReadCache(
      CacheManager cacheManager, ObjectMapper objectMapper, IdMsMetricsService metricsService) {
    this(cacheManager, objectMapper, metricsService, CircuitBreakerRegistry.ofDefaults());
  }

  public IntentSpecificationReadCache(
      CacheManager cacheManager,
      ObjectMapper objectMapper,
      IdMsMetricsService metricsService,
      CircuitBreakerRegistry circuitBreakerRegistry) {
    this(
        cacheManager,
        objectMapper,
        metricsService,
        circuitBreakerRegistry,
        (CacheEntryTimeToLive) null);
  }

  @Autowired
  public IntentSpecificationReadCache(
      CacheManager cacheManager,
      ObjectMapper objectMapper,
      IdMsMetricsService metricsService,
      CircuitBreakerRegistry circuitBreakerRegistry,
      ObjectProvider<CacheEntryTimeToLive> timeToLive) {
    this(
        cacheManager,
        objectMapper,
        metricsService,
        circuitBreakerRegistry,
        timeToLive == null ? null : timeToLive.getIfAvailable());
  }

  IntentSpecificationReadCache(
      CacheManager cacheManager,
      ObjectMapper objectMapper,
      IdMsMetricsService metricsService,
      CircuitBreakerRegistry circuitBreakerRegistry,
      CacheEntryTimeToLive timeToLive) {
    this.timeToLive = timeToLive;
    this.cacheManager = cacheManager;
    this.objectMapper = objectMapper;
    this.metricsService = metricsService;
    this.cacheBreaker = circuitBreakerRegistry.circuitBreaker(CACHE_BREAKER_NAME);
    // Refreshes skipped while the breaker was open can leave a superseded entry behind, so recovery
    // clears both caches once; no write clears the cache.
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

  public CachedObject loadObject(
      String requestShape, boolean bypass, Supplier<CachedObject> sourceResponse) {
    return loadObject(requestShape, bypass, body -> true, sourceResponse);
  }

  /**
   * Loads a single resource through the cache. A cached entry whose body fails {@code servableBody}
   * is evicted and treated as a miss, so a stale entry can never bypass an invariant the
   * source-of-truth lookup enforces.
   */
  public CachedObject loadObject(
      String requestShape,
      boolean bypass,
      Predicate<ObjectNode> servableBody,
      Supplier<CachedObject> sourceResponse) {
    if (bypass) {
      metricsService.recordCacheBypass();
      CachedObject fresh;
      try {
        fresh = sourceResponse.get();
      } catch (ResourceNotFoundException notFound) {
        // The source has nothing: a stale entry must not outlive this answer.
        evictObject(requestShape);
        throw notFound;
      }
      putObject(requestShape, fresh);
      return fresh;
    }
    Cache cache = requiredCache(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE);
    Cache.ValueWrapper cached;
    try {
      cached = cacheBreaker.executeSupplier(() -> cache.get(cacheKey(requestShape)));
    } catch (CallNotPermittedException exception) {
      metricsService.recordCacheBypass();
      return sourceResponse.get();
    } catch (DataAccessException | SerializationException exception) {
      recordCacheReadFailure(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE, exception);
      if (exception instanceof SerializationException) {
        evictCorruptEntry(cache, requestShape);
      }
      return sourceResponse.get();
    }
    if (cached != null && cached.get() instanceof String payload) {
      try {
        JsonNode node = objectMapper.readTree(payload);
        ObjectNode body = (ObjectNode) node.path("body");
        if (servableBody.test(body)) {
          metricsService.recordCacheHit();
          return new CachedObject(
              body,
              node.path("etag").asText(),
              remainingSeconds(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE, requestShape));
        }
        evictCorruptEntry(cache, requestShape);
      } catch (Exception exception) {
        evictCorruptEntry(cache, requestShape);
      }
    }
    metricsService.recordCacheMiss();
    CachedObject fresh = sourceResponse.get();
    putObject(requestShape, fresh);
    return fresh;
  }

  public CachedList loadList(
      String requestShape, boolean bypass, Supplier<CachedList> sourceResponse) {
    if (bypass) {
      metricsService.recordCacheBypass();
      CachedList fresh = sourceResponse.get();
      putList(requestShape, fresh);
      return fresh;
    }
    Cache cache = requiredCache(ReadCacheConfiguration.LIST_CACHE);
    Cache.ValueWrapper cached;
    try {
      cached = cacheBreaker.executeSupplier(() -> cache.get(cacheKey(requestShape)));
    } catch (CallNotPermittedException exception) {
      metricsService.recordCacheBypass();
      return sourceResponse.get();
    } catch (DataAccessException | SerializationException exception) {
      recordCacheReadFailure(ReadCacheConfiguration.LIST_CACHE, exception);
      if (exception instanceof SerializationException) {
        evictCorruptEntry(cache, requestShape);
      }
      return sourceResponse.get();
    }
    if (cached != null && cached.get() instanceof String payload) {
      try {
        JsonNode node = objectMapper.readTree(payload);
        metricsService.recordCacheHit();
        return new CachedList(
            (ArrayNode) node.path("body"),
            node.path("total").asLong(),
            node.path("etag").asText(),
            remainingSeconds(ReadCacheConfiguration.LIST_CACHE, requestShape));
      } catch (Exception exception) {
        evictCorruptEntry(cache, requestShape);
      }
    }
    metricsService.recordCacheMiss();
    CachedList fresh = sourceResponse.get();
    putList(requestShape, fresh);
    return fresh;
  }

  /**
   * Refreshes one single-item entry after a lifecycle change: reads the source through {@code
   * sourceSupplier} (the read a {@code no-cache} request runs) and stores the result. If the source
   * has nothing, or its read fails, the entry is removed instead; a failed read is also counted.
   * Never throws: the write that triggered the refresh has already committed.
   */
  public void refreshObject(String requestShape, Supplier<CachedObject> sourceSupplier) {
    CachedObject fresh;
    try {
      fresh = sourceSupplier.get();
    } catch (ResourceNotFoundException notFound) {
      evictObject(requestShape);
      return;
    } catch (RuntimeException sourceFailure) {
      metricsService.recordCacheRefreshSourceFailure();
      log.warn(
          "cache refresh could not read the source of truth, removing the entry: errorType={}"
              + " errorMessage={}",
          sourceFailure.getClass().getSimpleName(),
          sourceFailure.getMessage());
      evictObject(requestShape);
      return;
    }
    putObject(requestShape, fresh);
  }

  /** Removes one single-item entry; a skipped or failed removal is counted, not logged. */
  public void evictObject(String requestShape) {
    try {
      Cache cache = requiredCache(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE);
      String key = cacheKey(requestShape);
      cacheBreaker.executeRunnable(() -> cache.evict(key));
    } catch (CallNotPermittedException | DataAccessException | SerializationException exception) {
      metricsService.recordCacheEvictionFailure();
    } catch (RuntimeException exception) {
      log.error(
          "cache removal failed due to a non-cache defect: errorType={} errorMessage={}",
          exception.getClass().getSimpleName(),
          exception.getMessage(),
          exception);
    }
  }

  /** Removes every cached list entry; a skipped or failed removal counts as an invalidation. */
  public void clearListCache() {
    clearCache(ReadCacheConfiguration.LIST_CACHE);
  }

  /** Whole seconds the entry has left, or null when unknown (the caller uses the full time). */
  private Long remainingSeconds(String cacheName, String requestShape) {
    if (timeToLive == null) {
      return null;
    }
    try {
      OptionalLong millis =
          cacheBreaker.executeSupplier(() -> timeToLive.remainingMillis(cacheName, requestShape));
      return millis.isPresent() ? millis.getAsLong() / 1000 : null;
    } catch (RuntimeException unreadable) {
      return null;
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
    } catch (CallNotPermittedException | DataAccessException | SerializationException exception) {
      metricsService.recordCacheInvalidationFailure();
    } catch (RuntimeException exception) {
      log.error(
          "cache invalidation failed due to a non-cache defect: cache={} errorType={}"
              + " errorMessage={}",
          cacheName,
          exception.getClass().getSimpleName(),
          exception.getMessage(),
          exception);
    }
  }

  public boolean cacheBypassRequested(String cacheControl) {
    return Optional.ofNullable(cacheControl).stream()
        .flatMap(value -> java.util.Arrays.stream(value.split(",")))
        .map(String::trim)
        .anyMatch("no-cache"::equalsIgnoreCase);
  }

  private void putObject(String requestShape, CachedObject response) {
    ObjectNode payload = objectMapper.createObjectNode();
    payload.set("body", response.body().deepCopy());
    payload.put("etag", response.etag());
    put(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE, requestShape, payload);
  }

  private void putList(String requestShape, CachedList response) {
    ObjectNode payload = objectMapper.createObjectNode();
    payload.set("body", response.body().deepCopy());
    payload.put("total", response.total());
    payload.put("etag", response.etag());
    put(ReadCacheConfiguration.LIST_CACHE, requestShape, payload);
  }

  private void put(String cacheName, String requestShape, ObjectNode payload) {
    try {
      Cache cache = requiredCache(cacheName);
      String key = cacheKey(requestShape);
      String serialised = objectMapper.writeValueAsString(payload);
      cacheBreaker.executeRunnable(() -> cache.put(key, serialised));
    } catch (CallNotPermittedException exception) {
      metricsService.recordCacheBypass();
    } catch (DataAccessException | SerializationException exception) {
      metricsService.recordCacheWriteFailure();
    } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException exception) {
      log.error(
          "cache write failed due to a non-cache defect: cache={} errorType={} errorMessage={}",
          cacheName,
          exception.getClass().getSimpleName(),
          exception.getMessage(),
          exception);
    }
  }

  private void recordCacheReadFailure(String cacheName, NestedRuntimeException exception) {
    metricsService.recordCacheReadFailure();
    Throwable mostSpecificCause = exception.getMostSpecificCause();
    String causedBy =
        mostSpecificCause == exception
            ? "none"
            : mostSpecificCause.getClass().getSimpleName() + ": " + mostSpecificCause.getMessage();
    log.warn(
        "cache read failed, falling back to source of truth store: cache={} errorType={}"
            + " errorMessage={} causedBy={}",
        cacheName,
        exception.getClass().getSimpleName(),
        exception.getMessage(),
        causedBy);
  }

  private void evictCorruptEntry(Cache cache, String requestShape) {
    try {
      cacheBreaker.executeRunnable(() -> cache.evict(cacheKey(requestShape)));
    } catch (CallNotPermittedException skippedWhileOpen) {
      // The entry stays until TTL expiry or the clear on breaker close; nothing reached the
      // backend.
    } catch (RuntimeException evictionFailure) {
      log.warn(
          "evicting a corrupt cache entry failed, entry remains until TTL expiry: errorType={}"
              + " errorMessage={}",
          evictionFailure.getClass().getSimpleName(),
          evictionFailure.getMessage());
    }
  }

  private Cache requiredCache(String name) {
    Cache cache = cacheManager.getCache(name);
    if (cache == null) {
      throw new IllegalStateException("Required cache is not configured: " + name);
    }
    return cache;
  }

  private String cacheKey(String requestShape) {
    return requestShape;
  }

  /**
   * A single resource. {@code remainingSeconds} is the whole seconds a cached entry has left, or
   * null for an answer from the source (or when the time cannot be read).
   */
  public record CachedObject(ObjectNode body, String etag, Long remainingSeconds) {
    public CachedObject(ObjectNode body, String etag) {
      this(body, etag, null);
    }
  }

  /** A list page; {@code remainingSeconds} as for {@link CachedObject}. */
  public record CachedList(ArrayNode body, long total, String etag, Long remainingSeconds) {
    public CachedList(ArrayNode body, long total, String etag) {
      this(body, total, etag, null);
    }
  }
}

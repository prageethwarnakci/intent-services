package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.config.ReadCacheConfiguration;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.OptionalLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;

/**
 * The read cache over an in-memory cache manager (OpenSpec change {@code
 * cache-refresh-at-lifecycle}, task 2.5; ADR-019), the path used when Redis is off: the Intent list
 * removal, the recovery clear, and the time left read from the {@link CacheEntryTimeToLive}.
 */
class IntentReadCacheInMemoryTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager();
  private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final IcMsMetricsService metrics =
      new IcMsMetricsService(registry, mock(InternalEventOutboxRecordRepository.class));

  private CacheEntryTimeToLive timeToLive;
  private IntentReadCache cache;

  @BeforeEach
  void setUp() {
    cache = newCache();
  }

  private IntentReadCache newCache() {
    return new IntentReadCache(cacheManager, mapper, breakers, metrics, provider());
  }

  private ObjectProvider<CacheEntryTimeToLive> provider() {
    return new ObjectProvider<>() {
      @Override
      public CacheEntryTimeToLive getObject() {
        return timeToLive;
      }

      @Override
      public CacheEntryTimeToLive getIfAvailable() {
        return timeToLive;
      }

      @Override
      public CacheEntryTimeToLive getIfUnique() {
        return timeToLive;
      }
    };
  }

  private IntentReadCache.CachedObject item() {
    ObjectNode body = mapper.createObjectNode().put("id", "i1");
    return new IntentReadCache.CachedObject(body, "\"e\"", "lm");
  }

  private IntentReadCache.CachedList list() {
    return new IntentReadCache.CachedList(mapper.createArrayNode(), 0, "\"e\"");
  }

  private double counter(String name) {
    return registry.get(name).counter().count();
  }

  @Test
  @DisplayName("ADR-019 rule 1: removeIntentLists removes intent-list keys and keeps report lists")
  void removeIntentListsKeepsTheReportLists() {
    cache.putList(IntentReadCache.intentListKey("a"), list());
    cache.putList(IntentReadCache.intentListKey("b"), list());
    cache.putList(IntentReadCache.reportListKey("i1", "x"), list());
    cache.putObject(IntentReadCache.intentKey("i1"), item());

    cache.removeIntentLists();

    assertThat(cache.getList(IntentReadCache.intentListKey("a"))).isEmpty();
    assertThat(cache.getList(IntentReadCache.intentListKey("b"))).isEmpty();
    assertThat(cache.getList(IntentReadCache.reportListKey("i1", "x"))).isPresent();
    assertThat(cache.getObject(IntentReadCache.intentKey("i1"))).isPresent();
  }

  @Test
  @DisplayName("ADR-019 rule 1: removeIntentLists on an empty cache is a no-op and counts nothing")
  void removeIntentListsOnAnEmptyCacheCountsNothing() {
    cache.removeIntentLists();

    assertThat(counter("ic_ms_cache_invalidation_failure_count")).isZero();
  }

  @Test
  @DisplayName("ADR-019 rule 13: the recovery clear empties both caches when the breaker closes")
  void theRecoveryClearEmptiesBothCaches() {
    cache.putObject(IntentReadCache.intentKey("i1"), item());
    cache.putList(IntentReadCache.intentListKey("a"), list());
    CircuitBreaker breaker = breakers.circuitBreaker(IntentReadCache.CACHE_BREAKER_NAME);

    breaker.transitionToOpenState();
    breaker.transitionToHalfOpenState();
    breaker.transitionToClosedState();

    assertThat(cacheManager.getCache(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE).get("intent:i1"))
        .isNull();
    assertThat(cache.getList(IntentReadCache.intentListKey("a"))).isEmpty();
    assertThat(counter("ic_ms_cache_invalidation_failure_count")).isZero();
  }

  @Test
  @DisplayName("ADR-019 rule 13: no clear when the breaker opens or half-opens")
  void noClearBeforeTheBreakerCloses() {
    cache.putObject(IntentReadCache.intentKey("i1"), item());
    CircuitBreaker breaker = breakers.circuitBreaker(IntentReadCache.CACHE_BREAKER_NAME);

    breaker.transitionToOpenState();
    breaker.transitionToHalfOpenState();

    assertThat(cacheManager.getCache(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE).get("intent:i1"))
        .isNotNull();
  }

  @Test
  @DisplayName("ADR-019: the time left is the milliseconds from the reader, in whole seconds")
  void timeLeftIsWholeSeconds() {
    timeToLive = (cacheName, key) -> OptionalLong.of(59_999);
    cache = newCache();
    cache.putObject(IntentReadCache.intentKey("i1"), item());
    cache.putList(IntentReadCache.intentListKey("a"), list());

    assertThat(cache.getObject(IntentReadCache.intentKey("i1")).orElseThrow().remainingSeconds())
        .isEqualTo(59L);
    assertThat(cache.getList(IntentReadCache.intentListKey("a")).orElseThrow().remainingSeconds())
        .isEqualTo(59L);
  }

  @Test
  @DisplayName("ADR-019: the reader is asked for the cache the entry lives in")
  void theReaderIsAskedForTheRightCacheAndKey() {
    java.util.List<String> asked = new java.util.ArrayList<>();
    timeToLive =
        (cacheName, key) -> {
          asked.add(cacheName + "|" + key);
          return OptionalLong.of(1000);
        };
    cache = newCache();
    cache.putObject(IntentReadCache.intentKey("i1"), item());
    cache.putList(IntentReadCache.intentListKey("a"), list());

    cache.getObject(IntentReadCache.intentKey("i1"));
    cache.getList(IntentReadCache.intentListKey("a"));

    assertThat(asked)
        .containsExactly(
            ReadCacheConfiguration.SINGLE_RESOURCE_CACHE + "|intent:i1",
            ReadCacheConfiguration.LIST_CACHE + "|intent-list:a");
  }

  @Test
  @DisplayName("ADR-019: an empty reader answer leaves the time left unknown")
  void anEmptyAnswerLeavesTheTimeLeftUnknown() {
    timeToLive = (cacheName, key) -> OptionalLong.empty();
    cache = newCache();
    cache.putObject(IntentReadCache.intentKey("i1"), item());

    assertThat(cache.getObject(IntentReadCache.intentKey("i1")).orElseThrow().remainingSeconds())
        .isNull();
  }

  @Test
  @DisplayName("ADR-019: a failing reader leaves the time left unknown and the read still hits")
  void aFailingReaderLeavesTheTimeLeftUnknown() {
    timeToLive =
        (cacheName, key) -> {
          throw new IllegalStateException("PTTL failed");
        };
    cache = newCache();
    cache.putObject(IntentReadCache.intentKey("i1"), item());

    assertThat(cache.getObject(IntentReadCache.intentKey("i1")))
        .hasValueSatisfying(entry -> assertThat(entry.remainingSeconds()).isNull());
  }

  @Test
  @DisplayName("ADR-019: without a reader (Redis off) the time left is unknown")
  void noReaderLeavesTheTimeLeftUnknown() {
    timeToLive = null;
    cache = newCache();
    cache.putObject(IntentReadCache.intentKey("i1"), item());

    assertThat(cache.getObject(IntentReadCache.intentKey("i1")).orElseThrow().remainingSeconds())
        .isNull();
  }
}

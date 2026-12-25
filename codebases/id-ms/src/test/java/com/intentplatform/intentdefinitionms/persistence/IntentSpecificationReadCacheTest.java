package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.core.JsonGenerationException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.config.ReadCacheConfiguration;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class IntentSpecificationReadCacheTest {

  private final ObjectMapper objectMapper = new ObjectMapper();

  private ListAppender<ILoggingEvent> logAppender;

  @AfterEach
  void clearSecurityContext() {
    SecurityContextHolder.clearContext();
  }

  @AfterEach
  void detachLogAppender() {
    if (logAppender != null) {
      cacheLogger().detachAppender(logAppender);
      logAppender = null;
    }
  }

  @Test
  void noCacheBypassesAndRefreshesTheDeterministicGetCacheEntry() {
    // §3.12 Lookup: no-cache reads the source of truth and refreshes the entry; the key is the
    // request only, so no caller is set here.
    IntentSpecificationReadCache cache = newCache();
    AtomicInteger reads = new AtomicInteger();

    IntentSpecificationReadCache.CachedObject initial =
        cache.loadObject("id|ispec-001||", false, () -> response(reads.incrementAndGet()));
    IntentSpecificationReadCache.CachedObject cacheHit =
        cache.loadObject("id|ispec-001||", false, () -> response(reads.incrementAndGet()));
    IntentSpecificationReadCache.CachedObject refreshed =
        cache.loadObject("id|ispec-001||", true, () -> response(reads.incrementAndGet()));
    IntentSpecificationReadCache.CachedObject refreshedHit =
        cache.loadObject("id|ispec-001||", false, () -> response(reads.incrementAndGet()));

    assertThat(initial.body().path("name").asText()).isEqualTo("version-1");
    assertThat(cacheHit.body().path("name").asText()).isEqualTo("version-1");
    assertThat(refreshed.body().path("name").asText()).isEqualTo("version-2");
    assertThat(refreshedHit.body().path("name").asText()).isEqualTo("version-2");
    assertThat(reads).hasValue(2);
  }

  @Test
  void readSucceedsFromRepositorySourceWhenCacheBackendThrowsOnGet() {
    // Human decision (2026-08-21): a Redis-only outage must fail open to Postgres and stay
    // transparent to callers, per ADR-001. RedisConnectionFailureException is a DataAccessException
    // subtype Spring Data Redis throws when the cache backend is unreachable.
    IntentSpecificationReadCache cache = newCacheWithFailingBackend(true, false);

    IntentSpecificationReadCache.CachedObject result =
        cache.loadObject("id|ispec-fails-open||", false, () -> response(1));

    assertThat(result.body().path("name").asText()).isEqualTo("version-1");
  }

  @Test
  void cacheBackendFailureDoesNotSurfaceAsADataAccessExceptionToTheCaller() {
    // If a cache-backend failure propagated out of loadObject, it would reach
    // GlobalExceptionHandler's DataAccessException handler, which maps to 503 /
    // ID_MS_DATABASE_UNAVAILABLE -- the same contract used for a genuine Postgres outage. A
    // Redis-only outage must not be reported as a database outage.
    IntentSpecificationReadCache cache = newCacheWithFailingBackend(true, false);

    assertThatCode(() -> cache.loadObject("id|ispec-fails-open||", false, () -> response(1)))
        .doesNotThrowAnyException();
  }

  @Test
  void writeSideCacheBackendFailureStillLetsTheReadSucceed() {
    IntentSpecificationReadCache cache = newCacheWithFailingBackend(false, true);

    IntentSpecificationReadCache.CachedObject result =
        cache.loadObject("id|ispec-write-fails||", false, () -> response(1));

    assertThat(result.body().path("name").asText()).isEqualTo("version-1");
  }

  @Test
  void readSucceedsFromRepositorySourceWhenCacheBackendThrowsOnGetForList() {
    // CR-004: this is a coverage gap only. Production loadList already fails open the same way
    // loadObject does, so this test is expected to pass on arrival rather than drive a fix -- it
    // closes the untested list-path branch so a future regression there would fail loudly.
    CacheWithMetrics harness = newCacheWithFailingBackendAndMetrics(true, false);

    IntentSpecificationReadCache.CachedList result =
        harness.cache().loadList("id|ispec-list-fails-open||", false, () -> listResponse(1));

    assertThat(result.body().get(0).path("name").asText()).isEqualTo("version-1");
    assertThat(harness.registry().get("id_ms_cache_read_failure_count").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void cacheBackendFailureDoesNotSurfaceAsADataAccessExceptionToTheCallerForList() {
    // List-path analogue of cacheBackendFailureDoesNotSurfaceAsADataAccessExceptionToTheCaller:
    // a Redis-only outage on the list cache must not surface as a 503 through
    // GlobalExceptionHandler's DataAccessException mapping.
    IntentSpecificationReadCache cache = newCacheWithFailingBackend(true, false);

    assertThatCode(() -> cache.loadList("id|ispec-list-fails-open||", false, () -> listResponse(1)))
        .doesNotThrowAnyException();
  }

  @Test
  void cacheReadFailureMetricIsRecordedWhenCacheBackendThrowsOnGetForSingleResource() {
    CacheWithMetrics harness = newCacheWithFailingBackendAndMetrics(true, false);

    harness.cache().loadObject("id|ispec-fails-open||", false, () -> response(1));

    assertThat(harness.registry().get("id_ms_cache_read_failure_count").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void loadObjectFailsOpenWithCacheReadFailureMetricWhenCacheGetThrowsSerializationException() {
    // SerializationException is Spring Data Redis's error for a stored value that no longer
    // deserializes cleanly -- e.g. after a rolling deploy changes a class shape, or outright
    // Redis data corruption. It extends NestedRuntimeException, a sibling of DataAccessException
    // rather than a subtype of it, so it is a genuine cache-backend read failure under spec
    // section 3.12 and must fail open exactly like RedisConnectionFailureException does.
    SerializationException failure =
        new SerializationException(
            "Cannot deserialize cached value",
            new ClassNotFoundException("com.intentplatform.intentdefinitionms.old.LegacyPayload"));
    CacheWithMetrics harness = newCacheWithFailingBackendAndMetrics(failure, false);

    IntentSpecificationReadCache.CachedObject result =
        harness.cache().loadObject("id|ispec-serialization-fails-open||", false, () -> response(1));

    assertThat(result.body().path("name").asText()).isEqualTo("version-1");
    assertThat(harness.registry().get("id_ms_cache_read_failure_count").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void loadListFailsOpenWithCacheReadFailureMetricWhenCacheGetThrowsSerializationException() {
    // List-path analogue of
    // loadObjectFailsOpenWithCacheReadFailureMetricWhenCacheGetThrowsSerializationException --
    // the production code repeats the same cache.get(...) call and catch clause in loadList.
    SerializationException failure =
        new SerializationException(
            "Cannot deserialize cached value",
            new ClassNotFoundException("com.intentplatform.intentdefinitionms.old.LegacyPayload"));
    CacheWithMetrics harness = newCacheWithFailingBackendAndMetrics(failure, false);

    IntentSpecificationReadCache.CachedList result =
        harness
            .cache()
            .loadList("id|ispec-list-serialization-fails-open||", false, () -> listResponse(1));

    assertThat(result.body().get(0).path("name").asText()).isEqualTo("version-1");
    assertThat(harness.registry().get("id_ms_cache_read_failure_count").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void loadObjectPropagatesANonCacheBackendRuntimeExceptionFromCacheGet() {
    // CR-003: a codec/programming defect (modelled here as a NullPointerException, distinct
    // from the DataAccessException family Spring Data Redis throws for a genuine backend
    // outage) is not a "cache backend unavailable" condition under spec section 3.12 and must
    // not be converted into a silent source-of-truth fallback.
    Cache cache = mock(Cache.class);
    when(cache.get(any())).thenThrow(new NullPointerException("codec defect"));
    CacheManager cacheManager = mock(CacheManager.class);
    when(cacheManager.getCache(any())).thenReturn(cache);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    IdMsMetricsService metrics =
        new IdMsMetricsService(registry, mock(WebhookDeliveryOutboxRepository.class));
    IntentSpecificationReadCache readCache =
        new IntentSpecificationReadCache(cacheManager, objectMapper, metrics);
    AtomicInteger sourceCalls = new AtomicInteger();

    assertThatThrownBy(
            () ->
                readCache.loadObject(
                    "id|ispec-defect||", false, () -> response(sourceCalls.incrementAndGet())))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("codec defect");
    assertThat(sourceCalls).hasValue(0);
    assertThat(registry.get("id_ms_cache_read_failure_count").counter().count()).isZero();
  }

  @Test
  void loadListPropagatesANonCacheBackendRuntimeExceptionFromCacheGet() {
    // List-path analogue of loadObjectPropagatesANonCacheBackendRuntimeExceptionFromCacheGet --
    // the production code repeats the same catch (RuntimeException) block in loadList.
    Cache cache = mock(Cache.class);
    when(cache.get(any())).thenThrow(new NullPointerException("codec defect"));
    CacheManager cacheManager = mock(CacheManager.class);
    when(cacheManager.getCache(any())).thenReturn(cache);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    IdMsMetricsService metrics =
        new IdMsMetricsService(registry, mock(WebhookDeliveryOutboxRepository.class));
    IntentSpecificationReadCache readCache =
        new IntentSpecificationReadCache(cacheManager, objectMapper, metrics);
    AtomicInteger sourceCalls = new AtomicInteger();

    assertThatThrownBy(
            () ->
                readCache.loadList(
                    "id|ispec-list-defect||",
                    false,
                    () -> listResponse(sourceCalls.incrementAndGet())))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("codec defect");
    assertThat(sourceCalls).hasValue(0);
    assertThat(registry.get("id_ms_cache_read_failure_count").counter().count()).isZero();
  }

  @Test
  void loadObjectDoesNotPropagateWhenEvictingACorruptEntryFailsOnABackendOutage() {
    // B2: the catch (Exception) block for an unparseable cached payload evicts the corrupt entry
    // via the raw, unguarded cache.evict(...) call instead of the already-existing
    // evictCorruptEntry(...) helper every other eviction path in this class routes through. If the
    // cache backend itself fails on that evict (e.g. Redis becomes unreachable between the corrupt
    // get and this evict), the raw call lets that exception propagate straight out of loadObject,
    // breaking spec section 3.12's fail-open guarantee for what is otherwise a plain GET request.
    Cache cache = mock(Cache.class);
    Cache.ValueWrapper corruptEntry = mock(Cache.ValueWrapper.class);
    when(corruptEntry.get()).thenReturn("not-valid-json{");
    when(cache.get(any())).thenReturn(corruptEntry);
    doThrow(new RedisConnectionFailureException("Redis unreachable")).when(cache).evict(any());
    CacheManager cacheManager = mock(CacheManager.class);
    when(cacheManager.getCache(any())).thenReturn(cache);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    IdMsMetricsService metrics =
        new IdMsMetricsService(registry, mock(WebhookDeliveryOutboxRepository.class));
    IntentSpecificationReadCache readCache =
        new IntentSpecificationReadCache(cacheManager, objectMapper, metrics);
    AtomicInteger sourceCalls = new AtomicInteger();

    IntentSpecificationReadCache.CachedObject result =
        readCache.loadObject(
            "id|ispec-corrupt-evict-fails||", false, () -> response(sourceCalls.incrementAndGet()));

    assertThat(sourceCalls).hasValue(1);
    assertThat(result.body().path("name").asText()).isEqualTo("version-1");
  }

  @Test
  void loadListDoesNotPropagateWhenEvictingACorruptEntryFailsOnABackendOutage() {
    // List-path analogue of
    // loadObjectDoesNotPropagateWhenEvictingACorruptEntryFailsOnABackendOutage -- loadList repeats
    // the same unguarded cache.evict(...) call in its own catch (Exception) block.
    Cache cache = mock(Cache.class);
    Cache.ValueWrapper corruptEntry = mock(Cache.ValueWrapper.class);
    when(corruptEntry.get()).thenReturn("not-valid-json{");
    when(cache.get(any())).thenReturn(corruptEntry);
    doThrow(new RedisConnectionFailureException("Redis unreachable")).when(cache).evict(any());
    CacheManager cacheManager = mock(CacheManager.class);
    when(cacheManager.getCache(any())).thenReturn(cache);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    IdMsMetricsService metrics =
        new IdMsMetricsService(registry, mock(WebhookDeliveryOutboxRepository.class));
    IntentSpecificationReadCache readCache =
        new IntentSpecificationReadCache(cacheManager, objectMapper, metrics);
    AtomicInteger sourceCalls = new AtomicInteger();

    IntentSpecificationReadCache.CachedList result =
        readCache.loadList(
            "id|ispec-list-corrupt-evict-fails||",
            false,
            () -> listResponse(sourceCalls.incrementAndGet()));

    assertThat(sourceCalls).hasValue(1);
    assertThat(result.body().get(0).path("name").asText()).isEqualTo("version-1");
  }

  @Test
  void putObjectCacheBackendWriteFailureRecordsMetricWithoutLogging() {
    // CR-001, write-catch half: a genuine cache-backend write failure narrows to
    // DataAccessException/SerializationException, the same family as the read path.
    // RedisConnectionFailureException is a DataAccessException subtype. Spec section 3.12's
    // write bullet is explicit that, unlike a cache-backend read failure, a cache-backend write
    // failure is metrics-only and is not logged.
    logAppender = attachLogCapture();
    CacheWithMetrics harness = newCacheWithFailingBackendAndMetrics(false, true);

    IntentSpecificationReadCache.CachedObject result =
        harness.cache().loadObject("id|ispec-write-fails||", false, () -> response(1));

    assertThat(result.body().path("name").asText()).isEqualTo("version-1");
    assertThat(harness.registry().get("id_ms_cache_write_failure_count").counter().count())
        .isEqualTo(1.0);
    assertThat(logAppender.list).isEmpty();
  }

  @Test
  void putListCacheBackendWriteFailureRecordsMetricWithoutLogging() {
    // List-path analogue of putObjectCacheBackendWriteFailureRecordsMetricWithoutLogging -- both
    // putObject and putList route through the same private put(...).
    logAppender = attachLogCapture();
    CacheWithMetrics harness = newCacheWithFailingBackendAndMetrics(false, true);

    IntentSpecificationReadCache.CachedList result =
        harness.cache().loadList("id|ispec-list-write-fails||", false, () -> listResponse(1));

    assertThat(result.body().get(0).path("name").asText()).isEqualTo("version-1");
    assertThat(harness.registry().get("id_ms_cache_write_failure_count").counter().count())
        .isEqualTo(1.0);
    assertThat(logAppender.list).isEmpty();
  }

  @Test
  void putObjectNonCacheDefectDuringWriteIsCaughtLoggedAndDoesNotIncrementWriteFailureMetric() {
    // Target behaviour for CR-001's write-catch narrowing: the reviewer's literal "propagate"
    // recommendation does not transfer from the read path to the write path. put(...) runs after
    // the response has already been compiled from the source of truth (see putObject/putList
    // call sites), so propagating a defect here would turn an already-successful response into a
    // 500 solely because of an unrelated cache-write defect -- a strictly worse outcome than the
    // read-path case, where nothing has been produced yet when the defect is thrown. Design brief
    // section 24.13's write-path rules ("ignore failed cache writes", "continue request when DB
    // and source-of-truth succeeds", "cache failure must not block ... when DB is available") are
    // not conditioned on the failure being a genuine cache-backend outage the way section 3.12's
    // read-path fail-open is, and the source-of-truth fallback governs providing a fresh
    // read-path response, not this already-succeeded write-after-response case. So the defect is
    // caught -- not propagated -- but logged loudly (ERROR, with cause) for diagnosability per
    // guardrails section 8, and it deliberately does NOT share id_ms_cache_write_failure_count
    // with genuine backend failures: conflating the two under one counter is exactly the
    // indistinguishability CR-001 objected to. The cache is guarded by the id-ms-redis-cache
    // circuit breaker (id_ms_specification.md section 3.12); this test builds the cache through
    // the standalone constructor, whose unconfigured default breaker exercises the fail-open
    // handling without ever opening it.
    Cache cache = mock(Cache.class);
    when(cache.get(any())).thenReturn(null);
    doThrow(new NullPointerException("codec defect")).when(cache).put(any(), any());
    CacheManager cacheManager = mock(CacheManager.class);
    when(cacheManager.getCache(any())).thenReturn(cache);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    IdMsMetricsService metrics =
        new IdMsMetricsService(registry, mock(WebhookDeliveryOutboxRepository.class));
    IntentSpecificationReadCache readCache =
        new IntentSpecificationReadCache(cacheManager, objectMapper, metrics);
    logAppender = attachLogCapture();

    IntentSpecificationReadCache.CachedObject result =
        readCache.loadObject("id|ispec-write-defect||", false, () -> response(1));

    assertThat(result.body().path("name").asText()).isEqualTo("version-1");
    assertThat(registry.get("id_ms_cache_write_failure_count").counter().count()).isZero();
    assertThat(logAppender.list).hasSize(1);
    ILoggingEvent event = logAppender.list.get(0);
    assertThat(event.getLevel()).isEqualTo(Level.ERROR);
    assertThat(event.getFormattedMessage())
        .contains("cache=" + ReadCacheConfiguration.SINGLE_RESOURCE_CACHE)
        .contains("errorType=NullPointerException")
        .contains("errorMessage=codec defect");
    assertThat(event.getThrowableProxy().getClassName())
        .isEqualTo(NullPointerException.class.getName());
  }

  @Test
  void putListNonCacheDefectDuringWriteIsCaughtLoggedAndDoesNotIncrementWriteFailureMetric() {
    // List-path analogue of
    // putObjectNonCacheDefectDuringWriteIsCaughtLoggedAndDoesNotIncrementWriteFailureMetric.
    Cache cache = mock(Cache.class);
    when(cache.get(any())).thenReturn(null);
    doThrow(new NullPointerException("codec defect")).when(cache).put(any(), any());
    CacheManager cacheManager = mock(CacheManager.class);
    when(cacheManager.getCache(any())).thenReturn(cache);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    IdMsMetricsService metrics =
        new IdMsMetricsService(registry, mock(WebhookDeliveryOutboxRepository.class));
    IntentSpecificationReadCache readCache =
        new IntentSpecificationReadCache(cacheManager, objectMapper, metrics);
    logAppender = attachLogCapture();

    IntentSpecificationReadCache.CachedList result =
        readCache.loadList("id|ispec-list-write-defect||", false, () -> listResponse(1));

    assertThat(result.body().get(0).path("name").asText()).isEqualTo("version-1");
    assertThat(registry.get("id_ms_cache_write_failure_count").counter().count()).isZero();
    assertThat(logAppender.list).hasSize(1);
    ILoggingEvent event = logAppender.list.get(0);
    assertThat(event.getLevel()).isEqualTo(Level.ERROR);
    assertThat(event.getFormattedMessage())
        .contains("cache=" + ReadCacheConfiguration.LIST_CACHE)
        .contains("errorType=NullPointerException")
        .contains("errorMessage=codec defect");
    assertThat(event.getThrowableProxy().getClassName())
        .isEqualTo(NullPointerException.class.getName());
  }

  @Test
  void
      putObjectJsonSerializationDefectDuringWriteIsCaughtLoggedAndDoesNotIncrementWriteFailureMetric()
          throws JsonProcessingException {
    // objectMapper.writeValueAsString(...) throws the checked JsonProcessingException. The
    // ObjectNode written here is built by this class itself (see putObject/putList), so a
    // failure serialising it is a codec defect, not an environmental cache condition -- it
    // belongs in the same caught-and-logged bucket as the unchecked defect case above, even
    // though it must be named explicitly in the catch clause because it is checked.
    Cache cache = mock(Cache.class);
    when(cache.get(any())).thenReturn(null);
    CacheManager cacheManager = mock(CacheManager.class);
    when(cacheManager.getCache(any())).thenReturn(cache);
    ObjectMapper failingMapper = spy(new ObjectMapper());
    JsonGenerationException codecDefect = new JsonGenerationException("codec defect");
    when(failingMapper.writeValueAsString(any())).thenThrow(codecDefect);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    IdMsMetricsService metrics =
        new IdMsMetricsService(registry, mock(WebhookDeliveryOutboxRepository.class));
    IntentSpecificationReadCache readCache =
        new IntentSpecificationReadCache(cacheManager, failingMapper, metrics);
    logAppender = attachLogCapture();

    IntentSpecificationReadCache.CachedObject result =
        readCache.loadObject("id|ispec-write-json-defect||", false, () -> response(1));

    assertThat(result.body().path("name").asText()).isEqualTo("version-1");
    assertThat(registry.get("id_ms_cache_write_failure_count").counter().count()).isZero();
    assertThat(logAppender.list).hasSize(1);
    ILoggingEvent event = logAppender.list.get(0);
    assertThat(event.getLevel()).isEqualTo(Level.ERROR);
    assertThat(event.getFormattedMessage())
        .contains("errorType=JsonGenerationException")
        .contains("errorMessage=codec defect");
    assertThat(event.getThrowableProxy().getClassName())
        .isEqualTo(JsonGenerationException.class.getName());
  }

  @Test
  void recoveryClearWithBackendFailureOnSingleResourceCacheStillClearsListCache() {
    // §3.12 Failure (recovery clear): a backend failure on the first clear() must not prevent the
    // second clear() from being attempted, or the list cache is left stale with no attempt at
    // cleanup. The recovery clear (breaker HALF_OPEN to CLOSED) is now the only clear.
    Cache singleResourceCache = mock(Cache.class);
    Cache listCache = mock(Cache.class);
    doThrow(new RedisConnectionFailureException("Redis unreachable"))
        .when(singleResourceCache)
        .clear();
    TwoCacheHarness harness = newTwoCacheHarness(singleResourceCache, listCache);

    assertThatCode(() -> harness.recover()).doesNotThrowAnyException();

    verify(listCache).clear();
    assertThat(harness.registry().get("id_ms_cache_invalidation_failure_count").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void recoveryClearWithBackendFailureOnListCacheRecordsMetricAndDoesNotPropagate() {
    // §3.12 Failure (recovery clear), symmetric to the single-resource case above: the list
    // cache's clear() fails while the single-resource cache's clear() succeeds.
    Cache singleResourceCache = mock(Cache.class);
    Cache listCache = mock(Cache.class);
    doThrow(new RedisConnectionFailureException("Redis unreachable")).when(listCache).clear();
    TwoCacheHarness harness = newTwoCacheHarness(singleResourceCache, listCache);

    assertThatCode(() -> harness.recover()).doesNotThrowAnyException();

    verify(singleResourceCache).clear();
    assertThat(harness.registry().get("id_ms_cache_invalidation_failure_count").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void recoveryClearBackendFailureIsNotLogged() {
    // §3.12 Failure: a cache-backend failure of the recovery clear is metric-only, not logged.
    Cache singleResourceCache = mock(Cache.class);
    Cache listCache = mock(Cache.class);
    doThrow(new RedisConnectionFailureException("Redis unreachable"))
        .when(singleResourceCache)
        .clear();
    TwoCacheHarness harness = newTwoCacheHarness(singleResourceCache, listCache);
    logAppender = attachLogCapture();

    harness.recover();

    assertThat(logAppender.list).isEmpty();
  }

  @Test
  void recoveryClearNonBackendDefectIsLoggedAndNotCountedInFailureMetric() {
    // A plain RuntimeException (not DataAccessException/SerializationException) is a local
    // codec/programming defect, not a genuine cache-backend outage -- it must be logged at ERROR
    // but must not pollute the clean id_ms_cache_invalidation_failure_count backend-health metric.
    Cache singleResourceCache = mock(Cache.class);
    Cache listCache = mock(Cache.class);
    doThrow(new IllegalStateException("codec defect")).when(singleResourceCache).clear();
    TwoCacheHarness harness = newTwoCacheHarness(singleResourceCache, listCache);
    logAppender = attachLogCapture();

    assertThatCode(() -> harness.recover()).doesNotThrowAnyException();

    assertThat(logAppender.list).hasSize(1);
    assertThat(logAppender.list.get(0).getLevel()).isEqualTo(Level.ERROR);
    assertThat(harness.registry().get("id_ms_cache_invalidation_failure_count").counter().count())
        .isZero();
  }

  @Test
  void singleItemKeyHoldsNoCallerAndTwoCallersShareOneEntry() {
    // §3.12 Key and lookup: the key is the request only, with no caller and no roles (ID-AC-009).
    ConcurrentMapCacheManager cacheManager =
        new ConcurrentMapCacheManager("id-ms-single-resource", "id-ms-list");
    IntentSpecificationReadCache cache = newCache(cacheManager);
    AtomicInteger reads = new AtomicInteger();

    authenticate("alice", "ROLE_DEVOPS");
    IntentSpecificationReadCache.CachedObject first =
        cache.loadObject("id|ispec-001||", false, () -> response(reads.incrementAndGet()));
    authenticate("bob", "ROLE_BUSOPS");
    IntentSpecificationReadCache.CachedObject second =
        cache.loadObject("id|ispec-001||", false, () -> response(reads.incrementAndGet()));

    assertThat(reads).as("the second caller is served the first caller's entry").hasValue(1);
    assertThat(second.body()).isEqualTo(first.body());
    assertThat(keysOf(cacheManager, ReadCacheConfiguration.SINGLE_RESOURCE_CACHE))
        .as("one entry, keyed by the request alone")
        .hasSize(1)
        .allSatisfy(
            key ->
                assertThat(key).contains("id|ispec-001||").doesNotContain("alice", "bob", "ROLE_"));
  }

  @Test
  void listKeyHoldsNoCallerAndTwoCallersShareOneEntry() {
    // §3.12 Key and lookup: the list key is also the request only (ID-AC-009).
    ConcurrentMapCacheManager cacheManager =
        new ConcurrentMapCacheManager("id-ms-single-resource", "id-ms-list");
    IntentSpecificationReadCache cache = newCache(cacheManager);
    AtomicInteger reads = new AtomicInteger();

    authenticate("alice", "ROLE_DEVOPS");
    IntentSpecificationReadCache.CachedList first =
        cache.loadList("list|0|20|", false, () -> listResponse(reads.incrementAndGet()));
    authenticate("bob", "ROLE_BUSOPS");
    IntentSpecificationReadCache.CachedList second =
        cache.loadList("list|0|20|", false, () -> listResponse(reads.incrementAndGet()));

    assertThat(reads).as("the second caller is served the first caller's entry").hasValue(1);
    assertThat(second.body()).isEqualTo(first.body());
    assertThat(keysOf(cacheManager, ReadCacheConfiguration.LIST_CACHE))
        .as("one entry, keyed by the request alone")
        .hasSize(1)
        .allSatisfy(
            key -> assertThat(key).contains("list|0|20|").doesNotContain("alice", "bob", "ROLE_"));
  }

  @Test
  void theReadCacheHasNoWriteSideClearAndNoScheduler() {
    // §3.12 Refresh: a write does no cache work, so the class has no clear-on-write method and no
    // scheduler for a delayed second clear.
    assertThat(IntentSpecificationReadCache.class.getDeclaredMethods())
        .extracting(java.lang.reflect.Method::getName)
        .doesNotContain("invalidateAll", "scheduleDelayedReinvalidation");
    assertThat(IntentSpecificationReadCache.class.getConstructors())
        .allSatisfy(
            constructor ->
                assertThat(constructor.getParameterTypes())
                    .doesNotContain(org.springframework.scheduling.TaskScheduler.class));
  }

  private void authenticate(String name, String authority) {
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken(name, "ignored", authority));
  }

  @SuppressWarnings("unchecked")
  private static java.util.List<String> keysOf(ConcurrentMapCacheManager manager, String name) {
    return ((ConcurrentMapCache) manager.getCache(name))
        .getNativeCache().keySet().stream().map(Object::toString).toList();
  }

  private IntentSpecificationReadCache newCache(ConcurrentMapCacheManager cacheManager) {
    IdMsMetricsService metrics =
        new IdMsMetricsService(
            new SimpleMeterRegistry(), mock(WebhookDeliveryOutboxRepository.class));
    return new IntentSpecificationReadCache(cacheManager, objectMapper, metrics);
  }

  private TwoCacheHarness newTwoCacheHarness(Cache singleResourceCache, Cache listCache) {
    CacheManager cacheManager = mock(CacheManager.class);
    when(cacheManager.getCache(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE))
        .thenReturn(singleResourceCache);
    when(cacheManager.getCache(ReadCacheConfiguration.LIST_CACHE)).thenReturn(listCache);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    IdMsMetricsService metrics =
        new IdMsMetricsService(registry, mock(WebhookDeliveryOutboxRepository.class));
    CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
    return new TwoCacheHarness(
        new IntentSpecificationReadCache(cacheManager, objectMapper, metrics, breakers),
        registry,
        breakers);
  }

  private record TwoCacheHarness(
      IntentSpecificationReadCache cache,
      SimpleMeterRegistry registry,
      CircuitBreakerRegistry breakers) {

    /** Drives the breaker through an outage and recovery: CLOSED, OPEN, HALF_OPEN, CLOSED. */
    void recover() {
      CircuitBreaker breaker =
          breakers.circuitBreaker(IntentSpecificationReadCache.CACHE_BREAKER_NAME);
      breaker.transitionToOpenState();
      breaker.transitionToHalfOpenState();
      breaker.transitionToClosedState();
    }
  }

  private ListAppender<ILoggingEvent> attachLogCapture() {
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    cacheLogger().addAppender(appender);
    return appender;
  }

  private Logger cacheLogger() {
    return (Logger) LoggerFactory.getLogger(IntentSpecificationReadCache.class);
  }

  private IntentSpecificationReadCache newCacheWithFailingBackend(
      boolean failOnGet, boolean failOnPut) {
    return newCacheWithFailingBackendAndMetrics(failOnGet, failOnPut).cache();
  }

  private CacheWithMetrics newCacheWithFailingBackendAndMetrics(
      boolean failOnGet, boolean failOnPut) {
    return newCacheWithFailingBackendAndMetrics(
        failOnGet ? new RedisConnectionFailureException("Redis unreachable") : null, failOnPut);
  }

  private CacheWithMetrics newCacheWithFailingBackendAndMetrics(
      RuntimeException getFailure, boolean failOnPut) {
    Cache cache = mock(Cache.class);
    if (getFailure != null) {
      when(cache.get(any())).thenThrow(getFailure);
    } else {
      when(cache.get(any())).thenReturn(null);
    }
    if (failOnPut) {
      doThrow(new RedisConnectionFailureException("Redis unreachable"))
          .when(cache)
          .put(any(), any());
    }
    CacheManager cacheManager = mock(CacheManager.class);
    when(cacheManager.getCache(any())).thenReturn(cache);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    IdMsMetricsService metrics =
        new IdMsMetricsService(registry, mock(WebhookDeliveryOutboxRepository.class));
    return new CacheWithMetrics(
        new IntentSpecificationReadCache(cacheManager, objectMapper, metrics), registry);
  }

  private IntentSpecificationReadCache newCache() {
    ConcurrentMapCacheManager cacheManager =
        new ConcurrentMapCacheManager("id-ms-single-resource", "id-ms-list");
    IdMsMetricsService metrics =
        new IdMsMetricsService(
            new SimpleMeterRegistry(), mock(WebhookDeliveryOutboxRepository.class));
    return new IntentSpecificationReadCache(cacheManager, objectMapper, metrics);
  }

  private IntentSpecificationReadCache.CachedObject response(int version) {
    ObjectNode body = objectMapper.createObjectNode().put("name", "version-" + version);
    return new IntentSpecificationReadCache.CachedObject(body, "etag-" + version);
  }

  private IntentSpecificationReadCache.CachedList listResponse(int version) {
    ArrayNode body =
        objectMapper
            .createArrayNode()
            .add(objectMapper.createObjectNode().put("name", "version-" + version));
    return new IntentSpecificationReadCache.CachedList(body, 1L, "etag-" + version);
  }

  private record CacheWithMetrics(
      IntentSpecificationReadCache cache, SimpleMeterRegistry registry) {}
}

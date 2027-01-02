package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

import com.intentplatform.intentdefinitionms.functional.support.FakeRedisServer;
import com.intentplatform.intentdefinitionms.functional.support.RedisCacheBreakerFunctionalTestBase;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.assertj.core.api.SoftAssertions;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * ID-AC-022: a {@code SerializationException} raised by a cache WRITE-BACK ({@code put}) or by an
 * INVALIDATION ({@code clear}) is a local defect, not a cache-backend failure. On the {@code
 * id-ms-redis-cache} breaker it is neither a failed call nor a successful one (the {@code
 * ignoreExceptions} rule in {@code application.yml}); the service keeps its existing handling: the
 * write-failure metric for a write-back and the invalidation-failure metric for the recovery clear,
 * no log for either, and a normal response.
 *
 * <p>The exception is injected by decorating the real {@link CacheManager}'s caches so that {@code
 * put} or {@code clear} throws it; everything else, including the breaker wiring in {@code
 * IntentSpecificationReadCache} and the real Redis behind the decorated caches, is untouched.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "intent.external.redis.enabled=true",
      "intent.external.redis.host=127.0.0.1",
      "intent.external.redis.namespace=intent",
      "intent.external.redis.connect-timeout=500ms",
      "intent.external.redis.command-timeout=200ms",
      "resilience4j.circuitbreaker.instances.id-ms-redis-cache.waitDurationInOpenState=1s"
    })
class RedisCacheBreakerSerializationWriteFunctionalTest
    extends RedisCacheBreakerFunctionalTestBase {

  /** More than the governed 20-call window, so a misclassification would have to open it. */
  private static final int DEFECTIVE_WRITE_BACKS = 30;

  /** One clear of each of the two caches when the breaker closes. */
  private static final int RECOVERY_CLEARS = 2;

  private static final FakeRedisServer REDIS = FakeRedisServer.start();

  private static final AtomicBoolean FAIL_PUT = new AtomicBoolean();
  private static final AtomicBoolean FAIL_CLEAR = new AtomicBoolean();
  private static final AtomicInteger PUTS_FAILED = new AtomicInteger();
  private static final AtomicInteger CLEARS_FAILED = new AtomicInteger();

  @DynamicPropertySource
  static void redisPort(DynamicPropertyRegistry registry) {
    registry.add("intent.external.redis.port", REDIS::port);
  }

  @AfterAll
  static void stopRedis() {
    REDIS.close();
  }

  @Override
  protected FakeRedisServer redis() {
    return REDIS;
  }

  @MockitoSpyBean private CacheManager cacheManager;

  @BeforeEach
  void decorateTheCaches() {
    FAIL_PUT.set(false);
    FAIL_CLEAR.set(false);
    PUTS_FAILED.set(0);
    CLEARS_FAILED.set(0);
    doAnswer(
            invocation -> {
              Cache real = (Cache) invocation.callRealMethod();
              return real == null ? null : new FaultInjectingCache(real);
            })
        .when(cacheManager)
        .getCache(anyString());
  }

  @AfterEach
  void stopInjecting() {
    FAIL_PUT.set(false);
    FAIL_CLEAR.set(false);
  }

  @Test
  @DisplayName(
      "ID-AC-022: a SerializationException on write-back is neither a failure nor a success for the"
          + " breaker")
  void serialisationDefectsOnWriteBackDoNotCountTowardOpeningTheBreaker() {
    ActivatedSpecification specification = createActiveSpecification(uniqueSpecKey("cb-put"));
    // Activation refreshed the entries (ADR-019 rule 2); empty the cache so every read below is
    // the miss whose write-back is defective.
    redis().reset();
    CircuitBreaker breaker = requireRedisBreaker();
    breaker.reset();
    redis().resetCommandHistory();
    CacheMetrics before = cacheMetrics();
    BreakerCalls callsBefore = breakerCalls();
    int logMark = logMark();
    FAIL_PUT.set(true);

    // Every request is a cache miss (nothing can be written), then a defective write-back.
    for (int request = 0; request < DEFECTIVE_WRITE_BACKS; request++) {
      ResponseEntity<String> response = getSpecification(specification.specId(), false);
      assertThat(response.getStatusCode().value())
          .as("request %d: compiled from the database", request)
          .isEqualTo(200);
    }

    CacheMetrics delta = cacheMetrics().minus(before);
    BreakerCalls calls = breakerCalls().minus(callsBefore);
    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(PUTS_FAILED.get())
              .as("write-backs that threw a SerializationException")
              .isEqualTo(DEFECTIVE_WRITE_BACKS);
          softly
              .assertThat(breaker.getState())
              .as("a serialisation defect must not open %s", BREAKER_NAME)
              .isEqualTo(CircuitBreaker.State.CLOSED);
          softly
              .assertThat(breaker.getMetrics().getNumberOfFailedCalls())
              .as("failed calls in the breaker's window")
              .isZero();
          softly.assertThat(calls.failed()).as("Micrometer kind=failed").isZero();
          softly
              .assertThat(calls.ignored())
              .as("Micrometer kind=ignored: every failed write-back was classified as ignored")
              .isEqualTo(DEFECTIVE_WRITE_BACKS);
          softly
              .assertThat(calls.successful())
              .as("Micrometer kind=successful: only the lookups, not the failed write-backs")
              .isEqualTo(redis().commandCount("GET"))
              .isEqualTo(DEFECTIVE_WRITE_BACKS);
          softly
              .assertThat(delta.writeFailure())
              .as("id_ms_cache_write_failure_count: one per failed write-back, as before")
              .isEqualTo(DEFECTIVE_WRITE_BACKS);
          softly.assertThat(delta.readFailure()).as("read failures").isZero();
          softly.assertThat(delta.invalidationFailure()).as("invalidation failures").isZero();
          softly
              .assertThat(cacheWarningsSince(logMark))
              .as("a failed write-back is metric-only, not logged")
              .isEmpty();
        });
  }

  @Test
  @DisplayName(
      "ID-AC-022 (§3.12 Failure, recovery clear): a SerializationException on the recovery clear is"
          + " neither a failure nor a success for the breaker")
  void serialisationDefectsOnTheRecoveryClearDoNotCountTowardOpeningTheBreaker() {
    ActivatedSpecification specification = createActiveSpecification(uniqueSpecKey("cb-clear"));
    CircuitBreaker breaker = requireRedisBreaker();
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, specification.specId());
    assertThat(breaker.getState())
        .as("outage opened the breaker")
        .isEqualTo(CircuitBreaker.State.OPEN);
    redis().setMode(FakeRedisServer.Mode.HEALTHY);
    // Wait out the 1s open state so the next reads are half-open probes.
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .pollDelay(Duration.ofMillis(1400))
        .until(() -> true);
    CacheMetrics before = cacheMetrics();
    BreakerCalls callsBefore = breakerCalls();
    int logMark = logMark();
    FAIL_CLEAR.set(true);

    for (int probe = 0; probe < 8 && breaker.getState() != CircuitBreaker.State.CLOSED; probe++) {
      assertThat(getSpecification(specification.specId(), false).getStatusCode().value())
          .as("probe %d: the defect must not reach the caller", probe)
          .isEqualTo(200);
    }
    Awaitility.await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () ->
                assertThat(CLEARS_FAILED.get())
                    .as("recovery clears (single-resource and list) that threw")
                    .isEqualTo(RECOVERY_CLEARS));

    CacheMetrics delta = cacheMetrics().minus(before);
    BreakerCalls calls = breakerCalls().minus(callsBefore);
    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(breaker.getState())
              .as("the breaker closed and a serialisation defect must not re-open it")
              .isEqualTo(CircuitBreaker.State.CLOSED);
          softly.assertThat(calls.failed()).as("Micrometer kind=failed").isZero();
          softly
              .assertThat(calls.ignored())
              .as("Micrometer kind=ignored: every failed clear was classified as ignored")
              .isEqualTo(RECOVERY_CLEARS);
          softly
              .assertThat(delta.invalidationFailure())
              .as("id_ms_cache_invalidation_failure_count: one per failed clear, as before")
              .isEqualTo(RECOVERY_CLEARS);
          softly
              .assertThat(cacheWarningsSince(logMark))
              .as("a failed recovery clear is metric-only, not logged")
              .isEmpty();
        });
  }

  // ---- helpers --------------------------------------------------------------------------------

  private record BreakerCalls(double successful, double failed, double ignored) {
    BreakerCalls minus(BreakerCalls earlier) {
      return new BreakerCalls(
          successful - earlier.successful, failed - earlier.failed, ignored - earlier.ignored);
    }
  }

  private BreakerCalls breakerCalls() {
    return new BreakerCalls(callCount("successful"), callCount("failed"), callCount("ignored"));
  }

  private double callCount(String kind) {
    return meterRegistry
        .find("resilience4j.circuitbreaker.calls")
        .tag("name", BREAKER_NAME)
        .tag("kind", kind)
        .timers()
        .stream()
        .mapToDouble(timer -> timer.count())
        .sum();
  }

  /** Delegates to the real cache, except that put and clear can be made to throw. */
  private static final class FaultInjectingCache implements Cache {

    private final Cache delegate;

    FaultInjectingCache(Cache delegate) {
      this.delegate = delegate;
    }

    @Override
    public String getName() {
      return delegate.getName();
    }

    @Override
    public Object getNativeCache() {
      return delegate.getNativeCache();
    }

    @Override
    public ValueWrapper get(Object key) {
      return delegate.get(key);
    }

    @Override
    public <T> T get(Object key, Class<T> type) {
      return delegate.get(key, type);
    }

    @Override
    public <T> T get(Object key, Callable<T> valueLoader) {
      return delegate.get(key, valueLoader);
    }

    @Override
    public void put(Object key, Object value) {
      if (FAIL_PUT.get()) {
        PUTS_FAILED.incrementAndGet();
        throw new SerializationException("injected codec defect on put");
      }
      delegate.put(key, value);
    }

    @Override
    public void evict(Object key) {
      delegate.evict(key);
    }

    @Override
    public void clear() {
      if (FAIL_CLEAR.get()) {
        CLEARS_FAILED.incrementAndGet();
        throw new SerializationException("injected codec defect on clear");
      }
      delegate.clear();
    }
  }
}

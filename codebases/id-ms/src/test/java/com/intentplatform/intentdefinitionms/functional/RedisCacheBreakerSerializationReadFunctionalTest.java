package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.functional.support.FakeRedisServer;
import com.intentplatform.intentdefinitionms.functional.support.RedisCacheBreakerFunctionalTestBase;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * ID-AC-022: a {@code SerializationException} raised while READING a cache entry (a codec defect:
 * the stored bytes cannot be deserialised) is a local defect, not a cache-backend failure. On the
 * {@code id-ms-redis-cache} breaker it is neither a failed call nor a successful one (the {@code
 * ignoreExceptions} rule in {@code application.yml}); the service keeps its existing handling: the
 * read-failure metric, one WARN, an attempt to evict the bad entry, and the response compiled from
 * the database.
 *
 * <p>The cache values are plain JSON text read by a string value serializer, so no stored bytes can
 * make the codec throw. The defect is therefore injected: the cache is decorated so that a read
 * goes to the real Redis (the GET is issued) and then raises the {@code SerializationException} a
 * codec defect would. The eviction that follows is the real one.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "intent.external.redis.enabled=true",
      "intent.external.redis.host=127.0.0.1",
      "intent.external.redis.namespace=intent",
      "intent.external.redis.connect-timeout=500ms",
      "intent.external.redis.command-timeout=200ms"
    })
class RedisCacheBreakerSerializationReadFunctionalTest extends RedisCacheBreakerFunctionalTestBase {

  /** More than the governed 20-call window, so a misclassification would have to open it. */
  private static final int CORRUPT_READS = 30;

  private static final FakeRedisServer REDIS = FakeRedisServer.start();

  /** While set, a cache read raises a {@code SerializationException} after the GET was issued. */
  private static final AtomicBoolean FAIL_GET = new AtomicBoolean();

  /** Armed by one test only: opens the breaker the moment an ignored error is recorded. */
  private static final AtomicBoolean OPEN_ON_IGNORED_ERROR = new AtomicBoolean();

  private static final AtomicBoolean LISTENER_REGISTERED = new AtomicBoolean();

  @DynamicPropertySource
  static void redisPort(DynamicPropertyRegistry registry) {
    registry.add("intent.external.redis.port", REDIS::port);
  }

  @MockitoSpyBean private CacheManager cacheManager;

  @BeforeEach
  void decorateTheCaches() {
    FAIL_GET.set(false);
    doAnswer(
            invocation -> {
              Cache real = (Cache) invocation.callRealMethod();
              return real == null ? null : new FailingReadCache(real);
            })
        .when(cacheManager)
        .getCache(anyString());
  }

  @AfterAll
  static void stopRedis() {
    REDIS.close();
  }

  @AfterEach
  void disarm() {
    FAIL_GET.set(false);
    OPEN_ON_IGNORED_ERROR.set(false);
  }

  @Override
  protected FakeRedisServer redis() {
    return REDIS;
  }

  private void openTheBreakerWhenAnErrorIsIgnored(CircuitBreaker breaker) {
    if (LISTENER_REGISTERED.compareAndSet(false, true)) {
      breaker
          .getEventPublisher()
          .onIgnoredError(
              event -> {
                if (OPEN_ON_IGNORED_ERROR.get()) {
                  breaker.transitionToOpenState();
                }
              });
    }
    OPEN_ON_IGNORED_ERROR.set(true);
  }

  @ParameterizedTest(name = "ID-AC-022: undeserialisable {0} entry")
  @ValueSource(strings = {"single-resource", "list"})
  @DisplayName(
      "ID-AC-022: a SerializationException on read is neither a failure nor a success for the"
          + " breaker")
  void undeserialisableEntriesDoNotCountTowardOpeningTheBreaker(String cache) {
    String cachePrefix =
        "single-resource".equals(cache) ? "id-ms-single-resource::" : "id-ms-list::";
    ActivatedSpecification specification = createActiveSpecification(uniqueSpecKey("cb-serial"));
    String cachedKey = cacheAnEntryFor(specification, cache, cachePrefix);
    CircuitBreaker breaker = requireRedisBreaker();
    breaker.reset();
    redis().resetCommandHistory();
    FAIL_GET.set(true);
    CacheMetrics before = cacheMetrics();
    BreakerCalls callsBefore = breakerCalls();
    int logMark = logMark();

    for (int request = 0; request < CORRUPT_READS; request++) {
      ResponseEntity<String> response = read(specification, cache);
      assertThat(response.getStatusCode().value())
          .as(
              "request %d: compiled from the database, the defect must not reach the caller",
              request)
          .isEqualTo(200);
    }

    CacheMetrics delta = cacheMetrics().minus(before);
    BreakerCalls calls = breakerCalls().minus(callsBefore);
    List<ILoggingEvent> warnings = cacheWarningsSince(logMark);
    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(breaker.getState())
              .as("a serialisation defect must not open %s", BREAKER_NAME)
              .isEqualTo(CircuitBreaker.State.CLOSED);
          softly
              .assertThat(breaker.getMetrics().getNumberOfFailedCalls())
              .as("failed calls in the breaker's window")
              .isZero();
          softly
              .assertThat(calls.failed())
              .as("Micrometer resilience4j.circuitbreaker.calls kind=failed")
              .isZero();
          softly
              .assertThat(calls.ignored())
              .as("Micrometer kind=ignored: every failed lookup was classified as ignored")
              .isEqualTo(CORRUPT_READS);
          softly
              .assertThat(calls.successful())
              .as(
                  "Micrometer kind=successful: only the evictions succeeded, the failed lookups"
                      + " are not counted as successes either")
              .isEqualTo(redis().commandCount("DEL"));
          softly
              .assertThat(redis().commandCount("DEL"))
              .as("the corrupt entry evict is attempted once per failed lookup")
              .isEqualTo(CORRUPT_READS);
          softly
              .assertThat(delta.readFailure())
              .as("id_ms_cache_read_failure_count is unchanged behaviour: one per failed read")
              .isEqualTo(CORRUPT_READS);
          softly.assertThat(delta.hit()).as("cache hits").isZero();
          softly.assertThat(delta.writeFailure()).as("write failures").isZero();
          softly.assertThat(delta.invalidationFailure()).as("invalidation failures").isZero();
          softly
              .assertThat(warnings)
              .as("one WARN per failed read, as before")
              .hasSize(CORRUPT_READS)
              .allSatisfy(
                  event -> {
                    assertThat(event.getLevel()).isEqualTo(Level.WARN);
                    assertThat(event.getFormattedMessage()).contains("cache read failed");
                  });
        });
  }

  @Test
  @DisplayName(
      "ID-AC-022: the corrupt-entry evict is silently skipped when the breaker opens just before it")
  void theCorruptEntryEvictIsSilentlySkippedWhenTheBreakerHasJustOpened() {
    // An OPEN breaker short-circuits the lookup before any eviction can be attempted, so this
    // cannot be reached by reading while OPEN. It is reached the way it can happen in production:
    // the breaker opens (here forced, deterministically, from the ignored-error event) between the
    // failed lookup and the eviction that follows it on the same request.
    ActivatedSpecification specification = createActiveSpecification(uniqueSpecKey("cb-evict"));
    String cachedKey = cacheAnEntryFor(specification, "single-resource", "id-ms-single-resource::");
    CircuitBreaker breaker = requireRedisBreaker();
    breaker.reset();
    redis().resetCommandHistory();
    FAIL_GET.set(true);
    CacheMetrics before = cacheMetrics();
    int logMark = logMark();
    openTheBreakerWhenAnErrorIsIgnored(breaker);

    ResponseEntity<String> response = read(specification, "single-resource");

    CacheMetrics delta = cacheMetrics().minus(before);
    List<ILoggingEvent> warnings = cacheWarningsSince(logMark);
    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(response.getStatusCode().value()).as("response").isEqualTo(200);
          softly
              .assertThat(breaker.getState())
              .as("the breaker opened before the eviction ran")
              .isEqualTo(CircuitBreaker.State.OPEN);
          softly
              .assertThat(redis().dataCommandNames())
              .as("only the failed lookup reached Redis; the short-circuited evict did not")
              .containsExactly("GET");
          softly
              .assertThat(redis().keysContaining(cachedKey))
              .as("the corrupt entry stays until TTL expiry or the clear on breaker close")
              .isNotEmpty();
          softly.assertThat(delta.readFailure()).as("read failures").isEqualTo(1.0);
          softly
              .assertThat(delta.bypass() + delta.writeFailure() + delta.invalidationFailure())
              .as("a skipped evict records nothing else")
              .isZero();
          softly
              .assertThat(warnings)
              .as("exactly the read-failure WARN: the skipped evict logs nothing")
              .hasSize(1);
          softly
              .assertThat(warnings)
              .allSatisfy(
                  event ->
                      assertThat(event.getFormattedMessage())
                          .contains("cache read failed")
                          .doesNotContain("evicting"));
          softly.assertThat(cacheErrorsSince(logMark)).as("ERROR logs").isEmpty();
        });
  }

  // ---- helpers --------------------------------------------------------------------------------

  private ResponseEntity<String> read(ActivatedSpecification specification, String cache) {
    return "single-resource".equals(cache)
        ? getSpecification(specification.specId(), false)
        : listSpecifications(false);
  }

  /** Caches a healthy entry through a normal read and returns its key in the fake Redis. */
  private String cacheAnEntryFor(
      ActivatedSpecification specification, String cache, String cachePrefix) {
    return cacheAnEntry(cachePrefix, () -> read(specification, cache));
  }

  /** Issues the real GET, then raises the error a codec that cannot read the value would. */
  private static final class FailingReadCache implements Cache {

    private final Cache delegate;

    FailingReadCache(Cache delegate) {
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
      ValueWrapper read = delegate.get(key);
      if (FAIL_GET.get()) {
        throw new SerializationException("injected codec defect on read");
      }
      return read;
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
      delegate.put(key, value);
    }

    @Override
    public void evict(Object key) {
      delegate.evict(key);
    }

    @Override
    public void clear() {
      delegate.clear();
    }
  }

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
}

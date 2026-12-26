package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ContextConfiguration;

/**
 * Shared scaffolding for the {@code id-ms-redis-cache} circuit-breaker functional tests
 * (ID-AC-022).
 *
 * <p>Each concrete subclass boots the real application with the read cache pointed at its own
 * {@link FakeRedisServer}, so the real Lettuce and Spring Data Redis stack talks to a Redis that
 * the test can break in the three governed ways. Nothing here assumes where in the service the
 * breaker is wired: it is observed only through HTTP responses, the fake Redis's command log, the
 * {@link CircuitBreakerRegistry} entry named {@value #BREAKER_NAME}, Micrometer, and log output.
 *
 * <p>The Redis timeouts are scaled down in the subclasses' properties (command timeout 200ms
 * instead of the governed 10s) purely so a "timeout" failure does not take ten real seconds per
 * call; the governed timeout values themselves are asserted against the real {@code
 * application.yml} in {@code RedisCacheCircuitBreakerConfigurationTest}.
 */
@ContextConfiguration(initializers = MainApplicationYamlResilience4jInitializer.class)
public abstract class RedisCacheBreakerFunctionalTestBase extends FunctionalTestBase {

  /** The governed ADR-001 instance name for the Redis cache dependency. */
  public static final String BREAKER_NAME = "id-ms-redis-cache";

  protected static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  /** Properties every breaker functional test needs to put the read cache on the fake Redis. */
  protected static final String[] REDIS_ENABLED_PROPERTIES = {
    "intent.external.redis.enabled=true",
    "intent.external.redis.host=127.0.0.1",
    "intent.external.redis.namespace=intent",
    "intent.external.redis.connect-timeout=500ms",
    "intent.external.redis.command-timeout=200ms"
  };

  @Autowired protected CircuitBreakerRegistry breakerRegistry;

  @Autowired protected MeterRegistry meterRegistry;

  private CapturingAppender logAppender;

  /** The fake Redis this subclass's application context is configured to use. */
  protected abstract FakeRedisServer redis();

  @BeforeEach
  void resetBreakerRedisAndLogCapture() {
    // Breaker first: whatever a state change might do to the cache, the Redis history is wiped
    // afterwards so every test measures from a clean slate.
    breakerRegistry.find(BREAKER_NAME).ifPresent(CircuitBreaker::reset);
    redis().reset();
    logAppender = new CapturingAppender();
    logAppender.start();
    rootLogger().addAppender(logAppender);
  }

  @AfterEach
  void detachLogCapture() {
    if (logAppender != null) {
      rootLogger().detachAppender(logAppender);
      logAppender = null;
    }
    redis().setMode(FakeRedisServer.Mode.HEALTHY);
  }

  // ---- breaker access -------------------------------------------------------------------------

  protected Optional<CircuitBreaker> redisBreaker() {
    return breakerRegistry.find(BREAKER_NAME);
  }

  protected CircuitBreaker requireRedisBreaker() {
    return redisBreaker()
        .orElseThrow(
            () ->
                new AssertionError(
                    "ID-AC-022: no Resilience4j circuit breaker named '"
                        + BREAKER_NAME
                        + "' is registered; registered breakers: "
                        + breakerRegistry.getAllCircuitBreakers().stream()
                            .map(CircuitBreaker::getName)
                            .toList()));
  }

  protected boolean redisBreakerIs(CircuitBreaker.State state) {
    return redisBreaker().map(breaker -> breaker.getState() == state).orElse(false);
  }

  // ---- HTTP helpers ---------------------------------------------------------------------------

  protected ResponseEntity<String> getSpecification(String specId, boolean noCache) {
    return restTemplate.exchange(
        url(SPEC_BASE + "/" + specId), HttpMethod.GET, readRequest(noCache), String.class);
  }

  protected ResponseEntity<String> listSpecifications(boolean noCache) {
    return restTemplate.exchange(
        url(SPEC_BASE + "?limit=5"), HttpMethod.GET, readRequest(noCache), String.class);
  }

  /** A response read without any client-side retry; see {@link #getRawSpecification}. */
  protected record RawResponse(int status, String retryAfter, String body) {}

  /**
   * Same read as {@link #getSpecification} through the JDK HTTP client. The shared {@code
   * TestRestTemplate} honours {@code Retry-After} on a 503 and retries after it, so every 503
   * assertion through it would sit for 30 real seconds; this client never retries.
   */
  protected RawResponse getRawSpecification(String specId, boolean noCache) {
    return rawGet(SPEC_BASE + "/" + specId, noCache);
  }

  protected RawResponse getRawList(boolean noCache) {
    return rawGet(SPEC_BASE + "?limit=5", noCache);
  }

  private RawResponse rawGet(String path, boolean noCache) {
    java.net.http.HttpRequest.Builder request =
        java.net.http.HttpRequest.newBuilder(java.net.URI.create(url(path)))
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + FunctionalTestJwtSupport.devopsToken())
            .GET();
    if (noCache) {
      request.header(HttpHeaders.CACHE_CONTROL, "no-cache");
    }
    try {
      java.net.http.HttpResponse<String> response =
          java.net.http.HttpClient.newHttpClient()
              .send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
      return new RawResponse(
          response.statusCode(),
          response.headers().firstValue("Retry-After").orElse(null),
          response.body());
    } catch (java.io.IOException exception) {
      throw new IllegalStateException("GET " + path + " failed", exception);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("GET " + path + " interrupted", exception);
    }
  }

  private HttpEntity<Void> readRequest(boolean noCache) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    if (noCache) {
      headers.set(HttpHeaders.CACHE_CONTROL, "no-cache");
    }
    return new HttpEntity<>(headers);
  }

  protected String uniqueSpecKey(String prefix) {
    return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
  }

  /** Creates and activates a specification over real HTTP (a write path; Redis should be up). */
  protected ActivatedSpecification createActiveSpecification(String specKey) {
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    return activateDraft(
        FunctionalTestJwtSupport.devopsToken(), draft.draftId(), draft.etag(), specKey);
  }

  /**
   * Breaks the fake Redis in the given way and drives cache reads until the {@code
   * id-ms-redis-cache} breaker reports OPEN, or the attempt budget runs out. It deliberately does
   * not assert that the breaker opened, so a test that depends on it fails on its own specific
   * assertion rather than in shared set-up.
   */
  protected void breakRedisUntilBreakerOpens(FakeRedisServer.Mode failureMode, String specId) {
    redis().setMode(failureMode);
    for (int attempt = 0; attempt < 40 && !redisBreakerIs(CircuitBreaker.State.OPEN); attempt++) {
      getSpecification(specId, false);
    }
  }

  // ---- cached entries -------------------------------------------------------------------------

  /**
   * Caches a healthy entry through a normal read and returns its key in the fake Redis. The cache
   * is emptied first: an activation in a test's set-up has already refreshed its entries (§3.12
   * Refresh), and the read must be the miss that stores the one entry the caller then works on.
   *
   * @param cachePrefix a fragment of the cache's key, for example {@code id-ms-list::}
   * @param read performs one normal, cacheable read and returns its response
   */
  protected String cacheAnEntry(String cachePrefix, Supplier<ResponseEntity<String>> read) {
    redis().reset();
    assertNormalOk(read.get());
    if (!awaitKeyContaining(cachePrefix, Duration.ofSeconds(2))) {
      throw new AssertionError(
          "no cache entry containing '%s' appeared after a normal read; fake Redis data commands: %s"
              .formatted(cachePrefix, redis().dataCommandNames()));
    }
    return redis().keysContaining(cachePrefix).get(0);
  }

  private boolean awaitKeyContaining(String fragment, Duration atMost) {
    try {
      Awaitility.await()
          .atMost(atMost)
          .pollInterval(Duration.ofMillis(10))
          .until(() -> !redis().keysContaining(fragment).isEmpty());
      return true;
    } catch (org.awaitility.core.ConditionTimeoutException timeout) {
      return false;
    }
  }

  // ---- metrics --------------------------------------------------------------------------------

  /** The existing cache counters, snapshotted so a test can assert on deltas. */
  protected record CacheMetrics(
      double hit,
      double miss,
      double bypass,
      double readFailure,
      double writeFailure,
      double invalidationFailure) {

    public CacheMetrics minus(CacheMetrics earlier) {
      return new CacheMetrics(
          hit - earlier.hit,
          miss - earlier.miss,
          bypass - earlier.bypass,
          readFailure - earlier.readFailure,
          writeFailure - earlier.writeFailure,
          invalidationFailure - earlier.invalidationFailure);
    }
  }

  protected CacheMetrics cacheMetrics() {
    return new CacheMetrics(
        counter("id_ms_cache_hit_count"),
        counter("id_ms_cache_miss_count"),
        counter("id_ms_cache_bypass_count"),
        counter("id_ms_cache_read_failure_count"),
        counter("id_ms_cache_write_failure_count"),
        counter("id_ms_cache_invalidation_failure_count"));
  }

  private double counter(String name) {
    return meterRegistry.get(name).counter().count();
  }

  // ---- logging --------------------------------------------------------------------------------

  /** Opaque position in the captured log, for "logged since here" assertions. */
  protected int logMark() {
    return logAppender.events.size();
  }

  /**
   * WARN-and-above events logged since the mark that are about the cache or its breaker, wherever
   * in the service they are logged from. Used to assert "no per-call WARN log" and "not logged"
   * without depending on which class owns the log statement.
   */
  protected List<ILoggingEvent> cacheWarningsSince(int mark) {
    List<ILoggingEvent> snapshot = List.copyOf(logAppender.events);
    return snapshot.subList(mark, snapshot.size()).stream()
        .filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
        .filter(
            event -> {
              String haystack =
                  (event.getLoggerName() + " " + event.getFormattedMessage())
                      .toLowerCase(Locale.ROOT);
              return haystack.contains("cache") || haystack.contains("circuit");
            })
        .toList();
  }

  protected List<ILoggingEvent> cacheErrorsSince(int mark) {
    return cacheWarningsSince(mark).stream()
        .filter(event -> event.getLevel().isGreaterOrEqual(Level.ERROR))
        .toList();
  }

  /** Thread-safe: the service logs from server and scheduler threads while the test reads. */
  private static final class CapturingAppender extends AppenderBase<ILoggingEvent> {
    private final CopyOnWriteArrayList<ILoggingEvent> events = new CopyOnWriteArrayList<>();

    @Override
    protected void append(ILoggingEvent event) {
      events.add(event);
    }
  }

  private static Logger rootLogger() {
    return (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
  }

  // ---- assertion helpers ----------------------------------------------------------------------

  protected static void assertNormalOk(ResponseEntity<String> response) {
    assertThat(response.getStatusCode().value()).isEqualTo(200);
    assertThat(response.getBody()).isNotBlank();
  }
}

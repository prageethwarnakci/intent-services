package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;

import com.intentplatform.intentdefinitionms.functional.support.FakeRedisServer;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.RedisCacheBreakerFunctionalTestBase;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationViewService;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Gauge;
import java.time.Duration;
import java.util.function.Supplier;
import org.assertj.core.api.SoftAssertions;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * ID-AC-022: what the service does while the {@code id-ms-redis-cache} circuit breaker is OPEN, and
 * how the breaker is exposed. Boots the real application with the read cache on a {@link
 * FakeRedisServer} that is then broken with a server/saturation error until the breaker opens, so
 * the assertions hold wherever in the service the breaker is wired.
 *
 * <p>The breaker keeps the governed 30 second open-state wait from {@code application.yml} here, so
 * it stays OPEN for the whole of each test.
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
class RedisCacheBreakerOpenBehaviourFunctionalTest extends RedisCacheBreakerFunctionalTestBase {

  private static final FakeRedisServer REDIS = FakeRedisServer.start();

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

  @MockitoSpyBean private IntentSpecificationViewService viewService;

  private ActivatedSpecification specification;

  @BeforeEach
  void createASpecificationWhileRedisIsHealthy() {
    specification = createActiveSpecification(uniqueSpecKey("cb-open"));
  }

  // ---- D: read path while OPEN ----------------------------------------------------------------

  @ParameterizedTest(name = "ID-AC-022: {0} GET with noCache={1} is served from the database")
  @CsvSource({"single,false", "single,true", "list,false", "list,true"})
  @DisplayName("ID-AC-022: reads fall back to the database without calling Redis while OPEN")
  void readsFallBackToTheDatabaseWithoutCallingRedisWhileTheBreakerIsOpen(
      String kind, boolean noCache) {
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, specification.specId());
    int commandsBefore = redis().dataCommandCount();
    CacheMetrics before = cacheMetrics();
    int logMark = logMark();

    ResponseEntity<String> response =
        "single".equals(kind)
            ? getSpecification(specification.specId(), noCache)
            : listSpecifications(noCache);

    CacheMetrics delta = cacheMetrics().minus(before);
    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(response.getStatusCode().value())
              .as("normal 200 from the source-of-truth database")
              .isEqualTo(200);
          if ("single".equals(kind)) {
            softly
                .assertThat(response.getBody())
                .contains("\"id\":\"" + specification.specId() + "\"");
          }
          softly
              .assertThat(redis().dataCommandCount() - commandsBefore)
              .as("Redis commands received while the breaker is open (no network call)")
              .isZero();
          // A short-circuited read counts once; a no-cache request additionally counts its own
          // client-requested bypass, and its skipped refresh write-back counts again.
          softly
              .assertThat(delta.bypass())
              .as("id_ms_cache_bypass_count increment")
              .isGreaterThanOrEqualTo(noCache ? 2.0 : 1.0);
          softly.assertThat(delta.hit()).as("cache hits").isZero();
          softly
              .assertThat(delta.readFailure())
              .as("id_ms_cache_read_failure_count is reserved for calls that reached Redis")
              .isZero();
          softly
              .assertThat(delta.writeFailure())
              .as("id_ms_cache_write_failure_count is reserved for calls that reached Redis")
              .isZero();
          softly
              .assertThat(cacheWarningsSince(logMark))
              .as("no per-call cache WARN/ERROR log while short-circuited")
              .isEmpty();
          softly
              .assertThat(redisBreakerIs(CircuitBreaker.State.OPEN))
              .as("breaker %s is OPEN", BREAKER_NAME)
              .isTrue();
        });
  }

  // ---- E: write paths while OPEN --------------------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-022 (§3.12 Refresh): a draft create and a draft update succeed and do no cache work (no"
          + " count, no log) while OPEN; the lifecycle moments are covered in"
          + " RedisCacheLifecycleRefreshFailureFunctionalTest")
  void draftCreateAndUpdateStillSucceedAndDoNoCacheWorkWhileTheBreakerIsOpen() {
    String token = FunctionalTestJwtSupport.devopsToken();
    String updateKey = uniqueSpecKey("cb-open-update");
    CreatedDraft toUpdate = createDraft(token, updateKey);

    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, specification.specId());
    int commandsBefore = redis().dataCommandCount();
    int logMark = logMark();
    CacheMetrics before = cacheMetrics();

    SoftAssertions.assertSoftly(
        softly -> {
          assertWriteDoesNoCacheWork(
              softly,
              "create draft",
              201,
              () ->
                  restTemplate.exchange(
                      url(SPEC_BASE),
                      HttpMethod.POST,
                      withAuth(
                          token,
                          "{\"specKey\": \""
                              + uniqueSpecKey("cb-open-new")
                              + "\", \"name\": \"n\"}"),
                      String.class));
          assertWriteDoesNoCacheWork(
              softly,
              "update draft",
              200,
              () ->
                  restTemplate.exchange(
                      url(SPEC_BASE + "/draft/" + toUpdate.draftId()),
                      HttpMethod.PUT,
                      withAuthAndIfMatch(
                          token,
                          toUpdate.etag(),
                          "{\"specKey\": \"" + updateKey + "\", \"name\": \"Renamed\"}"),
                      String.class));

          CacheMetrics delta = cacheMetrics().minus(before);
          softly
              .assertThat(redis().dataCommandCount() - commandsBefore)
              .as("Redis commands received across all writes while the breaker is open")
              .isZero();
          softly
              .assertThat(delta.readFailure() + delta.writeFailure())
              .as("read/write failure metrics are not touched by writes")
              .isZero();
          softly
              .assertThat(cacheWarningsSince(logMark))
              .as("a write logs nothing about the cache")
              .isEmpty();
        });
  }

  private void assertWriteDoesNoCacheWork(
      SoftAssertions softly,
      String operation,
      int expectedStatus,
      Supplier<ResponseEntity<String>> write) {
    double failuresBefore = cacheMetrics().invalidationFailure();

    ResponseEntity<String> response = write.get();

    softly
        .assertThat(response.getStatusCode().value())
        .as("%s returns its normal response", operation)
        .isEqualTo(expectedStatus);
    softly
        .assertThat(cacheMetrics().invalidationFailure() - failuresBefore)
        .as("%s: a write makes no cache call, so nothing is skipped or counted", operation)
        .isZero();
  }

  // ---- G: database outage is unchanged --------------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-022: a database outage is still 503 + Retry-After 30 while the breaker is OPEN")
  void databaseOutageIsUnchangedWhileTheBreakerIsOpen() {
    // A cached entry exists from before the Redis outage; it must not be used as a fallback.
    getSpecification(specification.specId(), false);
    Awaitility.await()
        .atMost(Duration.ofSeconds(3))
        .until(() -> !redis().keysContaining("id|" + specification.specId()).isEmpty());
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, specification.specId());
    makeTheDatabaseUnavailableForReads();

    RawResponse single = getRawSpecification(specification.specId(), false);
    RawResponse list = getRawList(false);

    SoftAssertions.assertSoftly(
        softly -> {
          assertDatabaseUnavailable(softly, "single GET", single);
          assertDatabaseUnavailable(softly, "list GET", list);
          softly
              .assertThat(redisBreakerIs(CircuitBreaker.State.OPEN))
              .as("breaker %s stays OPEN and did not mask the outage", BREAKER_NAME)
              .isTrue();
        });
  }

  @Test
  @DisplayName("ID-AC-022: a database outage is still 503 + Retry-After 30 with the breaker CLOSED")
  void databaseOutageIsUnchangedWhileTheBreakerIsClosed() {
    // Activation in set-up refreshed the entry (ADR-019 rule 2); empty the cache so the first read
    // is the miss this test is about.
    redis().reset();
    makeTheDatabaseUnavailableForReads();

    RawResponse cacheMiss = getRawSpecification(specification.specId(), false);
    RawResponse noCache = getRawSpecification(specification.specId(), true);
    RawResponse list = getRawList(false);

    SoftAssertions.assertSoftly(
        softly -> {
          assertDatabaseUnavailable(softly, "single GET (cache miss)", cacheMiss);
          assertDatabaseUnavailable(softly, "single GET (no-cache)", noCache);
          assertDatabaseUnavailable(softly, "list GET", list);
        });
  }

  @Test
  @DisplayName(
      "ID-AC-022: a database outage is not masked by a failing Redis before the breaker opens")
  void databaseOutageIsNotMaskedByAFailingRedisBeforeTheBreakerOpens() {
    redis().setMode(FakeRedisServer.Mode.SERVER_ERROR);
    makeTheDatabaseUnavailableForReads();

    RawResponse response = getRawSpecification(specification.specId(), false);

    SoftAssertions.assertSoftly(
        softly -> assertDatabaseUnavailable(softly, "single GET with Redis failing", response));
  }

  private void makeTheDatabaseUnavailableForReads() {
    doThrow(new DataAccessResourceFailureException("Functional test: database unavailable"))
        .when(viewService)
        .retrieveByIdWithEtag(any(), any());
    doThrow(new DataAccessResourceFailureException("Functional test: database unavailable"))
        .when(viewService)
        .listSpecifications(anyInt(), anyInt(), any(), any(), any(), any());
  }

  private static void assertDatabaseUnavailable(
      SoftAssertions softly, String label, RawResponse response) {
    softly
        .assertThat(response.status())
        .as("%s: source-of-truth outage is 503, never a cache fallback", label)
        .isEqualTo(503);
    softly.assertThat(response.retryAfter()).as("%s: Retry-After", label).isEqualTo("30");
    softly
        .assertThat(response.body())
        .as("%s: error reason", label)
        .contains("ID_MS_DATABASE_UNAVAILABLE");
  }

  // ---- H: readiness ---------------------------------------------------------------------------

  @Test
  @DisplayName("ID-AC-022: /ready stays healthy while the breaker is OPEN")
  void readinessStaysHealthyWhileTheBreakerIsOpen() {
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, specification.specId());

    ResponseEntity<String> ready =
        restTemplate.exchange(url("/ready"), HttpMethod.GET, HttpEntity.EMPTY, String.class);
    ResponseEntity<String> health =
        restTemplate.exchange(url("/health"), HttpMethod.GET, HttpEntity.EMPTY, String.class);

    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(redisBreakerIs(CircuitBreaker.State.OPEN))
              .as("breaker %s is OPEN for this check to mean anything", BREAKER_NAME)
              .isTrue();
          softly.assertThat(ready.getStatusCode().value()).as("/ready").isEqualTo(200);
          softly.assertThat(ready.getBody()).contains("\"status\":\"READY\"");
          softly.assertThat(health.getStatusCode().value()).as("/health").isEqualTo(200);
        });
  }

  // ---- I: Micrometer --------------------------------------------------------------------------

  /**
   * {@code id-ms-webhook-callback} is the existing Resilience4j-instrumented dependency, so that
   * row passes today and proves this assertion style matches how the service already exposes
   * breakers; the {@code id-ms-redis-cache} row is the new requirement.
   */
  @ParameterizedTest(name = "ID-AC-022: Micrometer exposes the state of breaker {0}")
  @ValueSource(strings = {"id-ms-webhook-callback", BREAKER_NAME})
  @DisplayName("ID-AC-022: breaker state is exposed through Micrometer")
  void breakerStateIsExposedThroughMicrometer(String breakerName) {
    assertThat(
            meterRegistry
                .find("resilience4j.circuitbreaker.state")
                .tag("name", breakerName)
                .gauges())
        .as("resilience4j.circuitbreaker.state gauges for %s", breakerName)
        .isNotEmpty();
  }

  @Test
  @DisplayName("ID-AC-022: an open breaker's state, rejected calls and failures are in Micrometer")
  void openBreakerIsReflectedInMicrometer() {
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, specification.specId());
    for (int call = 0; call < 3; call++) {
      getSpecification(specification.specId(), false);
    }

    Gauge openState =
        meterRegistry
            .find("resilience4j.circuitbreaker.state")
            .tag("name", BREAKER_NAME)
            .tag("state", "open")
            .gauge();
    double rejected =
        meterRegistry
            .find("resilience4j.circuitbreaker.not.permitted.calls")
            .tag("name", BREAKER_NAME)
            .counters()
            .stream()
            .mapToDouble(counter -> counter.count())
            .sum();
    double failed =
        meterRegistry
            .find("resilience4j.circuitbreaker.calls")
            .tag("name", BREAKER_NAME)
            .tag("kind", "failed")
            .timers()
            .stream()
            .mapToDouble(timer -> timer.count())
            .sum();

    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(openState)
              .as("state gauge tagged name=%s,state=open", BREAKER_NAME)
              .isNotNull();
          if (openState != null) {
            softly.assertThat(openState.value()).as("open-state gauge value").isEqualTo(1.0);
          }
          softly
              .assertThat(rejected)
              .as("not-permitted (short-circuited) call count")
              .isGreaterThanOrEqualTo(3.0);
          softly
              .assertThat(failed)
              .as("failed call count (at least the governed minimum of 10 calls)")
              .isGreaterThanOrEqualTo(10.0);
        });
  }
}

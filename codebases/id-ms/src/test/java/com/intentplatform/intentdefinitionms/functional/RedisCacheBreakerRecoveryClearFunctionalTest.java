package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.config.ReadCacheConfiguration;
import com.intentplatform.intentdefinitionms.functional.support.FakeRedisServer;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.RedisCacheBreakerFunctionalTestBase;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * ID-AC-022: clear-on-recovery. When the {@code id-ms-redis-cache} breaker goes from HALF_OPEN back
 * to CLOSED, ID MS performs ONE clear of both caches, and that clear is fail-open and recorded in
 * {@code id_ms_cache_invalidation_failure_count} if it fails. This is what stops an activation or
 * retirement that happened while the breaker was open from leaving a superseded entry served as
 * current after Redis recovers.
 *
 * <p>The open-state wait is shortened to 1 second so the recovery can be observed without a long
 * wait.
 *
 * <p>Note on how clears reach Redis: the cache writer is configured for immediate writes, so {@code
 * Cache#clear()} completes synchronously and a Redis server error reaches its caller. The "the
 * clear itself failed" test below relies on that to observe the recovery clear's failure.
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
class RedisCacheBreakerRecoveryClearFunctionalTest extends RedisCacheBreakerFunctionalTestBase {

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

  private String specKey;
  private ActivatedSpecification firstVersion;

  @BeforeEach
  void activateAndCacheTheFirstVersionWhileRedisIsHealthy() {
    specKey = uniqueSpecKey("cb-clear");
    firstVersion = createActiveSpecification(specKey);
    assertThat(firstVersion.version()).matches("v\\d+\\.\\d+\\.\\d+");
    assertNormalOk(getSpecification(firstVersion.specId(), false));
    awaitCachedEntryFor(firstVersion.specId());
    requireRedisBreaker().reset();
    redis().resetCommandHistory();
  }

  @Test
  @DisplayName(
      "ID-AC-022 (§3.12 Failure, recovery clear): exactly one clear on close, superseded ACTIVE not"
          + " served")
  void activationDuringTheOutageIsNotServedAsCurrentAfterTheBreakerCloses() {
    CircuitBreaker breaker = requireRedisBreaker();
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, firstVersion.specId());
    assertThat(breaker.getState())
        .as("outage opened the breaker")
        .isEqualTo(CircuitBreaker.State.OPEN);

    // A second version is activated while the breaker is open: its invalidation is skipped.
    CreatedDraft secondDraft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    ActivatedSpecification secondVersion =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(),
            secondDraft.draftId(),
            secondDraft.etag(),
            specKey);
    assertThat(secondVersion.specId()).isEqualTo(firstVersion.specId());
    assertThat(secondVersion.version()).isEqualTo(storedVersionOf(secondDraft.draftId()));
    assertThat(secondVersion.version()).isNotEqualTo(firstVersion.version());
    assertThat(redis().keysContaining("id|" + firstVersion.specId()))
        .as("the superseded first-version entry is still in Redis because invalidation was skipped")
        .isNotEmpty();

    // Redis recovers. Wait out the open state.
    redis().setMode(FakeRedisServer.Mode.HEALTHY);
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .pollDelay(Duration.ofMillis(1400))
        .until(() -> true);
    long singleClearsBefore = redis().clearCountFor(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE);
    long listClearsBefore = redis().clearCountFor(ReadCacheConfiguration.LIST_CACHE);

    // HALF_OPEN probes: cache hits. Serving the superseded entry here is the accepted tolerance
    // until the breaker closes; it must not outlive the close.
    for (int probe = 0; probe < 8 && breaker.getState() != CircuitBreaker.State.CLOSED; probe++) {
      assertNormalOk(getSpecification(firstVersion.specId(), false));
    }
    assertThat(breaker.getState())
        .as("successful half-open probes close the breaker")
        .isEqualTo(CircuitBreaker.State.CLOSED);

    // Exactly one clear of each cache.
    Awaitility.await()
        .atMost(Duration.ofSeconds(3))
        .untilAsserted(
            () -> {
              assertThat(redis().clearCountFor(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE))
                  .as("clears of the single-resource cache on close")
                  .isEqualTo(singleClearsBefore + 1);
              assertThat(redis().clearCountFor(ReadCacheConfiguration.LIST_CACHE))
                  .as("clears of the list cache on close")
                  .isEqualTo(listClearsBefore + 1);
            });

    // The superseded version is no longer served as current.
    ResponseEntity<String> current = getSpecification(firstVersion.specId(), false);
    assertThat(current.getStatusCode().value()).isEqualTo(200);
    assertThat(readTree(current.getBody()).path("version").asText())
        .as("the version served as current after recovery (the first version was superseded)")
        .isEqualTo(secondVersion.version());
  }

  @Test
  @DisplayName(
      "ID-AC-022: a retirement during the outage is not served as ACTIVE after the breaker closes")
  void retirementDuringTheOutageIsNotServedAsActiveAfterTheBreakerCloses() {
    CircuitBreaker breaker = requireRedisBreaker();
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, firstVersion.specId());
    assertThat(breaker.getState())
        .as("outage opened the breaker")
        .isEqualTo(CircuitBreaker.State.OPEN);

    ResponseEntity<String> retired =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + firstVersion.specId()),
            HttpMethod.DELETE,
            withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), firstVersion.etag()),
            String.class);
    assertThat(retired.getStatusCode().value()).isEqualTo(204);

    redis().setMode(FakeRedisServer.Mode.HEALTHY);
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .pollDelay(Duration.ofMillis(1400))
        .until(() -> true);
    for (int probe = 0; probe < 8 && breaker.getState() != CircuitBreaker.State.CLOSED; probe++) {
      getSpecification(firstVersion.specId(), false);
    }
    assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);

    // With no ACTIVE version left, GET /{id} is 404: the cached ACTIVE entry must be gone.
    Awaitility.await()
        .atMost(Duration.ofSeconds(3))
        .untilAsserted(
            () ->
                assertThat(getSpecification(firstVersion.specId(), false).getStatusCode().value())
                    .as("GET of a retired specification after recovery")
                    .isEqualTo(404));
  }

  @Test
  @DisplayName("ID-AC-022: a failing recovery clear surfaces to no caller and is recorded")
  void aFailingRecoveryClearIsFailOpenAndRecordedInTheInvalidationFailureMetric() {
    CircuitBreaker breaker = requireRedisBreaker();
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, firstVersion.specId());
    assertThat(breaker.getState())
        .as("outage opened the breaker")
        .isEqualTo(CircuitBreaker.State.OPEN);

    // Reads and write-backs recover, but every clear command is refused by Redis.
    redis().setMode(FakeRedisServer.Mode.CLEAR_ERROR);
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .pollDelay(Duration.ofMillis(1400))
        .until(() -> true);
    CacheMetrics before = cacheMetrics();
    int logMark = logMark();

    for (int probe = 0; probe < 8 && breaker.getState() != CircuitBreaker.State.CLOSED; probe++) {
      assertNormalOk(getSpecification(firstVersion.specId(), false));
    }

    assertThat(breaker.getState())
        .as("the breaker still closes: successful reads are what close it")
        .isEqualTo(CircuitBreaker.State.CLOSED);
    Awaitility.await()
        .atMost(Duration.ofSeconds(3))
        .untilAsserted(
            () ->
                assertThat(cacheMetrics().minus(before).invalidationFailure())
                    .as("id_ms_cache_invalidation_failure_count increment for the failed clear")
                    .isGreaterThanOrEqualTo(1.0));
    assertThat(cacheWarningsSince(logMark))
        .as("a backend failure of the recovery clear is metric-only, not logged")
        .isEmpty();
    assertNormalOk(getSpecification(firstVersion.specId(), false));
  }

  @Test
  @DisplayName(
      "ID-AC-022: the recovery clear only happens on HALF_OPEN -> CLOSED, not when the breaker re-opens")
  void noRecoveryClearIsPerformedWhenHalfOpenProbesFailAndTheBreakerReopens() {
    CircuitBreaker breaker = requireRedisBreaker();
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, firstVersion.specId());
    assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .pollDelay(Duration.ofMillis(1400))
        .until(() -> true);
    long clearsBefore =
        redis().clearCountFor(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE)
            + redis().clearCountFor(ReadCacheConfiguration.LIST_CACHE);

    int probes = 0;
    do {
      getSpecification(firstVersion.specId(), false);
      probes++;
    } while (probes < 8 && breaker.getState() != CircuitBreaker.State.OPEN);
    Awaitility.await()
        .pollDelay(Duration.ofMillis(600))
        .atMost(Duration.ofSeconds(3))
        .until(() -> true);

    assertThat(breaker.getState())
        .as("failing probes re-open the breaker")
        .isEqualTo(CircuitBreaker.State.OPEN);
    assertThat(
            redis().clearCountFor(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE)
                + redis().clearCountFor(ReadCacheConfiguration.LIST_CACHE))
        .as("no cache clear is issued for a re-open")
        .isEqualTo(clearsBefore);
  }

  @Test
  @DisplayName(
      "ID-AC-022: the recovery clear scans (never KEYS) under the id-ms prefix only; other prefixes"
          + " survive")
  void theRecoveryClearLeavesKeysUnderAnotherPrefixUntouched() {
    // Own-namespace keys the clear must remove, and keys of another service / namespace it must
    // not.
    plantKey("intent:id-ms-list::planted-own", "own-list");
    plantKey("intent:id-ms-single-resource::planted-own", "own-single");
    plantKey("intent:ic-ms-list::planted-foreign", "other-service");
    plantKey("intent:ii-ms-single-resource::planted-foreign", "other-service");
    plantKey("other:id-ms-list::planted-foreign", "other-namespace");
    CircuitBreaker breaker = requireRedisBreaker();
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, firstVersion.specId());
    assertThat(breaker.getState())
        .as("outage opened the breaker")
        .isEqualTo(CircuitBreaker.State.OPEN);

    redis().setMode(FakeRedisServer.Mode.HEALTHY);
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .pollDelay(Duration.ofMillis(1400))
        .until(() -> true);
    redis().resetCommandHistory();
    for (int probe = 0; probe < 8 && breaker.getState() != CircuitBreaker.State.CLOSED; probe++) {
      assertNormalOk(getSpecification(firstVersion.specId(), false));
    }
    assertThat(breaker.getState())
        .as("successful half-open probes close the breaker")
        .isEqualTo(CircuitBreaker.State.CLOSED);

    Awaitility.await()
        .atMost(Duration.ofSeconds(3))
        .untilAsserted(
            () ->
                assertThat(redis().keysContaining("planted-own"))
                    .as("own-prefix keys are removed by the recovery clear")
                    .isEmpty());
    assertThat(redis().keysContaining("planted-foreign"))
        .as("keys under another service prefix or namespace survive the clear")
        .containsExactlyInAnyOrder(
            "intent:ic-ms-list::planted-foreign",
            "intent:ii-ms-single-resource::planted-foreign",
            "other:id-ms-list::planted-foreign");
    assertThat(redis().commandCount("KEYS"))
        .as("KEYS commands (commands: %s)", redis().dataCommandNames())
        .isZero();
    assertThat(redis().scanPatterns())
        .as("a clear scans only under the id-ms cache names")
        .isNotEmpty()
        .allSatisfy(pattern -> assertThat(pattern).startsWith("intent:id-ms-"));
  }

  private void awaitCachedEntryFor(String specId) {
    // Cache writes are immediate, so the entry is already in Redis; waiting on it makes the
    // observation deterministic.
    Awaitility.await()
        .atMost(Duration.ofSeconds(3))
        .until(() -> !redis().keysContaining("id|" + specId).isEmpty());
  }

  private void plantKey(String key, String value) {
    LettuceConnectionFactory factory =
        new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", REDIS.port()));
    factory.afterPropertiesSet();
    try (RedisConnection connection = factory.getConnection()) {
      connection
          .stringCommands()
          .set(key.getBytes(StandardCharsets.UTF_8), value.getBytes(StandardCharsets.UTF_8));
    } finally {
      factory.destroy();
    }
  }
}

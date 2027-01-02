package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FakeRedisServer;
import com.intentplatform.intentdefinitionms.functional.support.RedisCacheBreakerFunctionalTestBase;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * ID-AC-022: the {@code id-ms-redis-cache} breaker's closed, open, half-open and closed-again
 * lifecycle against a Redis that fails with a server/saturation error or with timeouts (connection
 * failures are covered in {@code RedisCacheBreakerConnectionFailureFunctionalTest}).
 *
 * <p>Everything except the open-state wait is the governed configuration from {@code
 * application.yml}: the wait is shortened from 30 seconds to 1 second, the way {@code
 * WebhookCallbackCircuitBreakerConfigTest} shortens it, so the recovery path does not block for the
 * real 30 seconds. The unshortened 30 second value is asserted in {@code
 * RedisCacheCircuitBreakerConfigurationTest}.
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
class RedisCacheBreakerLifecycleFunctionalTest extends RedisCacheBreakerFunctionalTestBase {

  /** The governed RESIL-02 minimum number of calls before the failure rate is evaluated. */
  private static final int MINIMUM_CALLS = 10;

  /** The governed RESIL-03 failure-rate threshold, in percent. */
  private static final float FAILURE_RATE_THRESHOLD = 50f;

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

  private ActivatedSpecification specification;

  @BeforeEach
  void createAndCacheASpecificationWhileRedisIsHealthy() {
    specification = createActiveSpecification(uniqueSpecKey("cb-life"));
    // Cache writes are immediate, so the entry is already in Redis; waiting on it makes the
    // observation deterministic before the breaker window is reset.
    getSpecification(specification.specId(), false);
    Awaitility.await()
        .atMost(Duration.ofSeconds(3))
        .until(() -> !redis().keysContaining("id|" + specification.specId()).isEmpty());
    // Start every test from an empty breaker window: the set-up above made cache calls too.
    requireRedisBreaker().reset();
    redis().resetCommandHistory();
  }

  @ParameterizedTest(name = "ID-AC-022: Redis failing as {0}")
  @EnumSource(
      value = FakeRedisServer.Mode.class,
      names = {"SERVER_ERROR", "STALL"})
  @DisplayName(
      "ID-AC-022: closed -> open at the governed threshold -> short-circuit -> half-open -> closed")
  void breakerOpensAtTheGovernedThresholdShortCircuitsThenRecovers(
      FakeRedisServer.Mode failureMode) {
    CircuitBreaker breaker = requireRedisBreaker();
    assertThat(breaker.getState()).as("starts CLOSED").isEqualTo(CircuitBreaker.State.CLOSED);

    // CLOSED -> OPEN only once the governed minimum number of calls has been evaluated.
    redis().setMode(failureMode);
    for (int attempt = 0;
        attempt < 40 && breaker.getState() == CircuitBreaker.State.CLOSED;
        attempt++) {
      getSpecification(specification.specId(), false);
      if (breaker.getState() == CircuitBreaker.State.CLOSED) {
        assertThat(breaker.getMetrics().getNumberOfBufferedCalls())
            .as("breaker must not open before RESIL-02's minimum of %d calls", MINIMUM_CALLS)
            .isLessThan(MINIMUM_CALLS);
      }
    }
    assertThat(breaker.getState())
        .as("breaker opens once %d calls all fail", MINIMUM_CALLS)
        .isEqualTo(CircuitBreaker.State.OPEN);
    assertThat(breaker.getMetrics().getFailureRate())
        .as("failure rate at the moment it opened")
        .isGreaterThanOrEqualTo(FAILURE_RATE_THRESHOLD);

    // OPEN: short-circuited, so Redis receives nothing and callers still get normal responses.
    int commandsWhileOpen = redis().dataCommandCount();
    for (int call = 0; call < 5; call++) {
      assertNormalOk(getSpecification(specification.specId(), false));
      assertNormalOk(listSpecifications(false));
    }
    assertThat(redis().dataCommandCount())
        .as("Redis commands received while the breaker is OPEN")
        .isEqualTo(commandsWhileOpen);
    assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);

    // OPEN -> HALF_OPEN after the wait. Redis comes back while nothing is calling it, and the
    // wait also lets any stalled replies drain.
    redis().setMode(FakeRedisServer.Mode.HEALTHY);
    waitOutTheOpenState();
    assertNormalOk(getSpecification(specification.specId(), false));
    assertThat(breaker.getState())
        .as("first permitted call after the wait moves the breaker to HALF_OPEN")
        .isEqualTo(CircuitBreaker.State.HALF_OPEN);
    assertThat(redis().dataCommandCount())
        .as("the half-open probe reaches Redis again")
        .isGreaterThan(commandsWhileOpen);

    // HALF_OPEN -> CLOSED after the 3 governed successful permitted calls.
    for (int probe = 0; probe < 5 && breaker.getState() != CircuitBreaker.State.CLOSED; probe++) {
      assertNormalOk(getSpecification(specification.specId(), false));
    }
    assertThat(breaker.getState())
        .as("3 successful half-open calls close the breaker")
        .isEqualTo(CircuitBreaker.State.CLOSED);
  }

  @Test
  @DisplayName(
      "ID-AC-022: failed half-open probes re-open the breaker and only 3 calls reach Redis")
  void failedHalfOpenProbesReopenTheBreaker() {
    CircuitBreaker breaker = requireRedisBreaker();
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, specification.specId());
    assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
    waitOutTheOpenState();
    int commandsBeforeProbes = redis().dataCommandCount();

    // Redis is still failing: probes are let through, fail, and the breaker opens again.
    int probes = 0;
    do {
      assertNormalOk(getSpecification(specification.specId(), false));
      probes++;
    } while (probes < 8 && breaker.getState() != CircuitBreaker.State.OPEN);
    assertThat(breaker.getState())
        .as("failing half-open probes re-open the breaker")
        .isEqualTo(CircuitBreaker.State.OPEN);
    assertThat(redis().dataCommandCount() - commandsBeforeProbes)
        .as("only the 3 governed half-open calls are permitted to reach Redis")
        .isLessThanOrEqualTo(3);

    int commandsAfterReopen = redis().dataCommandCount();
    assertNormalOk(getSpecification(specification.specId(), false));
    assertThat(redis().dataCommandCount())
        .as("short-circuited again once re-opened")
        .isEqualTo(commandsAfterReopen);
  }

  @Test
  @DisplayName(
      "ID-AC-022: a failure rate below the governed 50% threshold does not open the breaker")
  void failureRateBelowTheThresholdDoesNotOpenTheBreaker() {
    CircuitBreaker breaker = requireRedisBreaker();
    // Twelve healthy calls in the window first (cache hits, one Redis call each).
    for (int call = 0; call < 30 && breaker.getMetrics().getNumberOfBufferedCalls() < 12; call++) {
      assertNormalOk(getSpecification(specification.specId(), false));
    }
    assertThat(breaker.getMetrics().getNumberOfBufferedCalls())
        .as("cache lookups are recorded as calls on breaker %s", BREAKER_NAME)
        .isGreaterThanOrEqualTo(12);

    // Then failures, checking after every call that the breaker only opens once the failure rate
    // has actually reached the governed 50% threshold.
    redis().setMode(FakeRedisServer.Mode.SERVER_ERROR);
    int failures = 0;
    while (breaker.getState() == CircuitBreaker.State.CLOSED && failures < 40) {
      getSpecification(specification.specId(), false);
      failures++;
      if (breaker.getState() == CircuitBreaker.State.CLOSED) {
        assertThat(breaker.getMetrics().getFailureRate())
            .as("still CLOSED after %d failures, so the rate must be below the threshold", failures)
            .isLessThan(FAILURE_RATE_THRESHOLD);
      }
    }
    assertThat(failures)
        .as("a few failures among many successes must not open the breaker")
        .isGreaterThanOrEqualTo(5);
    assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
    assertThat(breaker.getMetrics().getFailureRate())
        .as("it opens only once the failure rate reaches the threshold")
        .isGreaterThanOrEqualTo(FAILURE_RATE_THRESHOLD);
  }

  private static void waitOutTheOpenState() {
    // The governed wait is shortened to 1s for these tests. Resilience4j moves OPEN -> HALF_OPEN
    // lazily on the next call, so wait out the real clock (as the webhook breaker test does).
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .pollDelay(Duration.ofMillis(1300))
        .until(() -> true);
  }
}

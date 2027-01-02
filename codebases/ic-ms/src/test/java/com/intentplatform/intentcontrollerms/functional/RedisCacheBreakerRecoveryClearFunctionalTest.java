package com.intentplatform.intentcontrollerms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentcontrollerms.functional.support.FakeRedisServer;
import com.intentplatform.intentcontrollerms.functional.support.RedisCacheFunctionalTestBase;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * RED for OpenSpec {@code cache-refresh-at-lifecycle} task 2.4 (ic-ms; ADR-019 rule 12; IC-AC-016):
 * clear on recovery. When the {@code ic-ms-redis-cache} breaker goes from HALF_OPEN back to CLOSED
 * each pod clears its own entries once, in both caches, with SCAN patterns only under its own key
 * prefix ({@code <namespace>:ic-ms-single-resource::} and {@code <namespace>:ic-ms-list::}). The
 * clear is fail-open and a failed one is counted in {@code ic_ms_cache_invalidation_failure_count}.
 * This stops a termination or submission that happened while the breaker was open from leaving a
 * superseded entry served as current after Redis recovers. It mirrors id-ms {@code
 * RedisCacheBreakerRecoveryClearFunctionalTest}.
 *
 * <p>The open-state wait is shortened to 1 second so the recovery can be observed without a long
 * wait. A clear is observed through the fake Redis' SCAN log; {@code FakeRedisServer#clearCountFor}
 * counts the SCANs under a cache name.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iccacherecoveryclear;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.external.redis.enabled=true",
      "intent.external.redis.host=127.0.0.1",
      "intent.external.redis.namespace=intent",
      "intent.external.redis.connect-timeout=500ms",
      "intent.external.redis.command-timeout=200ms",
      "resilience4j.circuitbreaker.instances.ic-ms-redis-cache.wait-duration-in-open-state=1s"
    })
class RedisCacheBreakerRecoveryClearFunctionalTest extends RedisCacheFunctionalTestBase {

  private static final String INVALIDATION_FAILURES = "ic_ms_cache_invalidation_failure_count";
  private static final List<String> OWN_PREFIXES =
      List.of("intent:" + SINGLE_CACHE + "::", "intent:" + LIST_CACHE + "::");
  private static final List<String> FOREIGN_KEYS =
      List.of(
          "intent:id-ms-list::planted",
          "intent:id-ms-single-resource::planted",
          "other:ic-ms-list::planted");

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

  @Test
  @DisplayName(
      "ADR-019 rule 12: exactly one SCAN clear of each ic-ms cache on close, under its own prefix"
          + " only, and a termination during the outage is not served as live afterwards")
  void aTerminationDuringTheOutageIsNotServedAsLiveAfterTheBreakerCloses() throws Exception {
    String id = cacheTheIntentWhileRedisIsHealthy();
    CircuitBreaker breaker = openTheBreaker(id);

    ResponseEntity<String> terminated = terminateOverHttp(id);
    assertThat(terminated.getStatusCode().value()).as("the write while open").isEqualTo(202);
    assertThat(hasKey(intentKey(id)))
        .as("the superseded Draft entry is still in Redis because the removal was skipped")
        .isTrue();

    redis().setMode(FakeRedisServer.Mode.HEALTHY);
    waitOutTheOpenState();
    long singleBefore = redis().clearCountFor(SINGLE_CACHE);
    long listBefore = redis().clearCountFor(LIST_CACHE);
    probeUntil(breaker, CircuitBreaker.State.CLOSED, id);
    assertThat(breaker.getState())
        .as("successful half-open probes close the breaker")
        .isEqualTo(CircuitBreaker.State.CLOSED);

    awaitUntil(
        () ->
            redis().clearCountFor(SINGLE_CACHE) > singleBefore
                && redis().clearCountFor(LIST_CACHE) > listBefore);
    assertThat(redis().clearCountFor(SINGLE_CACHE) - singleBefore)
        .as(
            "SCAN clears of the single-resource cache on close (patterns: %s)",
            redis().scanPatterns())
        .isEqualTo(1);
    assertThat(redis().clearCountFor(LIST_CACHE) - listBefore)
        .as("SCAN clears of the list cache on close (patterns: %s)", redis().scanPatterns())
        .isEqualTo(1);
    assertThat(redis().scanPatterns())
        .as("a clear scans only under the ic-ms cache names of this namespace")
        .isNotEmpty()
        .allSatisfy(
            pattern ->
                assertThat(OWN_PREFIXES)
                    .anySatisfy(prefix -> assertThat(pattern).startsWith(prefix)));
    assertThat(redis().keysContaining("planted"))
        .as("keys under another service's cache name or another namespace survive")
        .containsExactlyInAnyOrderElementsOf(FOREIGN_KEYS);
    ResponseEntity<String> current = get(INTENT_BASE + "/" + id);
    assertThat(current.getStatusCode().value()).isEqualTo(200);
    assertThat(json(current).path("lifecycleStatus").asText())
        .as("the status served after recovery (the Draft entry is gone)")
        .isEqualTo("Terminated");
  }

  @Test
  @DisplayName(
      "ADR-019 rule 12: a failing recovery clear surfaces to no caller and is counted as an"
          + " invalidation failure")
  void aFailingRecoveryClearIsFailOpenAndCounted() throws Exception {
    String id = cacheTheIntentWhileRedisIsHealthy();
    CircuitBreaker breaker = openTheBreaker(id);
    // Reads and write-backs recover, but every clear command is refused by Redis.
    redis().setMode(FakeRedisServer.Mode.CLEAR_ERROR);
    waitOutTheOpenState();
    double before = countOrZero(INVALIDATION_FAILURES);
    int logMark = logMark();

    probeUntil(breaker, CircuitBreaker.State.CLOSED, id);

    assertThat(breaker.getState())
        .as("the breaker still closes: successful reads are what close it")
        .isEqualTo(CircuitBreaker.State.CLOSED);
    awaitUntil(() -> countOrZero(INVALIDATION_FAILURES) - before >= 1.0);
    assertThat(count(INVALIDATION_FAILURES) - before)
        .as(INVALIDATION_FAILURES + " increment for the failed clear")
        .isGreaterThanOrEqualTo(1.0);
    assertThat(cacheWarningsSince(logMark))
        .as("a backend failure of the recovery clear is counted, not logged")
        .isEmpty();
    assertThat(get(INTENT_BASE + "/" + id).getStatusCode().value())
        .as("reads still answer")
        .isEqualTo(200);
  }

  @Test
  @DisplayName(
      "guard (passes today): no recovery clear when the half-open probes fail and the breaker"
          + " re-opens")
  void noRecoveryClearWhenTheBreakerReopens() throws Exception {
    String id = cacheTheIntentWhileRedisIsHealthy();
    CircuitBreaker breaker = openTheBreaker(id);
    waitOutTheOpenState();
    long clearsBefore = redis().clearCountFor(SINGLE_CACHE) + redis().clearCountFor(LIST_CACHE);

    probeUntil(breaker, CircuitBreaker.State.OPEN, id);
    pause(Duration.ofMillis(600));

    assertThat(breaker.getState())
        .as("failing probes re-open the breaker")
        .isEqualTo(CircuitBreaker.State.OPEN);
    assertThat(redis().clearCountFor(SINGLE_CACHE) + redis().clearCountFor(LIST_CACHE))
        .as("no cache clear is issued for a re-open")
        .isEqualTo(clearsBefore);
  }

  // ---- helpers --------------------------------------------------------------------------------

  /** A draft whose entry and a list entry are cached, with other services' keys planted. */
  private String cacheTheIntentWhileRedisIsHealthy() throws Exception {
    String id = createDraftOverHttp();
    get(INTENT_BASE + "/" + id);
    get(INTENT_BASE);
    assertThat(hasKey(intentKey(id))).as("set-up: the cached entry").isTrue();
    for (String key : FOREIGN_KEYS) {
      plantKey(key, "planted");
    }
    breakerRegistry.find(BREAKER_NAME).ifPresent(CircuitBreaker::reset);
    redis().resetCommandHistory();
    return id;
  }

  private CircuitBreaker openTheBreaker(String intentId) {
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, intentId);
    CircuitBreaker breaker =
        redisBreaker().orElseThrow(() -> new AssertionError("no breaker named " + BREAKER_NAME));
    assertThat(breaker.getState())
        .as("the outage opened the breaker")
        .isEqualTo(CircuitBreaker.State.OPEN);
    return breaker;
  }

  private void waitOutTheOpenState() {
    pause(Duration.ofMillis(1400));
  }

  /** Reads the intent, one half-open probe at a time, until the breaker is in the given state. */
  private void probeUntil(CircuitBreaker breaker, CircuitBreaker.State target, String intentId) {
    for (int probe = 0; probe < 8 && breaker.getState() != target; probe++) {
      get(INTENT_BASE + "/" + intentId);
    }
  }

  private static boolean awaitUntil(BooleanSupplier condition) {
    try {
      Awaitility.await()
          .atMost(Duration.ofSeconds(3))
          .pollInterval(Duration.ofMillis(20))
          .until(condition::getAsBoolean);
      return true;
    } catch (org.awaitility.core.ConditionTimeoutException timeout) {
      return false;
    }
  }

  private static void pause(Duration duration) {
    Awaitility.await().pollDelay(duration).atMost(duration.plusSeconds(5)).until(() -> true);
  }
}

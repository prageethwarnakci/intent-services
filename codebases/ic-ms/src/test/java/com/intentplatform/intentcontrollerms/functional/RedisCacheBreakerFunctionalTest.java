package com.intentplatform.intentcontrollerms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentcontrollerms.functional.support.FakeRedisServer;
import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.functional.support.RedisCacheFunctionalTestBase;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * RED for OpenSpec {@code cache-refresh-at-lifecycle} task 2.2 (ic-ms): every cache call goes
 * behind the Resilience4j breaker {@code ic-ms-redis-cache}, so a failing Redis opens the breaker,
 * reads still return 200 from the database, no command reaches Redis while it is open, and
 * readiness stays healthy (the cache is a copy, never a hard dependency). Mirrors id-ms {@code
 * RedisCacheBreakerOpenBehaviourFunctionalTest}; the breaker is observed only through the registry,
 * the fake Redis command log and HTTP.
 *
 * <p>The Redis is broken with the server-error mode (connection stays up), so the shared context is
 * not disturbed by Lettuce reconnect back-off. The governed 30 second open-state wait from the main
 * {@code application.yml} is kept, so the breaker stays OPEN for a whole test.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iccachebreaker;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.external.redis.enabled=true",
      "intent.external.redis.host=127.0.0.1",
      "intent.external.redis.namespace=intent",
      "intent.external.redis.connect-timeout=500ms",
      "intent.external.redis.command-timeout=200ms"
    })
class RedisCacheBreakerFunctionalTest extends RedisCacheFunctionalTestBase {

  private static final FakeRedisServer REDIS = FakeRedisServer.start();

  @DynamicPropertySource
  static void redisPort(DynamicPropertyRegistry registry) {
    registry.add("intent.external.redis.port", REDIS::port);
  }

  @AfterAll
  static void stopRedis() {
    REDIS.close();
  }

  @AfterEach
  void redisHealthyAgain() {
    REDIS.setMode(FakeRedisServer.Mode.HEALTHY);
  }

  @Override
  protected FakeRedisServer redis() {
    return REDIS;
  }

  private String intentId;
  private String reportId;

  private void seedRows() {
    intentId = seedIntent("INT-CB", "Breaker");
    reportId = seedReport(intentId);
  }

  private ResponseEntity<String> read(String route, boolean noCache) {
    String path =
        switch (route) {
          case "intent" -> INTENT_BASE + "/" + intentId;
          case "intent list" -> INTENT_BASE;
          case "report" -> INTENT_BASE + "/" + intentId + "/intentReport/" + reportId;
          case "report list" -> INTENT_BASE + "/" + intentId + "/intentReport";
          default -> throw new IllegalArgumentException(route);
        };
    return get(path, FunctionalTestJwtSupport.devopsToken(), noCache);
  }

  /** Breaks Redis and drives reads on the route until the breaker reports OPEN (or gives up). */
  private void breakRedisUntilBreakerOpens(String route) {
    redis().setMode(FakeRedisServer.Mode.SERVER_ERROR);
    for (int attempt = 0; attempt < 40 && !redisBreakerIs(CircuitBreaker.State.OPEN); attempt++) {
      read(route, false);
    }
  }

  @Test
  @DisplayName("the ic-ms-redis-cache breaker is registered once the cache is in use")
  void theRedisCacheBreakerIsRegistered() {
    seedRows();

    read("intent", false);

    assertThat(redisBreaker())
        .as(
            "breaker %s is in the registry; registered: %s",
            BREAKER_NAME,
            breakerRegistry.getAllCircuitBreakers().stream().map(CircuitBreaker::getName).toList())
        .isPresent();
  }

  @ParameterizedTest(
      name = "backend failures on {0} reads open the breaker and reads still return 200")
  @ValueSource(strings = {"intent", "intent list", "report", "report list"})
  @DisplayName("backend failures open the breaker and every read still returns 200")
  void backendFailuresOpenTheBreakerAndReadsStillReturn200(String route) {
    seedRows();
    redis().setMode(FakeRedisServer.Mode.SERVER_ERROR);

    for (int attempt = 0; attempt < 40 && !redisBreakerIs(CircuitBreaker.State.OPEN); attempt++) {
      assertThat(read(route, false).getStatusCode().value())
          .as("%s read %d with Redis failing", route, attempt)
          .isEqualTo(200);
    }

    assertThat(redisBreakerIs(CircuitBreaker.State.OPEN))
        .as(
            "breaker %s is OPEN after repeated %s reads against a failing Redis",
            BREAKER_NAME, route)
        .isTrue();
    assertThat(read(route, false).getStatusCode().value())
        .as("a %s read while the breaker is OPEN is served from the database", route)
        .isEqualTo(200);
  }

  @Test
  @DisplayName("while the breaker is OPEN no command reaches Redis, with or without no-cache")
  void whileTheBreakerIsOpenNoCommandReachesRedis() {
    seedRows();
    breakRedisUntilBreakerOpens("intent");
    // Without this the assertions below would pass vacuously: today nothing reaches Redis at all.
    assertThat(redisBreakerIs(CircuitBreaker.State.OPEN))
        .as("breaker %s is OPEN for this check to mean anything", BREAKER_NAME)
        .isTrue();
    int commandsBefore = redis().dataCommandCount();

    for (String route : new String[] {"intent", "intent list", "report", "report list"}) {
      assertThat(read(route, false).getStatusCode().value()).as("%s", route).isEqualTo(200);
      assertThat(read(route, true).getStatusCode().value()).as("%s no-cache", route).isEqualTo(200);
    }

    assertThat(redis().dataCommandCount() - commandsBefore)
        .as("Redis commands received while the breaker is open (no network call)")
        .isZero();
  }

  @Test
  @DisplayName("/ready stays healthy while the breaker is OPEN")
  void readinessStaysHealthyWhileTheBreakerIsOpen() {
    seedRows();
    breakRedisUntilBreakerOpens("intent");

    ResponseEntity<String> ready =
        restTemplate.exchange("/ready", HttpMethod.GET, null, String.class);
    ResponseEntity<String> health =
        restTemplate.exchange("/health", HttpMethod.GET, null, String.class);

    assertThat(redisBreakerIs(CircuitBreaker.State.OPEN))
        .as("breaker %s is OPEN for this check to mean anything", BREAKER_NAME)
        .isTrue();
    assertThat(ready.getStatusCode().value()).as("/ready").isEqualTo(200);
    assertThat(health.getStatusCode().value()).as("/health").isEqualTo(200);
  }
}

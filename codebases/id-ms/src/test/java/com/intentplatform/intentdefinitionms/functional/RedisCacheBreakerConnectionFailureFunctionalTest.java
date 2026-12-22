package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FakeRedisServer;
import com.intentplatform.intentdefinitionms.functional.support.RedisCacheBreakerFunctionalTestBase;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * ID-AC-022: a cache-backend <em>connection failure</em> (the server drops every connection) counts
 * toward opening the {@code id-ms-redis-cache} breaker, and once open the service stops attempting
 * to reach Redis.
 *
 * <p>Kept in its own class, and therefore its own application context and fake Redis, because a
 * dropped connection sends Lettuce into reconnect back-off, which would make a later test in a
 * shared context flaky. No recovery is asserted here; recovery is covered with the failure modes
 * that leave the connection intact in {@code RedisCacheBreakerLifecycleFunctionalTest}.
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
class RedisCacheBreakerConnectionFailureFunctionalTest extends RedisCacheBreakerFunctionalTestBase {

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
      "ID-AC-022: connection failures open the breaker and stop cache calls reaching Redis")
  void connectionFailuresOpenTheBreakerAndCacheCallsAreShortCircuited() {
    ActivatedSpecification specification = createActiveSpecification(uniqueSpecKey("cb-conn"));
    getSpecification(specification.specId(), false);
    Awaitility.await()
        .atMost(Duration.ofSeconds(3))
        .until(() -> !redis().keysContaining("id|" + specification.specId()).isEmpty());
    requireRedisBreaker().reset();

    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.DROP_CONNECTIONS, specification.specId());

    assertThat(redisBreakerIs(CircuitBreaker.State.OPEN))
        .as("connection failures open breaker %s", BREAKER_NAME)
        .isTrue();
    int commandsWhileOpen = redis().dataCommandCount();
    for (int call = 0; call < 5; call++) {
      assertNormalOk(getSpecification(specification.specId(), false));
      assertNormalOk(listSpecifications(true));
    }
    assertThat(redis().dataCommandCount())
        .as("Redis commands received while the breaker is OPEN")
        .isEqualTo(commandsWhileOpen);
  }
}

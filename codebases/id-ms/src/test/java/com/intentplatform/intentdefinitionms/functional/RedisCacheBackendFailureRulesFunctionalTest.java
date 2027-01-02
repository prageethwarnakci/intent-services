package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FakeRedisServer;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.RedisCacheBreakerFunctionalTestBase;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * ID-AC-022: genuine cache-backend failures keep their existing rules (id-ms specification §3.12)
 * while the {@code id-ms-redis-cache} breaker is CLOSED, and the breaker must not change them:
 *
 * <ul>
 *   <li>a read failure is recorded in {@code id_ms_cache_read_failure_count} <em>and</em> logged at
 *       WARN, and the request is served from the database;
 *   <li>a write-back failure is recorded in {@code id_ms_cache_write_failure_count} and is not
 *       logged;
 *   <li>a write makes no cache call, so a Redis that refuses clears cannot fail it (the failing
 *       recovery clear is covered by {@code RedisCacheBreakerRecoveryClearFunctionalTest}).
 * </ul>
 *
 * <p>These run against the real Lettuce and Spring Data Redis stack on a {@link FakeRedisServer}
 * that answers with server errors. Only a handful of calls are made per test, well under the
 * governed minimum of 10, so the breaker stays closed and none of this is short-circuiting.
 *
 * <p>The write-back and invalidation rules depend on the cache writer being configured for
 * immediate writes: Spring Data Redis 4.x performs {@code put} and {@code clear} fire-and-forget by
 * default, so a server error would never reach {@code IntentSpecificationReadCache} and would not
 * be counted. Immediate writes make those failures observable, which the breaker also needs (they
 * "count as breaker failures" in §3.12).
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
class RedisCacheBackendFailureRulesFunctionalTest extends RedisCacheBreakerFunctionalTestBase {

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
      "ID-AC-022: a genuine read failure is a metric and a WARN log and falls back to the database")
  void genuineReadFailureIsRecordedLoggedAndServedFromTheDatabase() {
    ActivatedSpecification specification = createActiveSpecification(uniqueSpecKey("cb-rule-read"));
    redis().setMode(FakeRedisServer.Mode.SERVER_ERROR);
    CacheMetrics before = cacheMetrics();
    int logMark = logMark();

    ResponseEntity<String> response = getSpecification(specification.specId(), false);

    CacheMetrics delta = cacheMetrics().minus(before);
    assertThat(response.getStatusCode().value()).isEqualTo(200);
    assertThat(delta.readFailure()).as("read-failure metric").isEqualTo(1.0);
    assertThat(delta.bypass()).as("a call that reached Redis is not a bypass").isZero();
    assertThat(cacheWarningsSince(logMark))
        .as("a genuine read failure is logged with its cause")
        .isNotEmpty();
    assertThat(redisBreakerIs(CircuitBreaker.State.CLOSED))
        .as("one failure does not open the breaker")
        .isTrue();
  }

  @Test
  @DisplayName("ID-AC-022: a genuine write-back failure is a metric only, not logged")
  void genuineWriteBackFailureIsRecordedButNotLogged() {
    ActivatedSpecification specification =
        createActiveSpecification(uniqueSpecKey("cb-rule-write"));
    // Activation refreshes its own entries (ADR-019 rule 2): empty the cache so the read below is
    // the miss whose write-back is refused.
    redis().reset();
    redis().setMode(FakeRedisServer.Mode.WRITE_ERROR);
    CacheMetrics before = cacheMetrics();
    int logMark = logMark();

    // Cache miss: the lookup succeeds against Redis, the write-back is refused by it.
    ResponseEntity<String> response = getSpecification(specification.specId(), false);

    assertThat(response.getStatusCode().value())
        .as("the response compiled from the database is still returned")
        .isEqualTo(200);
    Awaitility.await()
        .atMost(Duration.ofSeconds(3))
        .untilAsserted(
            () ->
                assertThat(cacheMetrics().minus(before).writeFailure())
                    .as("id_ms_cache_write_failure_count increment")
                    .isEqualTo(1.0));
    assertThat(cacheMetrics().minus(before).readFailure()).as("read-failure metric").isZero();
    assertThat(cacheWarningsSince(logMark)).as("a genuine write failure is not logged").isEmpty();
  }

  @Test
  @DisplayName(
      "ID-AC-022: an activation whose list removal Redis refuses still succeeds; the failed removal"
          + " is counted as an invalidation failure and not logged")
  void anActivationWhoseListRemovalRedisRefusesStillSucceedsAndIsCounted() {
    String specKey = uniqueSpecKey("cb-rule-inval");
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    redis().setMode(FakeRedisServer.Mode.CLEAR_ERROR);
    redis().resetCommandHistory();
    CacheMetrics before = cacheMetrics();
    int logMark = logMark();

    // §3.12 Failure: the write succeeds whatever the cache does. An activation is a lifecycle
    // moment: it refreshes the entries, then removes the cached lists, and this Redis refuses the
    // removal.
    ActivatedSpecification activated =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(), draft.draftId(), draft.etag(), specKey);

    assertThat(activated.version())
        .as("the committed write is returned normally")
        .isEqualTo(storedVersionOf(draft.draftId()));
    assertThat(cacheMetrics().minus(before).invalidationFailure())
        .as("id_ms_cache_invalidation_failure_count: the refused list removal")
        .isGreaterThanOrEqualTo(1.0);
    assertThat(cacheWarningsSince(logMark)).as("a failed removal is counted, not logged").isEmpty();
  }
}

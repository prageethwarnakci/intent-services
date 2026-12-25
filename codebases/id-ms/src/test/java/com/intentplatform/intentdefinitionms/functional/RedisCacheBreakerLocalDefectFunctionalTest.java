package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;

import com.fasterxml.jackson.core.JsonGenerationException;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.functional.support.FakeRedisServer;
import com.intentplatform.intentdefinitionms.functional.support.RedisCacheBreakerFunctionalTestBase;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * ID-AC-022: a local defect (a codec/serialisation error while building the cache entry) is not a
 * cache-backend failure. It must not count toward opening the {@code id-ms-redis-cache} breaker,
 * must still be logged at ERROR with its cause, and must not be recorded in the cache-backend
 * write-failure metric. Redis itself stays healthy throughout, so any failure the breaker sees is
 * the local defect being misclassified.
 *
 * <p>The defect is injected the way {@code IntentSpecificationReadCacheTest} injects it: the {@link
 * ObjectMapper} that serialises the cache payload throws a {@link JsonGenerationException}. Only
 * serialisation of a cache entry (an object with both {@code body} and {@code etag}) is affected,
 * so response writing and everything else keeps working.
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
class RedisCacheBreakerLocalDefectFunctionalTest extends RedisCacheBreakerFunctionalTestBase {

  /** Comfortably more than the governed 20-call window, so a misclassification must open it. */
  private static final int DEFECTIVE_WRITE_BACKS = 30;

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

  @MockitoSpyBean private ObjectMapper objectMapper;

  @Test
  @DisplayName(
      "ID-AC-022: repeated local codec defects never open the breaker and are logged at ERROR")
  void localCodecDefectsDoNotCountTowardOpeningTheBreaker() throws Exception {
    ActivatedSpecification specification = createActiveSpecification(uniqueSpecKey("cb-defect"));
    // Activation refreshed the entries (ADR-019 rule 2); empty the cache so every read below is
    // the miss whose write-back is defective.
    redis().reset();
    CircuitBreaker breaker = requireRedisBreaker();
    breaker.reset();
    doThrow(new JsonGenerationException("codec defect", (JsonGenerator) null))
        .when(objectMapper)
        .writeValueAsString(
            argThat(
                node ->
                    node instanceof ObjectNode entry && entry.has("body") && entry.has("etag")));
    CacheMetrics before = cacheMetrics();
    int logMark = logMark();

    // Every request is a cache miss (the entry can never be written), then a defective write-back.
    for (int request = 0; request < DEFECTIVE_WRITE_BACKS; request++) {
      ResponseEntity<String> response = getSpecification(specification.specId(), false);
      assertThat(response.getStatusCode().value())
          .as("the response was compiled from the database, the defect must not reach the caller")
          .isEqualTo(200);
    }

    CacheMetrics delta = cacheMetrics().minus(before);
    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(breaker.getState())
              .as("local defects must not open %s", BREAKER_NAME)
              .isEqualTo(CircuitBreaker.State.CLOSED);
          softly
              .assertThat(breaker.getMetrics().getNumberOfFailedCalls())
              .as("failed calls recorded by the breaker for local defects")
              .isZero();
          softly
              .assertThat(delta.writeFailure())
              .as("id_ms_cache_write_failure_count is reserved for genuine backend failures")
              .isZero();
          softly
              .assertThat(cacheErrorsSince(logMark))
              .as("each local defect is still logged at ERROR")
              .hasSizeGreaterThanOrEqualTo(DEFECTIVE_WRITE_BACKS);
          softly
              .assertThat(redis().commandCount("GET"))
              .as("cache lookups still reached the healthy Redis")
              .isGreaterThanOrEqualTo(DEFECTIVE_WRITE_BACKS);
        });
  }
}

package com.intentplatform.intentcontrollerms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doThrow;

import com.intentplatform.intentcontrollerms.functional.support.FakeRedisServer;
import com.intentplatform.intentcontrollerms.functional.support.RedisCacheFunctionalTestBase;
import com.intentplatform.intentcontrollerms.persistence.IntentEventPublisher;
import com.intentplatform.intentcontrollerms.persistence.IntentQueryService;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * RED for OpenSpec {@code cache-refresh-at-lifecycle} task 2.4 (ic-ms; ADR-019 rules 9 to 11 and
 * 14; IC-AC-016): failure handling of the lifecycle refresh. A refresh whose source read fails
 * removes the entry and is counted; a lifecycle moment while the {@code ic-ms-redis-cache} breaker
 * is open makes no Redis call and counts every skipped step; a failed entry removal is counted and
 * not logged; a failed read, write and list removal are counted. In every case the write succeeds
 * and its response is unchanged.
 *
 * <p>Counter names, no tags: {@code ic_ms_cache_refresh_source_failure_count} (a refresh's source
 * read failed), {@code ic_ms_cache_eviction_failure_count} (an entry removal failed), {@code
 * ic_ms_cache_read_failure_count}, {@code ic_ms_cache_write_failure_count}, {@code
 * ic_ms_cache_invalidation_failure_count} (a failed or skipped list removal or recovery clear) and
 * {@code ic_ms_cache_bypass_count} (a read or write skipped while the breaker is open). Nothing is
 * asserted about a client {@code no-cache} read and the bypass counter (decided: it is not
 * counted), and a skipped entry removal while the breaker is open is not asserted either (IC-AC-016
 * names only bypass and invalidation failure for the open breaker).
 *
 * <p>The refresh must go through {@link IntentQueryService#getIntent} with {@code bypassCache}
 * true, the read a {@code no-cache} request runs; the tests make that read fail with a spy.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iccacherefreshfailure;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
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
class RedisCacheLifecycleRefreshFailureFunctionalTest extends RedisCacheFunctionalTestBase {

  private static final String SOURCE_FAILURES = "ic_ms_cache_refresh_source_failure_count";
  private static final String EVICTION_FAILURES = "ic_ms_cache_eviction_failure_count";
  private static final String READ_FAILURES = "ic_ms_cache_read_failure_count";
  private static final String WRITE_FAILURES = "ic_ms_cache_write_failure_count";
  private static final String INVALIDATION_FAILURES = "ic_ms_cache_invalidation_failure_count";
  private static final String BYPASSES = "ic_ms_cache_bypass_count";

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

  @MockitoSpyBean private IntentQueryService queryService;
  @MockitoSpyBean private IntentEventPublisher eventPublisher;

  // ---- the source read of a refresh fails -----------------------------------------------------

  @Test
  @DisplayName(
      "ADR-019 rule 9: a submission whose refresh read fails removes the entry, counts the failure"
          + " and answers as before")
  void aFailedSourceReadDuringSubmissionRemovesTheEntryAndIsCounted() throws Exception {
    String id = createDraftOverHttp();
    plantStaleEntry(id);
    double before = countOrZero(SOURCE_FAILURES);
    makeTheRefreshReadFail();

    ResponseEntity<String> response = submitByPutOverHttp(id);

    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(response.getStatusCode().value())
              .as("the response is unchanged")
              .isEqualTo(200);
          softly.assertThat(response.getBody()).contains("\"lifecycleStatus\":\"Acknowledged\"");
          softly
              .assertThat(hasKey(intentKey(id)))
              .as("the entry after a refresh whose source read failed")
              .isFalse();
          softly
              .assertThat(count(SOURCE_FAILURES) - before)
              .as(SOURCE_FAILURES + " increment")
              .isGreaterThanOrEqualTo(1.0);
        });
  }

  @Test
  @DisplayName(
      "ADR-019 rule 9: a termination whose refresh read fails removes the entry, counts the failure"
          + " and answers as before")
  void aFailedSourceReadDuringTerminationRemovesTheEntryAndIsCounted() throws Exception {
    String id = createDraftOverHttp();
    plantStaleEntry(id);
    double before = countOrZero(SOURCE_FAILURES);
    makeTheRefreshReadFail();

    ResponseEntity<String> response = terminateOverHttp(id);

    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(response.getStatusCode().value())
              .as("the response is unchanged")
              .isEqualTo(202);
          softly.assertThat(response.getBody()).contains("\"lifecycleStatus\":\"Terminated\"");
          softly
              .assertThat(hasKey(intentKey(id)))
              .as("the entry after a refresh whose source read failed")
              .isFalse();
          softly
              .assertThat(count(SOURCE_FAILURES) - before)
              .as(SOURCE_FAILURES + " increment")
              .isGreaterThanOrEqualTo(1.0);
        });
  }

  // ---- the breaker is open at a lifecycle moment ----------------------------------------------

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"submission", "termination"})
  @DisplayName(
      "ADR-019 rule 10, IC-AC-016: with the breaker open a lifecycle moment succeeds, makes no"
          + " Redis call, counts the skipped refresh store as a bypass and the skipped list removal"
          + " as an invalidation failure, and logs nothing")
  void aLifecycleMomentWhileTheBreakerIsOpenSkipsAndCounts(String moment) throws Exception {
    String reader = seedIntent("INT-RF-R", "Reader");
    String id = createDraftOverHttp();
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, reader);
    assertThat(redisBreakerIs(CircuitBreaker.State.OPEN)).as("set-up: breaker open").isTrue();
    int commandsBefore = redis().dataCommandCount();
    double bypassBefore = countOrZero(BYPASSES);
    double invalidationBefore = countOrZero(INVALIDATION_FAILURES);
    int logMark = logMark();

    ResponseEntity<String> response =
        "submission".equals(moment) ? submitByPutOverHttp(id) : terminateOverHttp(id);

    int expectedStatus = "submission".equals(moment) ? 200 : 202;
    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(response.getStatusCode().value())
              .as("the write")
              .isEqualTo(expectedStatus);
          softly
              .assertThat(redis().dataCommandCount() - commandsBefore)
              .as("Redis commands received while the breaker is open")
              .isZero();
          softly
              .assertThat(count(BYPASSES) - bypassBefore)
              .as(BYPASSES + ": the skipped refresh store")
              .isGreaterThanOrEqualTo(1.0);
          softly
              .assertThat(count(INVALIDATION_FAILURES) - invalidationBefore)
              .as(INVALIDATION_FAILURES + ": the skipped list removal")
              .isGreaterThanOrEqualTo(1.0);
          softly
              .assertThat(cacheWarningsSince(logMark))
              .as("no WARN or ERROR log about the cache or the breaker")
              .isEmpty();
        });
  }

  // ---- failed removal, read, write and list removal are counted -------------------------

  @Test
  @DisplayName(
      "ADR-019 rule 11: a failed entry removal is counted, not logged, and the write succeeds")
  void aFailedEntryRemovalIsCountedNotLoggedAndTheWriteSucceeds() throws Exception {
    String id = createDraftOverHttp();
    plantStaleEntry(id);
    double before = countOrZero(EVICTION_FAILURES);
    int logMark = logMark();
    redis().setMode(FakeRedisServer.Mode.CLEAR_ERROR);
    makeTheRefreshReadFail();

    ResponseEntity<String> response = terminateOverHttp(id);

    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(response.getStatusCode().value())
              .as("the termination succeeds")
              .isEqualTo(202);
          softly
              .assertThat(count(EVICTION_FAILURES) - before)
              .as(EVICTION_FAILURES + " increment")
              .isGreaterThanOrEqualTo(1.0);
          softly
              .assertThat(cacheWarningsSince(logMark))
              .as("a failed removal is counted, not logged")
              .isEmpty();
        });
  }

  @Test
  @DisplayName("ADR-019 rule 14: a failed cache read is counted and the read still answers 200")
  void aFailedCacheReadIsCounted() {
    String id = seedIntent("INT-RF-A", "Alpha");
    double before = countOrZero(READ_FAILURES);
    redis().setMode(FakeRedisServer.Mode.SERVER_ERROR);

    ResponseEntity<String> response = get(INTENT_BASE + "/" + id);

    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(response.getStatusCode().value()).as("the read").isEqualTo(200);
          softly
              .assertThat(count(READ_FAILURES) - before)
              .as(READ_FAILURES + " increment")
              .isGreaterThanOrEqualTo(1.0);
        });
  }

  @Test
  @DisplayName("ADR-019 rule 14: a failed cache write is counted and the read still answers 200")
  void aFailedCacheWriteIsCounted() {
    String id = seedIntent("INT-RF-B", "Bravo");
    double before = countOrZero(WRITE_FAILURES);
    redis().setMode(FakeRedisServer.Mode.WRITE_ERROR);

    ResponseEntity<String> response = get(INTENT_BASE + "/" + id);

    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(response.getStatusCode().value()).as("the read").isEqualTo(200);
          softly
              .assertThat(count(WRITE_FAILURES) - before)
              .as(WRITE_FAILURES + " increment")
              .isGreaterThanOrEqualTo(1.0);
        });
  }

  @Test
  @DisplayName(
      "ADR-019 rule 14: a failed list removal at termination is counted and the termination"
          + " answers 202")
  void aFailedListRemovalAtTerminationIsCounted() throws Exception {
    String id = createDraftOverHttp();
    get(INTENT_BASE);
    double before = countOrZero(INVALIDATION_FAILURES);
    redis().setMode(FakeRedisServer.Mode.CLEAR_ERROR);

    ResponseEntity<String> response = terminateOverHttp(id);

    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(response.getStatusCode().value()).as("the write").isEqualTo(202);
          softly
              .assertThat(count(INVALIDATION_FAILURES) - before)
              .as(INVALIDATION_FAILURES + " increment")
              .isGreaterThanOrEqualTo(1.0);
        });
  }

  // ---- a failed transaction does no cache work ------------------------------------------------

  @Test
  @DisplayName(
      "guard (passes today): a submission whose transaction fails does no cache work and leaves"
          + " the cached Draft entry and the lists in place")
  void aFailedTransactionDoesNoCacheWork() throws Exception {
    String id = createDraftOverHttp();
    get(INTENT_BASE + "/" + id);
    get(INTENT_BASE);
    assertThat(hasKey(intentKey(id))).as("set-up: the cached entry").isTrue();
    redis().resetCommandHistory();
    stubSpecification();
    doThrow(new IllegalStateException("simulated outbox write failure"))
        .when(eventPublisher)
        .publishIntentValidatedEvent(any(), any(), any(), any(), any());

    ResponseEntity<String> response = submitByPutOverHttp(id);

    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(response.getStatusCode().is2xxSuccessful())
              .as("the failed write is an error response: %s", response)
              .isFalse();
          softly
              .assertThat(redis().dataCommandNames())
              .as("Redis commands after a rolled back write")
              .isEmpty();
          softly.assertThat(hasKey(intentKey(id))).as("the cached entry stays").isTrue();
          softly
              .assertThat(entryBody(intentKey(id)).path("lifecycleStatus").asText())
              .as("and still describes the Draft")
              .isEqualTo("Draft");
          softly
              .assertThat(redis().keysContaining(INTENT_LIST_KEYS))
              .as("the lists stay")
              .hasSize(1);
        });
  }

  // ---- helpers --------------------------------------------------------------------------------

  /** Puts an entry named STALE under the intent's key, as if left by an earlier read. */
  private void plantStaleEntry(String intentId) {
    plantKey(
        intentKey(intentId),
        "{\"body\":{\"id\":\""
            + intentId
            + "\",\"name\":\"STALE\",\"lifecycleStatus\":\"Draft\"},\"etag\":\"stale\"}");
  }

  /** Makes the {@code no-cache} read of an intent, the read a refresh runs, fail. */
  private void makeTheRefreshReadFail() {
    doThrow(new DataAccessResourceFailureException("Functional test: source read fails"))
        .when(queryService)
        .getIntent(any(), any(), anyBoolean());
  }
}

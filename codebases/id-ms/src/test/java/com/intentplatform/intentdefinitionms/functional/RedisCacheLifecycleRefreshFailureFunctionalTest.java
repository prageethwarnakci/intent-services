package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

import com.intentplatform.intentdefinitionms.functional.support.FakeRedisServer;
import com.intentplatform.intentdefinitionms.functional.support.LifecycleRefreshFunctionalTestBase;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationViewService;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.search.MeterNotFoundException;
import java.util.function.Supplier;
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
 * Failure handling of the lifecycle refresh (OpenSpec change {@code cache-refresh-at-lifecycle},
 * task 1.4; ADR-019 rules 9 to 11 and 14; ID-AC-022): a refresh whose source read fails, a
 * lifecycle moment while the {@code id-ms-redis-cache} breaker is open, and a failed entry removal.
 * In every case the write succeeds and its response is unchanged.
 *
 * <p>Expected counters (names as in {@code IdMsMetricsService}): {@code
 * id_ms_cache_refresh_source_failure_count} (a refresh's source read failed) and {@code
 * id_ms_cache_eviction_failure_count} (an entry removal failed). While the breaker is open the
 * skipped refresh store counts as {@code id_ms_cache_bypass_count} and the skipped list removal as
 * {@code id_ms_cache_invalidation_failure_count}.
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
class RedisCacheLifecycleRefreshFailureFunctionalTest extends LifecycleRefreshFunctionalTestBase {

  private static final String SOURCE_FAILURES = "id_ms_cache_refresh_source_failure_count";
  private static final String EVICTION_FAILURES = "id_ms_cache_eviction_failure_count";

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

  // ---- B: the source read of a refresh fails --------------------------------------------------

  @Test
  @DisplayName(
      "ADR-019 rule 9: activation whose refresh reads fail removes every entry it would refresh,"
          + " counts the failures, and answers as before")
  void failedSourceReadsDuringActivationRemoveTheEntriesAndAreCounted() {
    String specKey = uniqueSpecKey("srcfail-act");
    CreatedDraft previous = createGovernedDraft(specKey);
    activate(previous, specKey, false);
    CreatedDraft next = createGovernedDraft(specKey);
    String specId = previous.specId();
    String nextStored = storedVersionOf(next.draftId());
    String[] shapes = {
      "id|" + specId + "|",
      "id|" + specId + "|" + nextStored,
      "id|" + specId + "|" + storedVersionOf(previous.draftId()),
      "draft|" + next.draftId(),
      "draft|" + previous.draftId()
    };
    for (String shape : shapes) {
      plantStaleEntry(ITEMS, shape);
    }
    double before = countOrZero(SOURCE_FAILURES);
    makeTheSourceReadsFail();

    ResponseEntity<String> response = activate(next, specKey, false);

    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(response.getStatusCode().value())
              .as("the activation's response is unchanged")
              .isEqualTo(200);
          softly.assertThat(response.getBody()).contains("\"version\":\"" + nextStored + "\"");
          for (String shape : shapes) {
            softly
                .assertThat(hasEntry(ITEMS, shape))
                .as("entry %s after a refresh whose source read failed", shape)
                .isFalse();
          }
          softly
              .assertThat(count(SOURCE_FAILURES) - before)
              .as(SOURCE_FAILURES + " increment")
              .isGreaterThanOrEqualTo(1.0);
        });
  }

  @Test
  @DisplayName(
      "ADR-019 rule 9: a retire whose refresh reads fail removes the entries, counts the failures,"
          + " and answers as before")
  void failedSourceReadsDuringRetireRemoveTheEntriesAndAreCounted() {
    String specKey = uniqueSpecKey("srcfail-ret");
    CreatedDraft draft = createGovernedDraft(specKey);
    ResponseEntity<String> activated = activate(draft, specKey, false);
    String specId = draft.specId();
    String version = "id|" + specId + "|" + storedVersionOf(draft.draftId());
    String draftKey = "draft|" + draft.draftId();
    plantStaleEntry(ITEMS, version);
    plantStaleEntry(ITEMS, draftKey);
    double before = countOrZero(SOURCE_FAILURES);
    makeTheSourceReadsFail();

    ResponseEntity<String> response = retire(specId, activated.getHeaders().getETag());

    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(response.getStatusCode().value())
              .as("the retire's response is unchanged")
              .isEqualTo(204);
          softly.assertThat(hasEntry(ITEMS, version)).as("version entry").isFalse();
          softly.assertThat(hasEntry(ITEMS, draftKey)).as("draft entry").isFalse();
          softly
              .assertThat(count(SOURCE_FAILURES) - before)
              .as(SOURCE_FAILURES + " increment")
              .isGreaterThanOrEqualTo(1.0);
        });
  }

  // ---- C: breaker open at a lifecycle moment --------------------------------------------------

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"activation", "retire", "draft delete"})
  @DisplayName(
      "ADR-019 rule 10, ID-AC-022: with the breaker open a lifecycle moment succeeds, makes no"
          + " Redis call, counts every skipped step (a skipped refresh store as a bypass, a skipped"
          + " entry removal as an eviction failure, a skipped list removal as an invalidation"
          + " failure) and logs nothing")
  void lifecycleMomentWhileTheBreakerIsOpenSkipsAndCounts(String moment) {
    String specKey = uniqueSpecKey("open-" + moment.replace(' ', '-'));
    CreatedDraft draft = createGovernedDraft(specKey);
    Supplier<ResponseEntity<String>> action;
    int expectedStatus = 204;
    String specId;
    if ("activation".equals(moment)) {
      activate(draft, specKey, false);
      CreatedDraft next = createGovernedDraft(specKey);
      specId = draft.specId();
      action = () -> activate(next, specKey, false);
      expectedStatus = 200;
    } else if ("retire".equals(moment)) {
      ResponseEntity<String> activated = activate(draft, specKey, false);
      specId = draft.specId();
      action = () -> retire(draft.specId(), activated.getHeaders().getETag());
    } else {
      String anchorKey = uniqueSpecKey("open-anchor");
      CreatedDraft anchor = createGovernedDraft(anchorKey);
      activate(anchor, anchorKey, false);
      specId = anchor.specId();
      action = () -> deleteDraft(draft.draftId(), draft.etag());
    }
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, specId);
    assertThat(redisBreakerIs(CircuitBreaker.State.OPEN)).as("set-up: breaker open").isTrue();
    int commandsBefore = redis().dataCommandCount();
    CacheMetrics before = cacheMetrics();
    double evictionsBefore = countOrZero(EVICTION_FAILURES);
    int logMark = logMark();

    ResponseEntity<String> response = action.get();

    CacheMetrics delta = cacheMetrics().minus(before);
    double evictionDelta = countOrZero(EVICTION_FAILURES) - evictionsBefore;
    int status = expectedStatus;
    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(response.getStatusCode().value()).as("the write").isEqualTo(status);
          softly
              .assertThat(redis().dataCommandCount() - commandsBefore)
              .as("Redis commands received while the breaker is open")
              .isZero();
          if ("draft delete".equals(moment)) {
            // A draft delete stores nothing: the refresh finds no draft and removes the entry, and
            // that skipped removal is what id_ms_cache_eviction_failure_count counts (section 3.12:
            // removals are skipped and counted; the bypass counter is for skipped stores and
            // reads).
            softly
                .assertThat(evictionDelta)
                .as("id_ms_cache_eviction_failure_count: the skipped entry removal")
                .isGreaterThanOrEqualTo(1.0);
          } else {
            softly
                .assertThat(delta.bypass())
                .as("id_ms_cache_bypass_count: the skipped refresh store")
                .isGreaterThanOrEqualTo(1.0);
          }
          softly
              .assertThat(delta.invalidationFailure())
              .as("id_ms_cache_invalidation_failure_count: the skipped list removal")
              .isGreaterThanOrEqualTo(1.0);
          softly
              .assertThat(cacheWarningsSince(logMark))
              .as("no WARN or ERROR log about the cache or the breaker")
              .isEmpty();
        });
  }

  // ---- C: a failed entry removal --------------------------------------------------------------

  @Test
  @DisplayName(
      "ADR-019 rule 11: a failed entry removal is counted, not logged, and the write succeeds")
  void failedEntryRemovalIsCountedNotLoggedAndTheWriteSucceeds() {
    CreatedDraft draft = createGovernedDraft(uniqueSpecKey("evictfail"));
    String draftKey = "draft|" + draft.draftId();
    assertThat(get(SPEC_BASE + "/draft/" + draft.draftId(), false).getStatusCode().value())
        .isEqualTo(200);
    assertThat(hasEntry(ITEMS, draftKey)).as("set-up: draft entry cached").isTrue();
    double before = countOrZero(EVICTION_FAILURES);
    int logMark = logMark();
    redis().setMode(FakeRedisServer.Mode.CLEAR_ERROR);

    ResponseEntity<String> response = deleteDraft(draft.draftId(), draft.etag());

    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(response.getStatusCode().value())
              .as("the draft delete succeeds")
              .isEqualTo(204);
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

  // ---- helpers --------------------------------------------------------------------------------

  private void makeTheSourceReadsFail() {
    doThrow(new DataAccessResourceFailureException("Functional test: source read fails"))
        .when(viewService)
        .retrieveByIdWithEtag(any(), any());
    doThrow(new DataAccessResourceFailureException("Functional test: source read fails"))
        .when(viewService)
        .retrieveByDraftIdWithEtag(any());
  }

  private double countOrZero(String name) {
    return meterRegistry.find(name).counter() == null ? 0 : count(name);
  }

  private double count(String name) {
    try {
      return meterRegistry.get(name).counter().count();
    } catch (MeterNotFoundException missing) {
      throw new AssertionError("counter " + name + " is not registered", missing);
    }
  }
}

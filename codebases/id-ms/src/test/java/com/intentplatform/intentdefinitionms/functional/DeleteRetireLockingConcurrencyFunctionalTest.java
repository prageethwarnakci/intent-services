package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.ActivationLockPauseSupport;
import com.intentplatform.intentdefinitionms.functional.support.ActivationLockPauseSupport.Coordinator;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.LostLockTrialSupport;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * Adversarial review report (internal)
 * section D, findings D1 (HIGH) and D2a (MEDIUM): {@code deleteDraft} and {@code retireActive}
 * (both in {@code IntentSpecificationLifecycleService}) read the target row with a plain,
 * non-locking finder instead of the pessimistic-write finder already used by activation ({@code
 * findActivationScopeForUpdate} / {@code findByDraftIdForUpdate}), so a concurrent activation,
 * delete or retire can race them.
 *
 * <p>These tests are expected to FAIL (RED) against the unfixed service: they exist to be turned
 * GREEN by adding a {@code PESSIMISTIC_WRITE}-locked read to {@code deleteDraft} and {@code
 * retireActive} before they branch on {@code lifecycleStatus}. No production code under {@code
 * src/main/java} is touched here.
 *
 * <p>No test-only interleaving hook was needed: {@code deleteDraft} and {@code retireActive} each
 * issue their non-locking read as the very first statement of a {@code @Transactional} method that
 * does several more DB round trips (audit / webhook outbox writes) before its own commit, while the
 * racing activation must first acquire a {@code PESSIMISTIC_WRITE} lock and run its own multi-step
 * body before committing. Starting both sides from a shared {@link CountDownLatch} gate (mirroring
 * {@code ActivationVersionDerivationFunctionalTest}'s {@code activateConcurrently}) is enough for
 * real thread scheduling to interleave them across a handful of trials; D2a-ii (retire vs retire)
 * does not even need real interleaving luck, since neither racing {@code UPDATE} carries an
 * optimistic check, so both blindly succeed once both reads land before either commit.
 *
 * <p>Every racing test runs its trials through {@link LostLockTrialSupport}: a lost lock (an H2
 * deadlock victim or lock-wait timeout, returned as {@code 409 CONCURRENT_MODIFICATION}) is a
 * legitimate outcome for the loser, so such a trial is discarded and re-run under a fresh specKey.
 * The response identifies it on its own; a 500 or 503 is a real defect and fails the test at once,
 * as does a 409 with any other reason being treated as a lost lock (it is not). Each attempt still
 * asserts that a specKey never has two ACTIVE rows; the strict per-test invariants apply to every
 * trial that completed without a lost lock.
 */
@Import(ActivationLockPauseSupport.Config.class)
class DeleteRetireLockingConcurrencyFunctionalTest extends FunctionalTestBase {

  private static final Logger LOG =
      LoggerFactory.getLogger(DeleteRetireLockingConcurrencyFunctionalTest.class);
  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private IntentSpecificationRecordRepository repository;
  @Autowired private IdMsAuditRepository auditRepository;
  @Autowired private Coordinator activationLockPause;

  private final LostLockTrialSupport lostLockTrials = new LostLockTrialSupport();

  @AfterEach
  void logDiscardedTrials() {
    LOG.info("Discarded lost-lock trial attempts in this test: {}", lostLockTrials.discarded());
  }

  /**
   * D1: a draft is activated by one caller while a second caller concurrently deletes the same
   * draft with a valid If-Match captured before either operation ran. {@code deleteDraft} reads the
   * row once with the non-locking {@code findByDraftId}, so if that read lands while the row is
   * still DRAFT, the eventual {@code repository.delete(draft)} (a delete-by-primary-key, with no
   * status/version guard) removes the row regardless of what activation committed in the meantime.
   */
  @Test
  void concurrentDeleteDuringActivationMustNotRemoveTheRowThatBecameActive() throws Exception {
    int trials = 15;
    for (int trial = 0; trial < trials; trial++) {
      int trialNo = trial;
      RaceOutcome race =
          lostLockTrials.run(
              "D1 trial " + trial,
              attempt -> {
                String specKey =
                    "functional-d1-delete-vs-activate-" + trialNo + retrySuffix(attempt);
                CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
                List<ResponseEntity<String>> results =
                    runConcurrently(
                        () -> activateRaw(draft.draftId(), draft.etag(), specKey),
                        () -> deleteDraftRaw(draft.draftId(), draft.etag()));
                assertAtMostOneActive(trialNo, specKey);
                return new RaceOutcome(specKey, draft.draftId(), results.get(0), results.get(1));
              },
              RaceOutcome::responses);
      ResponseEntity<String> activateResponse = race.first();
      ResponseEntity<String> deleteResponse = race.second();

      if (activateResponse.getStatusCode() == HttpStatus.OK) {
        long activeCount = activeRowCount(race.specKey());
        assertThat(activeCount)
            .as(
                "trial %d: activation of draft %s returned 200 but the concurrent unguarded"
                    + " delete (response %s, body %s) hard-deleted the row that had just become"
                    + " ACTIVE -- specKey %s now has %d ACTIVE rows instead of exactly 1",
                trial,
                race.subjectId(),
                deleteResponse.getStatusCode(),
                deleteResponse.getBody(),
                race.specKey(),
                activeCount)
            .isEqualTo(1);
      }
    }
  }

  /**
   * D2a-i: an ACTIVE draft/lineage exists; one caller retires it (If-Match captured against that
   * ACTIVE row) while a second caller concurrently activates a new draft for the same id. Both
   * sides now take a {@code PESSIMISTIC_WRITE}-locked read before acting, so whichever side's
   * transaction commits first under the row lock is a valid, consistent serialization -- the spec's
   * stale/mismatched-If-Match -> 412 requirement (id_ms_specification.md ~1684-1686) only obligates
   * retire to fail when it acts against an already-superseded row, not that activation must win
   * every race:
   *
   * <ul>
   *   <li>activation commits first: retire's locked re-read sees the new ACTIVE row, so its
   *       now-stale If-Match is correctly rejected with 412.
   *   <li>retire commits first: retire's locked read still saw the then-current, matching-etag
   *       ACTIVE row, so retiring it is legitimate (204); activation then proceeds on top of the
   *       now-retired row and succeeds normally, since there is no previousActive left to retire.
   * </ul>
   *
   * The original bug was a silent success via a stale *unlocked* read, which the fix removes; this
   * test therefore asserts the end-state invariant (exactly one current ACTIVE row, no silently
   * superseded retirement) rather than forcing a specific interleaving.
   *
   * <p>If either call loses its lock ({@code 409 CONCURRENT_MODIFICATION}) the trial's outcome is
   * not a serialization to judge, so it is discarded and re-run under a fresh specKey; the strict
   * 412/204 and exactly-one-ACTIVE checks apply only to completed trials, while at-most-one ACTIVE
   * row is asserted on every attempt. A 500 or 503 fails the test.
   */
  @Test
  void concurrentRetireDuringANewActivationMustNotSilentlySucceedAgainstTheSupersededRow()
      throws Exception {
    int trials = 40;
    for (int trial = 0; trial < trials; trial++) {
      int trialNo = trial;
      RaceOutcome race =
          lostLockTrials.run(
              "D2a-i trial " + trial,
              attempt -> {
                String specKey =
                    "functional-d2a-retire-vs-activate-" + trialNo + retrySuffix(attempt);
                CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
                ActivatedSpecification active =
                    activateDraft(
                        FunctionalTestJwtSupport.devopsToken(),
                        draft.draftId(),
                        draft.etag(),
                        specKey);
                CreatedDraft nextDraft =
                    createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
                List<ResponseEntity<String>> results =
                    runConcurrently(
                        () -> retireRaw(active.specId(), active.etag()),
                        () -> activateRaw(nextDraft.draftId(), nextDraft.etag(), specKey));
                assertAtMostOneActive(trialNo, specKey);
                return new RaceOutcome(specKey, active.specId(), results.get(0), results.get(1));
              },
              RaceOutcome::responses);
      ResponseEntity<String> retireResponse = race.first();
      ResponseEntity<String> activateResponse = race.second();

      if (activateResponse.getStatusCode() == HttpStatus.OK) {
        assertThat(retireResponse.getStatusCode())
            .as(
                "trial %d: activation of a new draft raced retire of specId %s under the row lock"
                    + " -- either commit order is a legitimate serialization, so retire must land"
                    + " on exactly one of 412 (activation committed first, retire's locked re-read"
                    + " saw the new ACTIVE row and its If-Match is stale) or 204 (retire committed"
                    + " first against the still-current row); anything else means retire silently"
                    + " succeeded against an already-superseded row (response body: %s)",
                trial, race.subjectId(), retireResponse.getBody())
            .isIn(HttpStatus.PRECONDITION_FAILED, HttpStatus.NO_CONTENT);
      }

      long activeCount = activeRowCount(race.specKey());
      assertThat(activeCount)
          .as(
              "trial %d: specKey %s must have exactly one current ACTIVE row once the race"
                  + " resolves regardless of which side committed first -- activate=%s (body %s),"
                  + " retire=%s (body %s)",
              trial,
              race.specKey(),
              activateResponse.getStatusCode(),
              activateResponse.getBody(),
              retireResponse.getStatusCode(),
              retireResponse.getBody())
          .isEqualTo(1);
    }
  }

  /**
   * CR-001 (reviewer finding on D2a-i): the natural-race test above accepts either 412 or 204,
   * since either commit order is a legitimate serialization -- but that means the "activation
   * commits first, retire's locked re-read sees the new ACTIVE row and its If-Match is stale ->
   * 412" branch is never actually forced to execute, so it has no regression-catching power for
   * exactly the case D1/D2a's fix was supposed to guarantee.
   *
   * <p>This test forces that ordering deterministically via {@link ActivationLockPauseSupport}: it
   * arms the pause, lets the concurrent activation call reach and execute {@code
   * findActivationScopeForUpdate} (so its {@code PESSIMISTIC_WRITE} lock is genuinely held in an
   * open, uncommitted transaction), then starts the racing retire call only once that lock is
   * confirmed held. Retire's own locked read for the same specId/specKey scope must then contend
   * for a real, currently-held database lock -- proven by asserting retire's HTTP call has not
   * completed a short moment after it was started, while activation is still deliberately paused.
   * Only once that blocking is observed is activation released to commit, after which retire's
   * blocked call must resolve to exactly {@code 412 PRECONDITION_FAILED} (not "412 or 204"),
   * because its locked re-read now sees the new ACTIVE row and its captured If-Match is stale.
   *
   * <p>A lost lock on either call ({@code 409 CONCURRENT_MODIFICATION}) discards the attempt and
   * re-runs it under a fresh specKey, re-arming the pause; a 500 or 503 fails the test.
   */
  @Test
  void concurrentRetireDuringForcedActivationFirstOrderingMustReturn412() throws Exception {
    int trials = 10;
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int trial = 0; trial < trials; trial++) {
        int trialNo = trial;
        RaceOutcome race =
            lostLockTrials.run(
                "forced D2a-i trial " + trial,
                attempt -> forcedActivationFirstAttempt(pool, trialNo, attempt),
                RaceOutcome::responses);
        assertThat(race.first().getStatusCode())
            .as(
                "trial %d: forced activation-first activation for specKey %s must succeed (body %s)",
                trial, race.specKey(), race.first().getBody())
            .isEqualTo(HttpStatus.OK);
        assertThat(race.second().getStatusCode())
            .as(
                "trial %d: with activation forced to commit first, retire's locked re-read of"
                    + " specId %s must see the new ACTIVE row and reject the now-stale If-Match"
                    + " with exactly 412 (body %s) -- anything else, including 204, means the"
                    + " activation-first branch silently let a stale retire through",
                trial, race.subjectId(), race.second().getBody())
            .isEqualTo(HttpStatus.PRECONDITION_FAILED);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  /** One forced activation-first attempt; returns [activation, retire]. */
  private RaceOutcome forcedActivationFirstAttempt(ExecutorService pool, int trial, int attempt)
      throws Exception {
    String specKey = "functional-d2a-retire-vs-activate-forced-" + trial + retrySuffix(attempt);
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    ActivatedSpecification active =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(), draft.draftId(), draft.etag(), specKey);
    CreatedDraft nextDraft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);

    activationLockPause.arm();
    try {
      Future<ResponseEntity<String>> activateFuture =
          pool.submit(() -> activateRaw(nextDraft.draftId(), nextDraft.etag(), specKey));
      activationLockPause.awaitLockAcquired();

      Future<ResponseEntity<String>> retireFuture =
          pool.submit(() -> retireRaw(active.specId(), active.etag()));
      Thread.sleep(300);
      assertThat(retireFuture.isDone())
          .as(
              "trial %d: retire's locked read for specId %s must genuinely block on the"
                  + " database lock that activation's still-open, deliberately paused"
                  + " transaction holds -- it completed within 300ms instead, so this run did"
                  + " not exercise real PESSIMISTIC_WRITE contention",
              trial, active.specId())
          .isFalse();

      activationLockPause.release();
      ResponseEntity<String> activateResponse = activateFuture.get(90, TimeUnit.SECONDS);
      ResponseEntity<String> retireResponse = retireFuture.get(90, TimeUnit.SECONDS);
      assertAtMostOneActive(trial, specKey);
      return new RaceOutcome(specKey, active.specId(), activateResponse, retireResponse);
    } finally {
      activationLockPause.disarm();
    }
  }

  /**
   * D2a-ii: two concurrent retire calls for the same specId, both carrying the (currently valid)
   * If-Match of the ACTIVE row. Neither racing {@code UPDATE} that {@code retireActive} issues
   * carries an optimistic check against the read snapshot, so once both non-locking reads land
   * before either caller commits, both callers blindly succeed and both fire a RETIRED
   * status-change event/audit row for what is conceptually one retirement.
   */
  @Test
  void concurrentRetiresForTheSameSpecificationOnlyOneSucceedsWithOneRetiredEvent()
      throws Exception {
    int trials = 15;
    for (int trial = 0; trial < trials; trial++) {
      int trialNo = trial;
      RaceOutcome race =
          lostLockTrials.run(
              "D2a-ii trial " + trial,
              attempt -> {
                String specKey =
                    "functional-d2a-retire-vs-retire-" + trialNo + retrySuffix(attempt);
                CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
                ActivatedSpecification active =
                    activateDraft(
                        FunctionalTestJwtSupport.devopsToken(),
                        draft.draftId(),
                        draft.etag(),
                        specKey);
                List<ResponseEntity<String>> results =
                    runConcurrently(
                        () -> retireRaw(active.specId(), active.etag()),
                        () -> retireRaw(active.specId(), active.etag()));
                assertAtMostOneActive(trialNo, specKey);
                return new RaceOutcome(specKey, active.specId(), results.get(0), results.get(1));
              },
              RaceOutcome::responses);
      ResponseEntity<String> responseA = race.first();
      ResponseEntity<String> responseB = race.second();

      long successCount =
          Stream.of(responseA, responseB)
              .filter(r -> r.getStatusCode() == HttpStatus.NO_CONTENT)
              .count();
      assertThat(successCount)
          .as(
              "trial %d: two concurrent retires for %s both raced retireActive's unlocked ACTIVE"
                  + " read; exactly one must succeed with 204 -- got responses %s and %s",
              trial, race.subjectId(), responseA.getStatusCode(), responseB.getStatusCode())
          .isEqualTo(1);

      long retiredAuditCount =
          auditRepository.findAll().stream()
              .filter(a -> race.subjectId().equals(a.getResourceId()))
              .filter(a -> "RETIRE_ACTIVE_SPECIFICATION".equals(a.getOperation()))
              .filter(a -> "SUCCESS".equals(a.getResult()))
              .count();
      assertThat(retiredAuditCount)
          .as(
              "trial %d: exactly one successful RETIRE_ACTIVE_SPECIFICATION audit row must be"
                  + " recorded for %s, not one per racing caller (the losing caller's 409 is"
                  + " expected to also write a pre-existing, out-of-scope FAILURE-result audit"
                  + " row, which this count deliberately excludes)",
              trial, race.subjectId())
          .isEqualTo(1);
    }
  }

  /** Activates a draft over real HTTP without asserting the outcome; a non-200 is expected. */
  private ResponseEntity<String> activateRaw(String draftId, String ifMatch, String specKey) {
    String payload =
        """
        {
          "specKey": "%s",
          "name": "Functional Test Spec",
          "lifecycleStatus": "ACTIVE",
          "specCharacteristic": [
            {"id": "context", "name": "context"}
          ],
          "expressionSpecification": {
            "expressionLanguage": "JSON-LD",
            "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
          },
          "targetEntitySchema": {
            "@schemaLocation": "https://ime.example.com/schema.json",
            "schemaHash": "sha256:abcdef"
          }
        }
        """
            .formatted(specKey);
    HttpEntity<String> request =
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), ifMatch, payload);
    return restTemplate.exchange(
        url(SPEC_BASE + "/draft/" + draftId), HttpMethod.PUT, request, String.class);
  }

  /** Deletes a draft over real HTTP without asserting the outcome; a non-204 is expected. */
  private ResponseEntity<String> deleteDraftRaw(String draftId, String ifMatch) {
    HttpEntity<Void> request = withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), ifMatch);
    return restTemplate.exchange(
        url(SPEC_BASE + "/draft/" + draftId), HttpMethod.DELETE, request, String.class);
  }

  /** Retires a specification over real HTTP without asserting the outcome. */
  private ResponseEntity<String> retireRaw(String specId, String ifMatch) {
    HttpEntity<Void> request = withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), ifMatch);
    return restTemplate.exchange(
        url(SPEC_BASE + "/" + specId), HttpMethod.DELETE, request, String.class);
  }

  /**
   * Runs both callables on their own thread, released simultaneously via a shared latch (mirrors
   * {@code ActivationVersionDerivationFunctionalTest#activateConcurrently}), and returns their
   * results in call order: {@code [firstResult, secondResult]}.
   */
  private <T> List<T> runConcurrently(Callable<T> first, Callable<T> second) throws Exception {
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch go = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<T> futureFirst = pool.submit(latched(first, ready, go));
      Future<T> futureSecond = pool.submit(latched(second, ready, go));
      ready.await(10, TimeUnit.SECONDS);
      go.countDown();
      return List.of(futureFirst.get(90, TimeUnit.SECONDS), futureSecond.get(90, TimeUnit.SECONDS));
    } finally {
      pool.shutdownNow();
    }
  }

  private <T> Callable<T> latched(Callable<T> task, CountDownLatch ready, CountDownLatch go) {
    return () -> {
      ready.countDown();
      go.await(10, TimeUnit.SECONDS);
      return task.call();
    };
  }

  /** Suffix that gives a re-run of a discarded trial a fresh specKey. */
  private static String retrySuffix(int attempt) {
    return attempt == 0 ? "" : "-retry" + attempt;
  }

  private long activeRowCount(String specKey) {
    return repository.findBySpecKeyOrderByCreatedAtAsc(specKey).stream()
        .filter(r -> r.getLifecycleStatus() == SpecificationLifecycleStatus.ACTIVE)
        .count();
  }

  /** Spec invariant that holds even for a discarded attempt: never two ACTIVE rows per specKey. */
  private void assertAtMostOneActive(int trial, String specKey) {
    assertThat(activeRowCount(specKey))
        .as("trial %d: specKey %s must never have more than one ACTIVE row", trial, specKey)
        .isLessThanOrEqualTo(1);
  }

  /**
   * Result of one attempt: the two racing responses (in call order) and the specId/draftId raced.
   */
  private record RaceOutcome(
      String specKey,
      String subjectId,
      ResponseEntity<String> first,
      ResponseEntity<String> second) {
    List<ResponseEntity<String>> responses() {
      return List.of(first, second);
    }
  }
}

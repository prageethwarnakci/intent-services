package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * Pins the classification and discard rules of {@link LostLockTrialSupport}, which the concurrent
 * functional tests rely on to tell a lost lock (legitimate, re-run) from a real defect (must fail).
 * A lost lock is exactly {@code 409 CONCURRENT_MODIFICATION}; any 500/503 is a defect.
 */
class LostLockTrialSupportTest {

  private static final String LOST_LOCK_BODY =
      "{\"code\":\"CONCURRENT_MODIFICATION\",\"reason\":\"CONCURRENT_MODIFICATION\"}";
  private static final String UNEXPECTED_ERROR_BODY =
      "{\"code\":\"INTERNAL_ERROR\",\"reason\":\"UNEXPECTED_ERROR\"}";
  private static final String VERSION_CONFLICT_BODY =
      "{\"code\":\"VERSION_CONFLICT\",\"reason\":\"VERSION_CONFLICT\"}";

  private static ResponseEntity<String> response(HttpStatus status, String body) {
    return ResponseEntity.status(status).body(body);
  }

  private static List<ResponseEntity<String>> noContentAndLostLock() {
    return List.of(
        response(HttpStatus.NO_CONTENT, null), response(HttpStatus.CONFLICT, LOST_LOCK_BODY));
  }

  @Test
  void a409ConcurrentModificationIsALostLock() {
    assertThat(LostLockTrialSupport.isLostLock(response(HttpStatus.CONFLICT, LOST_LOCK_BODY)))
        .isTrue();
  }

  @Test
  void a409WithAnotherReasonOrNoParsableReasonIsNotALostLock() {
    assertThat(
            LostLockTrialSupport.isLostLock(response(HttpStatus.CONFLICT, VERSION_CONFLICT_BODY)))
        .isFalse();
    assertThat(LostLockTrialSupport.isLostLock(response(HttpStatus.CONFLICT, "not json")))
        .isFalse();
    assertThat(LostLockTrialSupport.isLostLock(response(HttpStatus.CONFLICT, null))).isFalse();
  }

  @Test
  void theConcurrentModificationReasonOnAnotherStatusIsNotALostLock() {
    for (HttpStatus status :
        List.of(
            HttpStatus.NO_CONTENT,
            HttpStatus.OK,
            HttpStatus.PRECONDITION_FAILED,
            HttpStatus.INTERNAL_SERVER_ERROR,
            HttpStatus.SERVICE_UNAVAILABLE)) {
      assertThat(LostLockTrialSupport.isLostLock(response(status, LOST_LOCK_BODY)))
          .as("status %s", status)
          .isFalse();
    }
  }

  @Test
  void any500Or503IsAServerFailureAndNothingElseIs() {
    assertThat(
            LostLockTrialSupport.isServerFailure(
                response(HttpStatus.INTERNAL_SERVER_ERROR, UNEXPECTED_ERROR_BODY)))
        .isTrue();
    assertThat(LostLockTrialSupport.isServerFailure(response(HttpStatus.SERVICE_UNAVAILABLE, null)))
        .isTrue();
    for (HttpStatus status :
        List.of(
            HttpStatus.NO_CONTENT,
            HttpStatus.OK,
            HttpStatus.CONFLICT,
            HttpStatus.PRECONDITION_FAILED,
            HttpStatus.BAD_GATEWAY)) {
      assertThat(LostLockTrialSupport.isServerFailure(response(status, UNEXPECTED_ERROR_BODY)))
          .as("status %s", status)
          .isFalse();
    }
  }

  @Test
  void aCompletedTrialIsReturnedWithoutDiscarding() throws Exception {
    LostLockTrialSupport support = new LostLockTrialSupport();

    String result =
        support.run(
            "trial",
            attempt -> "done-" + attempt,
            r ->
                List.of(
                    response(HttpStatus.NO_CONTENT, null),
                    response(HttpStatus.CONFLICT, VERSION_CONFLICT_BODY)));

    assertThat(result).isEqualTo("done-0");
    assertThat(support.discarded()).isZero();
  }

  /** The required negative test: a 500 is a defect, whatever its body, and is never discarded. */
  @Test
  void a500FailsAtOnceAsARealDefect() {
    LostLockTrialSupport support = new LostLockTrialSupport();
    List<Integer> attempts = new ArrayList<>();

    assertThatThrownBy(
            () ->
                support.run(
                    "D1 trial 4",
                    attempt -> {
                      attempts.add(attempt);
                      return attempt;
                    },
                    attempt ->
                        List.of(
                            response(HttpStatus.NO_CONTENT, null),
                            response(HttpStatus.INTERNAL_SERVER_ERROR, UNEXPECTED_ERROR_BODY))))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("D1 trial 4")
        .hasMessageContaining("attempt 0")
        .hasMessageContaining("204 NO_CONTENT")
        .hasMessageContaining("500 INTERNAL_SERVER_ERROR")
        .hasMessageContaining(UNEXPECTED_ERROR_BODY)
        .hasMessageContaining("500/503 is a real defect");
    assertThat(attempts).containsExactly(0);
    assertThat(support.discarded()).isZero();
  }

  @Test
  void a503FailsAtOnceAsARealDefect() {
    LostLockTrialSupport support = new LostLockTrialSupport();
    List<Integer> attempts = new ArrayList<>();

    assertThatThrownBy(
            () ->
                support.run(
                    "D2a-ii trial 1",
                    attempt -> {
                      attempts.add(attempt);
                      return attempt;
                    },
                    attempt ->
                        List.of(
                            response(HttpStatus.SERVICE_UNAVAILABLE, "{\"reason\":\"BUSY\"}"),
                            response(HttpStatus.NO_CONTENT, null))))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("D2a-ii trial 1")
        .hasMessageContaining("503 SERVICE_UNAVAILABLE")
        .hasMessageContaining("{\"reason\":\"BUSY\"}")
        .hasMessageContaining("500/503 is a real defect");
    assertThat(attempts).containsExactly(0);
    assertThat(support.discarded()).isZero();
  }

  @Test
  void aServerFailureAlongsideALostLockStillFailsAsARealDefect() {
    LostLockTrialSupport support = new LostLockTrialSupport();

    assertThatThrownBy(
            () ->
                support.run(
                    "trial",
                    attempt -> attempt,
                    attempt ->
                        List.of(
                            response(HttpStatus.CONFLICT, LOST_LOCK_BODY),
                            response(HttpStatus.INTERNAL_SERVER_ERROR, UNEXPECTED_ERROR_BODY))))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("500/503 is a real defect");
    assertThat(support.discarded()).isZero();
  }

  @Test
  void aLostLockIsDiscardedAndRerunWithTheNextAttemptNumber() throws Exception {
    LostLockTrialSupport support = new LostLockTrialSupport();
    List<Integer> attempts = new ArrayList<>();

    Integer result =
        support.run(
            "trial",
            attempt -> {
              attempts.add(attempt);
              return attempt;
            },
            attempt ->
                attempt < 2
                    ? noContentAndLostLock()
                    : List.of(response(HttpStatus.NO_CONTENT, null)));

    assertThat(result).isEqualTo(2);
    assertThat(attempts).containsExactly(0, 1, 2);
    assertThat(support.discarded()).isEqualTo(2);
  }

  @Test
  void aVersionConflictIsReturnedForTheCallerToAssertOnNotDiscarded() throws Exception {
    LostLockTrialSupport support = new LostLockTrialSupport();

    Integer result =
        support.run(
            "trial",
            attempt -> attempt,
            attempt -> List.of(response(HttpStatus.CONFLICT, VERSION_CONFLICT_BODY)));

    assertThat(result).isZero();
    assertThat(support.discarded()).isZero();
  }

  @Test
  void exhaustingTheAttemptBoundFailsLoudlyNamingTheTrialAndStatuses() {
    LostLockTrialSupport support = new LostLockTrialSupport(3);
    List<Integer> attempts = new ArrayList<>();

    assertThatThrownBy(
            () ->
                support.run(
                    "D2a-i trial 7",
                    attempt -> {
                      attempts.add(attempt);
                      return attempt;
                    },
                    attempt -> noContentAndLostLock()))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("D2a-i trial 7")
        .hasMessageContaining("3 attempts")
        .hasMessageContaining("409 CONFLICT");
    assertThat(attempts).containsExactly(0, 1, 2);
    assertThat(support.discarded()).isEqualTo(3);
  }

  @Test
  void defaultAttemptBoundIsFiveAndFiveDiscardsThenFailIsEnforced() {
    assertThat(LostLockTrialSupport.MAX_ATTEMPTS).isEqualTo(5);
    LostLockTrialSupport support = new LostLockTrialSupport();
    List<Integer> attempts = new ArrayList<>();

    assertThatThrownBy(
            () ->
                support.run(
                    "trial",
                    attempt -> {
                      attempts.add(attempt);
                      return attempt;
                    },
                    attempt -> noContentAndLostLock()))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("5 attempts");
    assertThat(attempts).containsExactly(0, 1, 2, 3, 4);
    assertThat(support.discarded()).isEqualTo(5);
  }

  @Test
  void theInPlaceRetryDecisionFollowsTheSameRule() {
    LostLockTrialSupport support = new LostLockTrialSupport();

    assertThat(
            support.lostLock(
                "activation of draft d1",
                0,
                List.of(response(HttpStatus.CONFLICT, LOST_LOCK_BODY))))
        .isTrue();
    assertThat(
            support.lostLock("activation of draft d1", 0, List.of(response(HttpStatus.OK, "{}"))))
        .isFalse();
    assertThat(
            support.lostLock(
                "activation of draft d1",
                0,
                List.of(response(HttpStatus.CONFLICT, VERSION_CONFLICT_BODY))))
        .isFalse();
    assertThatThrownBy(
            () ->
                support.lostLock(
                    "activation of draft d1",
                    0,
                    List.of(response(HttpStatus.INTERNAL_SERVER_ERROR, UNEXPECTED_ERROR_BODY))))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("activation of draft d1")
        .hasMessageContaining("500/503 is a real defect");
    assertThat(support.discarded()).isEqualTo(1);
  }
}

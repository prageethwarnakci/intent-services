package com.intentplatform.intentdefinitionms.functional.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * Handles the "lost lock" outcome of a concurrent-write functional trial. Under real {@code
 * PESSIMISTIC_WRITE} contention a request can lose a row lock (H2 elects it a deadlock victim, or
 * its lock wait times out) and is then fully rolled back. The service answers that with {@code 409
 * CONCURRENT_MODIFICATION} (specification section 4.7, ID-AC-024), so losing the race is a
 * legitimate outcome and not a production locking defect.
 *
 * <p>The response identifies a lost lock on its own: status {@code 409} and {@code reason} {@code
 * CONCURRENT_MODIFICATION}. A {@code 409} with another reason (for example {@code
 * VERSION_CONFLICT}) is a real outcome and is not a lost lock. Any {@code 500} or {@code 503} is a
 * real defect and fails at once: a lost lock is no longer either of them, so neither can be excused
 * as contention.
 *
 * <p>A lost lock invalidates a trial's own invariants, so {@link #run} discards the trial and runs
 * a fresh one (the caller derives a fresh specKey from the attempt number) instead of retrying a
 * single call, whose outcome would change once the partner committed. The number of attempts is
 * bounded and exhausting it fails loudly.
 */
public final class LostLockTrialSupport {

  /** Maximum attempts per trial index, including the first. */
  public static final int MAX_ATTEMPTS = 5;

  private static final Logger LOG = LoggerFactory.getLogger(LostLockTrialSupport.class);
  private static final ObjectMapper JSON = new ObjectMapper();

  private final int maxAttempts;
  private int discarded;

  public LostLockTrialSupport() {
    this(MAX_ATTEMPTS);
  }

  public LostLockTrialSupport(int maxAttempts) {
    this.maxAttempts = maxAttempts;
  }

  /** One attempt at a trial; {@code attempt} is 0 for the first run and grows per discard. */
  @FunctionalInterface
  public interface Trial<T> {
    T run(int attempt) throws Exception;
  }

  /**
   * True for a response that is a lost lock: status {@code 409} whose body {@code reason} is {@code
   * CONCURRENT_MODIFICATION}. A {@code 409} with another reason, or one without a parsable body, is
   * a real outcome.
   */
  public static boolean isLostLock(ResponseEntity<String> response) {
    return response.getStatusCode().value() == HttpStatus.CONFLICT.value()
        && "CONCURRENT_MODIFICATION".equals(reasonOf(response));
  }

  /** True for a {@code 500} or {@code 503}, which is never a lost lock and is always a defect. */
  public static boolean isServerFailure(ResponseEntity<String> response) {
    int status = response.getStatusCode().value();
    return status == HttpStatus.INTERNAL_SERVER_ERROR.value()
        || status == HttpStatus.SERVICE_UNAVAILABLE.value();
  }

  private static String reasonOf(ResponseEntity<String> response) {
    if (response.getBody() == null) {
      return null;
    }
    try {
      return JSON.readTree(response.getBody()).path("reason").asText();
    } catch (Exception e) {
      return null;
    }
  }

  /**
   * Decides whether {@code outcome} (the responses of one attempt) lost a lock. Returns {@code
   * true} (counted and logged) when a response is a lost lock and none is a 500/503; returns {@code
   * false} when no response is a lost lock; and throws an {@link AssertionError} when any response
   * is a 500 or 503, since that is a real defect even if another response in the attempt lost a
   * lock.
   */
  public boolean lostLock(String label, int attempt, List<ResponseEntity<String>> outcome) {
    String statuses = describe(outcome);
    if (outcome.stream().anyMatch(LostLockTrialSupport::isServerFailure)) {
      throw new AssertionError(
          label + " attempt " + attempt + ": 500/503 is a real defect; responses " + statuses);
    }
    if (outcome.stream().noneMatch(LostLockTrialSupport::isLostLock)) {
      return false;
    }
    discarded++;
    LOG.warn(
        "Discarded {} attempt {}: a concurrent call lost its lock (409 CONCURRENT_MODIFICATION;"
            + " responses {}); discarded so far: {}",
        label,
        attempt,
        statuses,
        discarded);
    return true;
  }

  /**
   * Runs {@code trial} until none of its responses is a lost lock and returns that attempt's
   * result. Each discarded attempt is counted and logged; if {@code maxAttempts} attempts all lose
   * a lock this throws, naming the trial and the observed statuses. A 500 or 503 fails immediately
   * (see {@link #lostLock}).
   */
  public <T> T run(
      String label, Trial<T> trial, Function<T, List<ResponseEntity<String>>> responses)
      throws Exception {
    StringBuilder observed = new StringBuilder();
    for (int attempt = 0; attempt < maxAttempts; attempt++) {
      T result = trial.run(attempt);
      List<ResponseEntity<String>> outcome = responses.apply(result);
      if (!lostLock(label, attempt, outcome)) {
        return result;
      }
      observed
          .append(" attempt ")
          .append(attempt)
          .append(outcome.stream().map(this::status).toList());
    }
    throw new AssertionError(
        label
            + " never completed without a lost lock in "
            + maxAttempts
            + " attempts; observed statuses:"
            + observed);
  }

  /** Number of trial attempts discarded so far because a call lost its lock. */
  public int discarded() {
    return discarded;
  }

  private String status(ResponseEntity<String> response) {
    return response.getStatusCode().toString();
  }

  private String describe(List<ResponseEntity<String>> outcome) {
    return outcome.stream().map(r -> r.getStatusCode() + " " + r.getBody()).toList().toString();
  }
}

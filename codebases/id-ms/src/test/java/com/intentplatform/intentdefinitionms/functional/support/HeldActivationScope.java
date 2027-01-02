package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.ActivationLockPauseSupport.Coordinator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.http.ResponseEntity;

/**
 * Makes a request lose a real row lock: one activation is paused right after it took the
 * activation-scope lock on every row of its specification, the competing request is sent from the
 * calling thread and waits for the database lock until the lock timeout ends its wait, then the
 * activation is released and must complete normally. The lock timeout of the test's database is
 * short (it is set in the database url of the class that uses this).
 */
public final class HeldActivationScope {

  /** The answer of the request that lost the lock, how long it waited, and the winner's answer. */
  public record Outcome(
      ResponseEntity<String> loser, long loserMillis, ResponseEntity<String> winner) {}

  private HeldActivationScope() {}

  public static Outcome contest(
      Coordinator coordinator,
      Supplier<ResponseEntity<String>> winningActivation,
      Supplier<ResponseEntity<String>> competing)
      throws Exception {
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      coordinator.arm();
      Future<ResponseEntity<String>> activation = pool.submit(winningActivation::get);
      ResponseEntity<String> loser;
      long millis;
      try {
        coordinator.awaitLockAcquired();
        long started = System.nanoTime();
        loser = competing.get();
        millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      } finally {
        coordinator.release();
      }
      ResponseEntity<String> winner = activation.get(30, TimeUnit.SECONDS);
      assertThat(winner.getStatusCode().value())
          .as("the winning activation completes normally, body: %s", winner.getBody())
          .isEqualTo(200);
      return new Outcome(loser, millis, winner);
    } finally {
      coordinator.release();
      coordinator.disarm();
      pool.shutdownNow();
    }
  }
}

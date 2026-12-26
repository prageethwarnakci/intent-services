package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import java.time.Duration;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Proves the governed ADR-001 circuit-breaker thresholds (see the {@code
 * resilience4j.circuitbreaker.instances.id-ms-webhook-callback} block in application.yml) drive the
 * closed-to-open, open-short-circuit, and half-open-recovery transitions Task 98 requires. Uses
 * Resilience4j's core API directly against the same threshold values rather than going through the
 * {@code @CircuitBreaker}-annotated Spring bean: wiring an annotation to its governed YAML config
 * is Resilience4j's own tested responsibility, so this test focuses on proving our chosen threshold
 * values actually produce the intended state machine behavior. Only waitDurationInOpenState is
 * shortened here so the recovery test doesn't block for the real 30s governed value.
 */
class WebhookCallbackCircuitBreakerConfigTest {

  private CircuitBreaker newCircuitBreaker(Duration waitDurationInOpenState) {
    CircuitBreakerConfig config =
        CircuitBreakerConfig.custom()
            .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
            .slidingWindowSize(20)
            .minimumNumberOfCalls(10)
            .failureRateThreshold(50)
            .slowCallRateThreshold(50)
            .slowCallDurationThreshold(Duration.ofSeconds(2))
            .waitDurationInOpenState(waitDurationInOpenState)
            .permittedNumberOfCallsInHalfOpenState(3)
            .recordException(exception -> exception instanceof WebhookDeliveryFailedException)
            .build();
    return CircuitBreaker.of("id-ms-webhook-callback", config);
  }

  private void fail(CircuitBreaker circuitBreaker) {
    Supplier<String> failingCall =
        circuitBreaker.decorateSupplier(
            () -> {
              throw new WebhookDeliveryFailedException("Callback returned HTTP 503");
            });
    assertThatThrownBy(failingCall::get).isInstanceOf(WebhookDeliveryFailedException.class);
  }

  private void succeed(CircuitBreaker circuitBreaker) {
    Supplier<String> successfulCall = circuitBreaker.decorateSupplier(() -> "delivered");
    assertThat(successfulCall.get()).isEqualTo("delivered");
  }

  @Test
  void opensAfterTheGovernedFailureRateThresholdIsExceeded() {
    CircuitBreaker circuitBreaker = newCircuitBreaker(Duration.ofSeconds(30));
    assertThat(circuitBreaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);

    // minimumNumberOfCalls=10, failureRateThreshold=50%: 10 failures out of 10 calls is 100% >
    // 50%, so the breaker must trip open once the minimum evaluation window is reached.
    for (int i = 0; i < 10; i++) {
      fail(circuitBreaker);
    }

    assertThat(circuitBreaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
  }

  @Test
  void staysClosedWhenFailureRateIsBelowTheGovernedThreshold() {
    CircuitBreaker circuitBreaker = newCircuitBreaker(Duration.ofSeconds(30));

    // 4 failures out of 10 calls is 40% < the 50% failureRateThreshold, so the breaker must not
    // trip even though the minimum evaluation window (10) has been reached.
    for (int i = 0; i < 6; i++) {
      succeed(circuitBreaker);
    }
    for (int i = 0; i < 4; i++) {
      fail(circuitBreaker);
    }

    assertThat(circuitBreaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
  }

  @Test
  void openStateShortCircuitsWithoutInvokingTheGuardedCall() {
    CircuitBreaker circuitBreaker = newCircuitBreaker(Duration.ofSeconds(30));
    for (int i = 0; i < 10; i++) {
      fail(circuitBreaker);
    }
    assertThat(circuitBreaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);

    java.util.concurrent.atomic.AtomicBoolean guardedCallInvoked =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    Supplier<String> guardedCall =
        circuitBreaker.decorateSupplier(
            () -> {
              guardedCallInvoked.set(true);
              return "should not run";
            });

    assertThatThrownBy(guardedCall::get).isInstanceOf(CallNotPermittedException.class);
    assertThat(guardedCallInvoked).isFalse();
  }

  @Test
  void transitionsToHalfOpenAfterTheWaitDurationAndRecoversToClosedOnSuccess() {
    CircuitBreaker circuitBreaker = newCircuitBreaker(Duration.ofMillis(200));
    for (int i = 0; i < 10; i++) {
      fail(circuitBreaker);
    }
    assertThat(circuitBreaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);

    // Resilience4j's OPEN -> HALF_OPEN transition is triggered lazily by the next call attempt
    // (not by a passive getState() read), and that same call also consumes one of the limited
    // half-open permits. So: wait out the real wait-duration clock, then make exactly
    // permittedNumberOfCallsInHalfOpenState (3) successful calls to both trigger the transition
    // and recover the breaker.
    await().atMost(Duration.ofSeconds(2)).pollDelay(Duration.ofMillis(250)).until(() -> true);

    succeed(circuitBreaker);
    assertThat(circuitBreaker.getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
    succeed(circuitBreaker);
    succeed(circuitBreaker);

    assertThat(circuitBreaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
  }
}

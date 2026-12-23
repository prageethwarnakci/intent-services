package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Test-only synchronization hook, imported only by {@code
 * DeleteRetireLockingConcurrencyFunctionalTest}, that lets a test force and prove a specific
 * lock-contention ordering between an activation and a racing retire against the D2a {@code
 * PESSIMISTIC_WRITE} fix, instead of relying on natural thread-scheduling luck.
 *
 * <p>Registers a {@code @Primary} JDK dynamic proxy in front of the real {@link
 * IntentSpecificationRecordRepository} bean (obtained by its Spring Data JPA default bean name,
 * mirroring how {@link FailureInjectingJdbcTemplate} leaves the real delegate bean untouched and
 * adds a second, primary one). A JDK proxy is used rather than a hand-written delegate so every
 * method declared by {@code JpaRepository}/{@code JpaSpecificationExecutor} stays correct without
 * redeclaring each one; only {@code findActivationScopeForUpdate} -- the query activation issues to
 * take its {@code PESSIMISTIC_WRITE} lock -- is intercepted.
 *
 * <p>When {@link Coordinator#arm()} has been called, the proxy pauses the calling thread
 * immediately after that query returns (the lock is held in the still-open transaction at that
 * point, since the query already executed) until {@link Coordinator#release()} is called. A second
 * thread's competing locked read against an overlapping row genuinely blocks at the database level
 * for that window -- this is real lock contention, not simulated ordering. When disarmed (the
 * default), every call passes straight through with no pause, so this hook is inert for every other
 * test in this class.
 */
public final class ActivationLockPauseSupport {

  private ActivationLockPauseSupport() {}

  /** Coordinates one paused activation-lock-acquisition round trip between test threads. */
  public static final class Coordinator {

    private final AtomicReference<CountDownLatch> lockAcquired = new AtomicReference<>();
    private final AtomicReference<CountDownLatch> releaseLock = new AtomicReference<>();

    /** Arms the pause for the next {@code findActivationScopeForUpdate} call. */
    public void arm() {
      lockAcquired.set(new CountDownLatch(1));
      releaseLock.set(new CountDownLatch(1));
    }

    /** Disarms the pause; later calls pass through immediately. Always call in a finally block. */
    public void disarm() {
      lockAcquired.set(null);
      releaseLock.set(null);
    }

    /** Blocks the calling (activation) thread on the DB thread until {@link #release()}. */
    void onLockAcquired() {
      CountDownLatch acquired = lockAcquired.get();
      CountDownLatch release = releaseLock.get();
      if (acquired == null || release == null) {
        return;
      }
      acquired.countDown();
      try {
        if (!release.await(10, TimeUnit.SECONDS)) {
          throw new IllegalStateException(
              "Test did not release the paused activation lock within 10 seconds");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted while paused holding the activation lock", e);
      }
    }

    /** Blocks the test thread until the activation thread has acquired its lock and paused. */
    public void awaitLockAcquired() throws InterruptedException {
      CountDownLatch acquired = lockAcquired.get();
      if (acquired == null) {
        throw new IllegalStateException("Coordinator was not armed before awaiting the lock");
      }
      if (!acquired.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Activation did not acquire its lock within 10 seconds");
      }
    }

    /** Lets the paused activation thread resume and commit its transaction. */
    public void release() {
      CountDownLatch release = releaseLock.get();
      if (release != null) {
        release.countDown();
      }
    }
  }

  @TestConfiguration
  public static class Config {

    @Bean
    public Coordinator activationLockPauseCoordinator() {
      return new Coordinator();
    }

    @Bean
    @Primary
    public IntentSpecificationRecordRepository activationLockPausingRepository(
        @Qualifier("intentSpecificationRecordRepository")
            IntentSpecificationRecordRepository delegate,
        Coordinator coordinator) {
      InvocationHandler handler =
          (proxy, method, args) -> {
            Object result = invokeDelegate(delegate, method, args);
            if ("findActivationScopeForUpdate".equals(method.getName())) {
              coordinator.onLockAcquired();
            }
            return result;
          };
      return (IntentSpecificationRecordRepository)
          Proxy.newProxyInstance(
              IntentSpecificationRecordRepository.class.getClassLoader(),
              new Class<?>[] {IntentSpecificationRecordRepository.class},
              handler);
    }

    private static Object invokeDelegate(Object delegate, Method method, Object[] args)
        throws Throwable {
      try {
        return method.invoke(delegate, args);
      } catch (InvocationTargetException e) {
        throw e.getCause();
      }
    }
  }
}

package com.intentplatform.intentdefinitionms.persistence;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Holds the in-process stand-in for the purge lock from a thread of its own, until closed, so a
 * test can show what a run does when another replica holds the lock.
 */
final class AuditRetentionLockHolder implements AutoCloseable {

  private final ExecutorService executor = Executors.newSingleThreadExecutor();
  private final CountDownLatch release = new CountDownLatch(1);

  private AuditRetentionLockHolder() {}

  static AuditRetentionLockHolder holdOnAnotherThread() throws InterruptedException {
    AuditRetentionLockHolder holder = new AuditRetentionLockHolder();
    CountDownLatch held = new CountDownLatch(1);
    holder.executor.submit(
        () -> {
          AuditRetentionBatch.PROCESS_LOCK.lock();
          try {
            held.countDown();
            holder.release.await();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          } finally {
            AuditRetentionBatch.PROCESS_LOCK.unlock();
          }
        });
    if (!held.await(10, TimeUnit.SECONDS)) {
      throw new IllegalStateException("the lock holder did not take the lock");
    }
    return holder;
  }

  @Override
  public void close() throws InterruptedException {
    release.countDown();
    executor.shutdown();
    executor.awaitTermination(10, TimeUnit.SECONDS);
  }
}

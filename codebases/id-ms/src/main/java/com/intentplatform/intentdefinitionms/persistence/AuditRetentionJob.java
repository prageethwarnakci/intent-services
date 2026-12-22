package com.intentplatform.intentdefinitionms.persistence;

import com.intentplatform.intentdefinitionms.config.AuditRetentionProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Removes expired audit rows on a schedule (ID MS specification, audit retention). A run has two
 * steps: the allowed-read rows older than the allowed-read period, then every row older than the
 * governance period. Each step deletes the oldest such rows in batches, each batch in its own
 * transaction through {@link AuditRetentionBatch}, and ends after {@code max-batches} batches or
 * after a batch that deletes fewer rows than {@code batch-size}, so a first run on a large table
 * finishes in bounded time and the backlog is cleared over several runs.
 *
 * <p>Both cutoffs come from the one instant a run starts at, so a long run does not move them. A
 * batch that finds the purge lock held ends the run without a failure; a batch that fails rolls
 * back alone, ends the run and is counted. While {@code dry-run} is set a run counts the rows each
 * step would delete, deletes nothing and takes no lock. The job does nothing while the purge is
 * disabled.
 */
@Component
public class AuditRetentionJob {

  private static final Logger log = LoggerFactory.getLogger(AuditRetentionJob.class);

  private final AuditRetentionProperties properties;
  private final AuditRetentionBatch batch;
  private final AuditMetrics metrics;

  public AuditRetentionJob(
      AuditRetentionProperties properties, AuditRetentionBatch batch, AuditMetrics metrics) {
    this.properties = properties;
    this.batch = batch;
    this.metrics = metrics;
  }

  @Scheduled(cron = "${intent.audit.retention.cron:0 15 * * * *}", zone = "UTC")
  public void run() {
    run(Instant.now());
  }

  void run(Instant now) {
    if (!properties.enabled()) {
      return;
    }
    try {
      publishTableSize();
      boolean completed = properties.dryRun() ? countEligibleRows(now) : deleteExpiredRows(now);
      if (completed) {
        metrics.setLastSuccess(Instant.now().getEpochSecond());
      }
    } catch (RuntimeException failure) {
      // The failed batch's own transaction has rolled back; the batches before it were committed
      // on their own. The run ends and the next scheduled run starts again.
      metrics.recordPurgeFailure();
      log.warn(
          "audit retention run failed dryRun={} errorType={}",
          properties.dryRun(),
          failure.getClass().getSimpleName(),
          failure);
    }
  }

  private boolean deleteExpiredRows(Instant now) {
    Instant allowedReadCutoff = now.minus(Duration.ofDays(properties.allowedReadDays()));
    Instant governanceCutoff = now.minus(Duration.ofDays(properties.governanceDays()));

    Step allowedRead = deleteStep(AuditMetrics.ALLOWED_READ, allowedReadCutoff, true);
    if (!allowedRead.completed()) {
      logLockHeld();
      return false;
    }
    // Every allowed-read row past the governance period is also past the allowed-read period, so
    // this step needs no class predicate once the first step has finished.
    Step governance = deleteStep(AuditMetrics.GOVERNANCE, governanceCutoff, false);
    if (!governance.completed()) {
      logLockHeld();
      return false;
    }
    logStep(AuditMetrics.ALLOWED_READ, allowedRead, false);
    logStep(AuditMetrics.GOVERNANCE, governance, false);
    return true;
  }

  private Step deleteStep(String purgeClass, Instant cutoff, boolean allowedReadOnly) {
    long startedAt = System.nanoTime();
    int batchSize = properties.batchSize();
    long deleted = 0;
    int batches = 0;
    while (batches < properties.maxBatches()) {
      // The batch bean is a separate bean, called through its Spring proxy and not by this class
      // itself, so each call is a transaction of its own that has committed when it returns.
      AuditRetentionBatch.Result result = batch.deleteBatch(cutoff, allowedReadOnly, batchSize);
      if (!result.acquired()) {
        return Step.LOCK_HELD;
      }
      batches++;
      deleted += result.deleted();
      metrics.recordPurged(purgeClass, result.deleted());
      if (result.deleted() < batchSize) {
        break;
      }
    }
    return new Step(true, deleted, batches, elapsedMillis(startedAt));
  }

  /**
   * The dry run: the two classes are counted disjoint, as after the first step of a real run. The
   * governance count is the rows older than the governance cutoff less those among them that are
   * allowed reads. It subtracts and does not negate the allowed-read predicate, because the
   * negation is null for a row whose decision is null, and that row is a governance row.
   */
  private boolean countEligibleRows(Instant now) {
    Instant allowedReadCutoff = now.minus(Duration.ofDays(properties.allowedReadDays()));
    Instant governanceCutoff = now.minus(Duration.ofDays(properties.governanceDays()));

    long allowedReadStartedAt = System.nanoTime();
    long allowedRead = batch.countExpired(allowedReadCutoff, true);
    long allowedReadMillis = elapsedMillis(allowedReadStartedAt);

    long governanceStartedAt = System.nanoTime();
    long expired = batch.countExpired(governanceCutoff, false);
    long expiredAllowedReads = batch.countExpired(governanceCutoff, true);
    // Another replica may delete rows between the two counts.
    long governance = Math.max(0, expired - expiredAllowedReads);
    long governanceMillis = elapsedMillis(governanceStartedAt);

    metrics.setEligible(AuditMetrics.ALLOWED_READ, allowedRead);
    metrics.setEligible(AuditMetrics.GOVERNANCE, governance);
    logStep(AuditMetrics.ALLOWED_READ, new Step(true, allowedRead, 0, allowedReadMillis), true);
    logStep(AuditMetrics.GOVERNANCE, new Step(true, governance, 0, governanceMillis), true);
    return true;
  }

  private void publishTableSize() {
    try {
      batch.tableSizeBytes().ifPresent(metrics::setTableBytes);
    } catch (RuntimeException failure) {
      // The size is a meter, not part of the purge: a failed read does not fail the run.
      log.warn(
          "audit retention could not read the table size errorType={}",
          failure.getClass().getSimpleName());
    }
  }

  private void logStep(String purgeClass, Step step, boolean dryRun) {
    // In a dry run, deleted is the count the step would delete, and no batch runs.
    log.info(
        "audit purge class={} deleted={} batches={} dryRun={} elapsedMs={}",
        purgeClass,
        step.deleted(),
        step.batches(),
        dryRun,
        step.elapsedMillis());
  }

  private void logLockHeld() {
    log.info("audit retention run ended: the purge lock is held elsewhere");
  }

  private static long elapsedMillis(long startedAtNanos) {
    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
  }

  /**
   * What one step did. A step that found the purge lock held has not completed, and nothing of it
   * is reported.
   */
  private record Step(boolean completed, long deleted, int batches, long elapsedMillis) {

    static final Step LOCK_HELD = new Step(false, 0, 0, 0);
  }
}

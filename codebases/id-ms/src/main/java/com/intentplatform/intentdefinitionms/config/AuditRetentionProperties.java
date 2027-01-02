package com.intentplatform.intentdefinitionms.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.scheduling.support.CronExpression;

/**
 * Properties under {@code intent.audit.retention}: how long ID MS keeps its audit rows and how the
 * purge that removes them runs (ID MS specification, audit retention).
 *
 * <ul>
 *   <li>{@code enabled} ({@code INTENT_AUDIT_RETENTION_ENABLED}): runs the purge; {@code false}
 *       when unset.
 *   <li>{@code dryRun} ({@code INTENT_AUDIT_RETENTION_DRY_RUN}): counts and deletes nothing; {@code
 *       true} when unset.
 *   <li>{@code allowedReadDays} ({@code INTENT_AUDIT_RETENTION_ALLOWED_READ_DAYS}): the period of
 *       an allowed-read row; {@code null} when unset.
 *   <li>{@code governanceDays} ({@code INTENT_AUDIT_RETENTION_GOVERNANCE_DAYS}): the period of
 *       every row; {@code null} when unset.
 *   <li>{@code batchSize} ({@code INTENT_AUDIT_RETENTION_BATCH_SIZE}): rows deleted per batch, 1 to
 *       10000; {@value #DEFAULT_BATCH_SIZE} when unset.
 *   <li>{@code maxBatches} ({@code INTENT_AUDIT_RETENTION_MAX_BATCHES}): batches per step of one
 *       run, at least 1; {@value #DEFAULT_MAX_BATCHES} when unset.
 *   <li>{@code cron} ({@code INTENT_AUDIT_RETENTION_CRON}): the schedule, in UTC, of six fields
 *       with seconds first, so no macro; {@value #DEFAULT_CRON} when unset.
 * </ul>
 *
 * The defaults live in the record, not in an {@code application.yml}, so every context that binds
 * the record gets them. The validation runs whenever the record is bound, whether or not the purge
 * is enabled, so a wrong value fails the rollout and does not wait for the purge to be enabled. An
 * invalid value throws {@link IllegalArgumentException}, which stops start-up.
 */
@ConfigurationProperties(prefix = "intent.audit.retention")
public record AuditRetentionProperties(
    Boolean enabled,
    Boolean dryRun,
    Integer allowedReadDays,
    Integer governanceDays,
    Integer batchSize,
    Integer maxBatches,
    String cron) {

  /**
   * The shortest period of an allowed-read row. It is fixed in code, not configurable: a later
   * rollout gate needs 30 days of {@code enforce} records.
   */
  public static final int MINIMUM_ALLOWED_READ_DAYS = 30;

  public static final int DEFAULT_BATCH_SIZE = 5000;
  public static final int MAXIMUM_BATCH_SIZE = 10000;
  public static final int DEFAULT_MAX_BATCHES = 200;
  public static final String DEFAULT_CRON = "0 15 * * * *";

  public AuditRetentionProperties {
    enabled = enabled == null ? Boolean.FALSE : enabled;
    dryRun = dryRun == null ? Boolean.TRUE : dryRun;
    batchSize = batchSize == null ? DEFAULT_BATCH_SIZE : batchSize;
    maxBatches = maxBatches == null ? DEFAULT_MAX_BATCHES : maxBatches;
    cron = cron == null ? DEFAULT_CRON : cron;

    if (allowedReadDays != null && allowedReadDays < MINIMUM_ALLOWED_READ_DAYS) {
      throw new IllegalArgumentException(
          "intent.audit.retention.allowed-read-days must be at least "
              + MINIMUM_ALLOWED_READ_DAYS
              + " but is "
              + allowedReadDays);
    }
    if (allowedReadDays != null && governanceDays != null && governanceDays < allowedReadDays) {
      throw new IllegalArgumentException(
          "intent.audit.retention.governance-days ("
              + governanceDays
              + ") must not be under allowed-read-days ("
              + allowedReadDays
              + ")");
    }
    if (batchSize < 1 || batchSize > MAXIMUM_BATCH_SIZE) {
      throw new IllegalArgumentException(
          "intent.audit.retention.batch-size must be 1 to "
              + MAXIMUM_BATCH_SIZE
              + " but is "
              + batchSize);
    }
    if (maxBatches < 1) {
      throw new IllegalArgumentException(
          "intent.audit.retention.max-batches must be at least 1 but is " + maxBatches);
    }
    if (!hasSixFields(cron) || !CronExpression.isValidExpression(cron)) {
      throw new IllegalArgumentException(
          "intent.audit.retention.cron is not a valid cron expression of six fields: " + cron);
    }
    if (enabled && (allowedReadDays == null || governanceDays == null)) {
      throw new IllegalArgumentException(
          "intent.audit.retention.allowed-read-days and governance-days must both be set when"
              + " intent.audit.retention.enabled is true");
    }
  }

  /** The schedule has six fields, seconds first; a macro such as {@code @hourly} is not one. */
  private static boolean hasSixFields(String cron) {
    return cron.trim().split("\\s+").length == 6;
  }
}

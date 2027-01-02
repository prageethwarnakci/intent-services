package com.intentplatform.intentdefinitionms.persistence;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * The meters of the audit table: what the retention purge deleted and found, whether it is healthy,
 * how large the table is, and how many audit records could not be written. They live in a bean of
 * their own, so the webhook metrics service keeps its constructor.
 *
 * <p>A gauge reads a value this bean holds by a strong reference, so the registry never loses the
 * value to garbage collection. The eligible-row gauges and the table-size gauge are registered by
 * the first value they get: the first dry run, and the first run on PostgreSQL. Until then they are
 * absent, which is how a reader tells "never measured" from zero.
 */
@Component
public class AuditMetrics {

  /** The class of an allowed-read row, the tag value of the purge meters. */
  public static final String ALLOWED_READ = "allowed_read";

  /** The class of every other row, the tag value of the purge meters. */
  public static final String GOVERNANCE = "governance";

  private static final String CLASS_TAG = "class";

  private final MeterRegistry registry;
  private final Map<String, Counter> purgedRows = new ConcurrentHashMap<>();
  private final Map<String, AtomicLong> eligibleRows = new ConcurrentHashMap<>();
  private final Counter purgeFailures;
  private final Counter writeFailures;
  private final AtomicLong lastSuccessSeconds = new AtomicLong();
  private final AtomicLong tableBytes = new AtomicLong();
  private final AtomicBoolean tableBytesRegistered = new AtomicBoolean();

  public AuditMetrics(MeterRegistry registry) {
    this.registry = registry;
    purgedRows.put(ALLOWED_READ, purgedCounter(ALLOWED_READ));
    purgedRows.put(GOVERNANCE, purgedCounter(GOVERNANCE));
    purgeFailures = Counter.builder("id_ms_audit_purge_failure_count").register(registry);
    writeFailures = Counter.builder("id_ms_audit_write_failure_count").register(registry);
    // Zero until a run completes, so an alert on the time since the last success sees the series
    // of an instance whose purge never completes.
    Gauge.builder("id_ms_audit_purge_last_success_seconds", lastSuccessSeconds, AtomicLong::get)
        .strongReference(true)
        .register(registry);
  }

  private Counter purgedCounter(String purgeClass) {
    return Counter.builder("id_ms_audit_purged_rows_count")
        .tag(CLASS_TAG, purgeClass)
        .register(registry);
  }

  /** Adds the rows of one committed batch to the rows deleted of a class. */
  public void recordPurged(String purgeClass, long rows) {
    purgedRows.get(purgeClass).increment(rows);
  }

  /** Sets the rows the last dry run found eligible in a class. */
  public void setEligible(String purgeClass, long rows) {
    eligibleRows
        .computeIfAbsent(
            purgeClass,
            key -> {
              AtomicLong holder = new AtomicLong();
              Gauge.builder("id_ms_audit_purge_eligible_rows", holder, AtomicLong::get)
                  .tag(CLASS_TAG, key)
                  .strongReference(true)
                  .register(registry);
              return holder;
            })
        .set(rows);
  }

  /** Counts a run that a failed batch ended. */
  public void recordPurgeFailure() {
    purgeFailures.increment();
  }

  /** Sets the epoch second at which the last run completed, a dry run included. */
  public void setLastSuccess(long epochSeconds) {
    lastSuccessSeconds.set(epochSeconds);
  }

  /** Sets the size of the audit table with its indexes, read on PostgreSQL. */
  public void setTableBytes(long bytes) {
    tableBytes.set(bytes);
    if (tableBytesRegistered.compareAndSet(false, true)) {
      Gauge.builder("id_ms_audit_table_bytes", tableBytes, AtomicLong::get)
          .strongReference(true)
          .register(registry);
    }
  }

  /** Counts an audit record whose write failed. */
  public void recordWriteFailure() {
    writeFailures.increment();
  }
}

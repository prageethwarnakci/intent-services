package com.intentplatform.intentdefinitionms.security;

import java.time.Clock;
import java.util.HashSet;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reconciles the cache of service public keys with the three signing aliases (ID MS Specification
 * section 3.15, Service JWT). A run reads which key each alias now names. It is complete only when
 * all three reads succeed; only then does it evict every cached key that sits under none of the
 * three, at once, and the cache refuses such a key afterwards, even from a lookup that was running
 * while the reconciliation ran (see {@link ServiceKeyCache}). A run in which any read fails or is
 * throttled evicts nothing, counts each failed read, leaves the last-success gauge where it was and
 * leaves the retry to the next interval.
 */
public final class ServiceKeyReconciliation {

  private static final Logger log = LoggerFactory.getLogger(ServiceKeyReconciliation.class);

  private final ServiceKeyCache cache;
  private final ServiceKeyAliasSource aliases;
  private final ServiceKeyMetrics metrics;
  private final Clock clock;

  public ServiceKeyReconciliation(
      ServiceKeyCache cache,
      ServiceKeyAliasSource aliases,
      ServiceKeyMetrics metrics,
      Clock clock) {
    this.cache = cache;
    this.aliases = aliases;
    this.metrics = metrics;
    this.clock = clock;
  }

  /**
   * Runs one reconciliation.
   *
   * @return whether it was complete
   */
  public boolean reconcile() {
    Set<String> underAnAlias = new HashSet<>();
    boolean complete = true;
    for (String alias : ServiceKeyAliasSource.ALIASES) {
      try {
        String keyId = aliases.keyIdBehind(alias);
        if (keyId == null || keyId.isBlank()) {
          throw new ServiceKeyAliasReadException("no key id behind " + alias);
        }
        underAnAlias.add(keyId);
      } catch (ServiceKeyAliasReadException | RuntimeException failure) {
        complete = false;
        metrics.recordLookupFailure();
        log.warn(
            "service key reconciliation: read of {} failed errorType={}",
            alias,
            failure.getClass().getSimpleName());
      }
    }
    if (!complete) {
      return false;
    }
    for (String kid : cache.reconciled(underAnAlias)) {
      log.info("service key reconciliation: evicted the key of kid {}, under no alias", kid);
    }
    metrics.setLastSuccess(clock.instant().getEpochSecond());
    return true;
  }
}

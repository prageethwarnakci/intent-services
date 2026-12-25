package com.intentplatform.intentintelligencems.resolution;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Conditional writes on the resolution state of an intent. {@link #recordCreate} is always the
 * outermost transaction; every other operation joins the caller's transaction or opens one. Every
 * time comparison and stored time uses the database's {@code clock_timestamp()}, so a long
 * transaction cannot pass an expired lease. A missing required argument is refused before any SQL,
 * because the database server logs a row it refuses.
 */
public class ResolutionStateRepository {

  private static final Logger log = LoggerFactory.getLogger(ResolutionStateRepository.class);

  /** The condition under which a lease holder may still write. */
  private static final String HELD_CLAIM =
      """
       where intent_id = :intentId
         and state in ('pending', 'held')
         and fencing_token = :fencingToken
         and lease_expires_at > clock_timestamp()
      """;

  private final JdbcClient jdbc;
  private final TransactionTemplate transaction;
  private final ConsumedSequenceRepository consumedSequences;

  public ResolutionStateRepository(
      JdbcClient jdbc,
      PlatformTransactionManager transactionManager,
      ConsumedSequenceRepository consumedSequences) {
    this.jdbc = jdbc;
    this.transaction = new TransactionTemplate(transactionManager);
    this.consumedSequences = consumedSequences;
  }

  /**
   * Records the idempotency, sequence and state rows of an admitted create together. A refusal
   * rolls the transaction back, so it leaves no idempotency row and a replay is not dropped as a
   * repeat.
   *
   * @throws IllegalStateException if a transaction is already active, so that a refusal never rolls
   *     back a caller's work
   */
  public RecordResult recordCreate(AdmittedCreate create) {
    Objects.requireNonNull(create, "create");
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("recordCreate must be the outermost transaction");
    }
    RecordResult result =
        transaction.execute(
            status -> {
              if (insertIdempotency(create) == 0) {
                return RecordResult.DUPLICATE;
              }
              if (!consumedSequences.recordApplied(
                  create.intentId(), create.ceSource(), create.ceType(), create.ceSequence())) {
                status.setRollbackOnly();
                return RecordResult.SEQUENCE_REFUSED;
              }
              if (insertPendingState(create) == 0) {
                status.setRollbackOnly();
                return RecordResult.INTENT_EXISTS;
              }
              return RecordResult.RECORDED;
            });
    logOutcome(Level.INFO, "recordCreate", create.intentId(), result.name()).log();
    return result;
  }

  /**
   * Claims a due, unleased {@code pending} or {@code held} row and raises its fencing token. The
   * row is locked first, so the returned lease is counted from after any wait for that lock.
   */
  public Optional<Claim> claim(String intentId, String owner, Duration lease) {
    Objects.requireNonNull(intentId, "intentId");
    Objects.requireNonNull(owner, "owner");
    Objects.requireNonNull(lease, "lease");
    Supplier<Optional<Claim>> write =
        () ->
            jdbc.sql(
                    """
                    update intent_resolution_state
                       set claim_owner = :owner,
                           lease_expires_at =
                             clock_timestamp() + make_interval(secs => :leaseSeconds),
                           fencing_token = fencing_token + 1,
                           updated_at = clock_timestamp()
                     where intent_id = :intentId
                       and state in ('pending', 'held')
                       and next_try_at <= clock_timestamp()
                       and (lease_expires_at is null or lease_expires_at <= clock_timestamp())
                    returning intent_id, state, adapter_id, admitted_headers, admitted_event,
                              claim_owner, lease_expires_at, fencing_token
                    """)
                .param("intentId", intentId)
                .param("owner", owner)
                .param("leaseSeconds", seconds(lease))
                .query((row, number) -> toClaim(row))
                .optional();
    Optional<Claim> claim = lockThen(intentId, write);
    // Finding nothing to claim is routine for a polling worker, so only a claim is logged at info.
    claim.ifPresentOrElse(
        claimed ->
            logOutcome(Level.INFO, "claim", intentId, "CLAIMED")
                .addKeyValue("fencingToken", claimed.fencingToken())
                .log(),
        () -> logOutcome(Level.DEBUG, "claim", intentId, "NOT_CLAIMED").log());
    return claim;
  }

  /** Extends the lease; {@code false} means nothing was written. */
  public boolean renew(String intentId, long fencingToken, Duration lease) {
    Objects.requireNonNull(intentId, "intentId");
    Objects.requireNonNull(lease, "lease");
    return lockThenWrite(
        "renew",
        intentId,
        fencingToken,
        () ->
            jdbc.sql(
                    """
                    update intent_resolution_state
                       set lease_expires_at =
                             clock_timestamp() + make_interval(secs => :leaseSeconds),
                           updated_at = clock_timestamp()
                    """
                        + HELD_CLAIM)
                .param("leaseSeconds", seconds(lease))
                .param("intentId", intentId)
                .param("fencingToken", fencingToken)
                .update());
  }

  /** Releases the claim and waits for the next try; {@code false} means nothing was written. */
  public boolean hold(String intentId, long fencingToken, String adapterId, Duration delay) {
    Objects.requireNonNull(intentId, "intentId");
    Objects.requireNonNull(adapterId, "adapterId");
    Objects.requireNonNull(delay, "delay");
    return lockThenWrite(
        "hold",
        intentId,
        fencingToken,
        () ->
            jdbc.sql(
                    """
                    update intent_resolution_state
                       set state = 'held',
                           adapter_id = :adapterId,
                           next_try_at = clock_timestamp() + make_interval(secs => :delaySeconds),
                           claim_owner = null,
                           lease_expires_at = null,
                           updated_at = clock_timestamp()
                    """
                        + HELD_CLAIM)
                .param("adapterId", adapterId)
                .param("delaySeconds", seconds(delay))
                .param("intentId", intentId)
                .param("fencingToken", fencingToken)
                .update());
  }

  /**
   * Closes the resolution work and deletes the stored event; {@code false} means nothing was
   * written.
   */
  public boolean finish(String intentId, long fencingToken) {
    Objects.requireNonNull(intentId, "intentId");
    return lockThenWrite(
        "finish",
        intentId,
        fencingToken,
        () ->
            jdbc.sql(
                    """
                    update intent_resolution_state
                       set state = 'ready',
                           next_try_at = null,
                           claim_owner = null,
                           lease_expires_at = null,
                           admitted_headers = null,
                           admitted_event = null,
                           updated_at = clock_timestamp()
                    """
                        + HELD_CLAIM)
                .param("intentId", intentId)
                .param("fencingToken", fencingToken)
                .update());
  }

  private boolean lockThenWrite(
      String operation, String intentId, long fencingToken, IntSupplier write) {
    boolean written = lockThen(intentId, () -> write.getAsInt() == 1);
    logOutcome(Level.INFO, operation, intentId, written ? "WRITTEN" : "REFUSED")
        .addKeyValue("fencingToken", fencingToken)
        .log();
    return written;
  }

  /**
   * Locks the row, then writes with a second statement in the same transaction. A single update is
   * not enough: it computes its values before it waits for the lock, and after a wait for a holder
   * that changed nothing PostgreSQL does not check the condition again. A lease could then end
   * during the wait and still pass, or be returned already ended.
   */
  private <T> T lockThen(String intentId, Supplier<T> write) {
    return transaction.execute(
        status -> {
          jdbc.sql("select 1 from intent_resolution_state where intent_id = :intentId for update")
              .param("intentId", intentId)
              .query(Integer.class)
              .optional();
          return write.get();
        });
  }

  /** Names the operation, intent and outcome only: stored headers and events are never logged. */
  private static LoggingEventBuilder logOutcome(
      Level level, String operation, String intentId, String outcome) {
    return log.atLevel(level)
        .setMessage("Resolution state operation")
        .addKeyValue("operation", operation)
        .addKeyValue("intentId", intentId)
        .addKeyValue("outcome", outcome);
  }

  private int insertIdempotency(AdmittedCreate create) {
    return jdbc.sql(
            """
            insert into intent_resolution_idempotency (ce_id, ce_type, intent_id)
            values (:ceId, :ceType, :intentId)
            on conflict (ce_id) do nothing
            """)
        .param("ceId", create.ceId())
        .param("ceType", create.ceType())
        .param("intentId", create.intentId())
        .update();
  }

  private int insertPendingState(AdmittedCreate create) {
    return jdbc.sql(
            """
            insert into intent_resolution_state
              (intent_id, state, adapter_id, next_try_at, admitted_headers, admitted_event)
            values (:intentId, 'pending', :adapterId, clock_timestamp(), :headers, :event)
            on conflict (intent_id) do nothing
            """)
        .param("intentId", create.intentId())
        .param("adapterId", create.adapterId())
        .param("headers", create.headers())
        .param("event", create.event())
        .update();
  }

  private static double seconds(Duration duration) {
    return duration.toMillis() / 1000.0;
  }

  private static Claim toClaim(ResultSet row) throws SQLException {
    return new Claim(
        row.getString("intent_id"),
        row.getString("state"),
        row.getString("adapter_id"),
        row.getString("admitted_headers"),
        row.getString("admitted_event"),
        row.getString("claim_owner"),
        row.getObject("lease_expires_at", OffsetDateTime.class).toInstant(),
        row.getLong("fencing_token"));
  }
}

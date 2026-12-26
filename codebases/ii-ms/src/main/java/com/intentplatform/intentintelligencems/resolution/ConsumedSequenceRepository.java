package com.intentplatform.intentintelligencems.resolution;

import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The last applied {@code ce-sequence} per intent, source and type. */
public class ConsumedSequenceRepository {

  private static final Logger log = LoggerFactory.getLogger(ConsumedSequenceRepository.class);

  private final JdbcClient jdbc;

  public ConsumedSequenceRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /** Returns the last applied number, or 0 when there is none. */
  public long lastApplied(String intentId, String ceSource, String ceType) {
    requireKey(intentId, ceSource, ceType);
    return jdbc.sql(
            """
            select last_sequence from intent_resolution_consumed_sequence
             where intent_id = :intentId and ce_source = :ceSource and ce_type = :ceType
            """)
        .param("intentId", intentId)
        .param("ceSource", ceSource)
        .param("ceType", ceType)
        .query(Long.class)
        .optional()
        .orElse(0L);
  }

  /**
   * Records a number higher than the last one and returns {@code true}; an equal or lower number is
   * refused. A gap is not refused: the caller checks ordering modes that forbid one.
   */
  public boolean recordApplied(String intentId, String ceSource, String ceType, long sequence) {
    requireKey(intentId, ceSource, ceType);
    boolean recorded =
        jdbc.sql(
                    """
                insert into intent_resolution_consumed_sequence
                  (intent_id, ce_source, ce_type, last_sequence)
                values (:intentId, :ceSource, :ceType, :sequence)
                on conflict (intent_id, ce_source, ce_type) do update
                   set last_sequence = excluded.last_sequence, updated_at = clock_timestamp()
                 where intent_resolution_consumed_sequence.last_sequence < excluded.last_sequence
                """)
                .param("intentId", intentId)
                .param("ceSource", ceSource)
                .param("ceType", ceType)
                .param("sequence", sequence)
                .update()
            == 1;
    log.atInfo()
        .setMessage("Consumed sequence operation")
        .addKeyValue("operation", "recordApplied")
        .addKeyValue("intentId", intentId)
        .addKeyValue("outcome", recorded ? "RECORDED" : "REFUSED")
        .log();
    return recorded;
  }

  private static void requireKey(String intentId, String ceSource, String ceType) {
    Objects.requireNonNull(intentId, "intentId");
    Objects.requireNonNull(ceSource, "ceSource");
    Objects.requireNonNull(ceType, "ceType");
  }
}

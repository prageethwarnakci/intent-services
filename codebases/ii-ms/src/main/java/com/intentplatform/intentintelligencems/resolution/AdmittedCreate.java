package com.intentplatform.intentintelligencems.resolution;

import java.util.Objects;

/** The admitted create event that intake records; {@code adapterId} is optional. */
public record AdmittedCreate(
    String ceId,
    String ceSource,
    String ceType,
    long ceSequence,
    String intentId,
    String headers,
    String event,
    String adapterId) {

  /** Refuses a missing required field before any SQL, naming the field and no value. */
  public AdmittedCreate {
    Objects.requireNonNull(ceId, "ceId");
    Objects.requireNonNull(ceSource, "ceSource");
    Objects.requireNonNull(ceType, "ceType");
    Objects.requireNonNull(intentId, "intentId");
    Objects.requireNonNull(headers, "headers");
    Objects.requireNonNull(event, "event");
  }

  /** Leaves out the headers and the event: the event's context must never reach a log. */
  @Override
  public String toString() {
    return "AdmittedCreate[ceId="
        + ceId
        + ", ceSource="
        + ceSource
        + ", ceType="
        + ceType
        + ", ceSequence="
        + ceSequence
        + ", intentId="
        + intentId
        + ", adapterId="
        + adapterId
        + "]";
  }
}

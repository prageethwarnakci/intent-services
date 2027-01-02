package com.intentplatform.intentintelligencems.resolution;

import java.time.Instant;

/** A claimed state row. */
public record Claim(
    String intentId,
    String state,
    String adapterId,
    String admittedHeaders,
    String admittedEvent,
    String claimOwner,
    Instant leaseExpiresAt,
    long fencingToken) {

  /** Leaves out the headers and the event: the event's context must never reach a log. */
  @Override
  public String toString() {
    return "Claim[intentId="
        + intentId
        + ", state="
        + state
        + ", adapterId="
        + adapterId
        + ", claimOwner="
        + claimOwner
        + ", leaseExpiresAt="
        + leaseExpiresAt
        + ", fencingToken="
        + fencingToken
        + "]";
  }
}

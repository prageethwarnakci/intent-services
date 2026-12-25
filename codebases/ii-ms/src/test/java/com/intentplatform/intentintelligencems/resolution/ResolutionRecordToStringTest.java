package com.intentplatform.intentintelligencems.resolution;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class ResolutionRecordToStringTest {

  private static final String HEADERS = "SENSITIVE-HEADERS";
  private static final String EVENT = "SENSITIVE-EVENT";

  @Test
  void admittedCreateLeavesTheHeadersAndEventOutOfToString() {
    AdmittedCreate create =
        new AdmittedCreate("ce-1", "source", "type", 1, "intent-1", HEADERS, EVENT, null);

    assertThat(create.toString()).contains("intent-1").doesNotContain(HEADERS, EVENT);
  }

  @Test
  void claimLeavesTheHeadersAndEventOutOfToString() {
    Claim claim =
        new Claim("intent-1", "pending", null, HEADERS, EVENT, "worker-1", Instant.EPOCH, 1);

    assertThat(claim.toString()).contains("intent-1").doesNotContain(HEADERS, EVENT);
  }
}

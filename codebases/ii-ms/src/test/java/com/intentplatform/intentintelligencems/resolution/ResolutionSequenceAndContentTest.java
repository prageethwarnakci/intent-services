package com.intentplatform.intentintelligencems.resolution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.PrintWriter;
import java.io.StringWriter;
import org.junit.jupiter.api.Test;

class ResolutionSequenceAndContentTest extends ResolutionDatabaseTestSupport {

  private static final String MARKER = "SENSITIVE-CONTEXT-MARKER";

  @Test
  void lastAppliedIsZeroWhenThereIsNone() {
    assertThat(sequences.lastApplied(newId("intent"), SOURCE, TYPE)).isZero();
  }

  @Test
  void lastAppliedIsSeparatePerIntentSourceAndType() {
    String intentId = newId("intent");
    assertThat(sequences.recordApplied(intentId, SOURCE, TYPE, 3)).isTrue();

    assertThat(sequences.lastApplied(intentId, SOURCE, TYPE)).isEqualTo(3);
    assertThat(sequences.lastApplied(newId("intent"), SOURCE, TYPE)).isZero();
    assertThat(sequences.lastApplied(intentId, "urn:other", TYPE)).isZero();
    assertThat(sequences.lastApplied(intentId, SOURCE, "OtherEvent")).isZero();
    assertThat(sequences.recordApplied(intentId, "urn:other", TYPE, 1)).isTrue();
    assertThat(sequences.recordApplied(intentId, SOURCE, "OtherEvent", 2)).isTrue();
    assertThat(sequences.lastApplied(intentId, SOURCE, TYPE)).isEqualTo(3);
  }

  @Test
  void lastAppliedNeverFallsAndAGapIsAccepted() {
    String intentId = newId("intent");
    assertThat(sequences.recordApplied(intentId, SOURCE, TYPE, 5)).isTrue();

    assertThat(sequences.recordApplied(intentId, SOURCE, TYPE, 5)).isFalse();
    assertThat(sequences.recordApplied(intentId, SOURCE, TYPE, 2)).isFalse();
    assertThat(sequences.lastApplied(intentId, SOURCE, TYPE)).isEqualTo(5);
    assertThat(sequences.recordApplied(intentId, SOURCE, TYPE, 9_999_999_999L)).isTrue();
    assertThat(sequences.lastApplied(intentId, SOURCE, TYPE)).isEqualTo(9_999_999_999L);
  }

  @Test
  void theStoredHeadersAndEventReadBackUnchanged() {
    // The JSON escape for U+0000, as six characters of text.
    String escapedNul = "\\" + "u0000";
    String event =
        "{ \"z\":1.50e+3, \"a\": -0.0,\"big\":123456789012345678901234567890.10,"
            + "\"nul\":\""
            + escapedNul
            + "\",\"z\":2 }";
    String headers = "{\"ce-subject\":\"" + escapedNul + "\",\"b\":\"1\",\"a\":\"2\"}";
    String intentId = newId("intent");

    states.recordCreate(
        new AdmittedCreate(newId("ce"), SOURCE, TYPE, 1, intentId, headers, event, null));

    assertThat(row(intentId))
        .containsEntry("admitted_headers", headers)
        .containsEntry("admitted_event", event);
    Claim claim = claimed(intentId);
    assertThat(claim.admittedHeaders()).isEqualTo(headers);
    assertThat(claim.admittedEvent()).isEqualTo(event);
  }

  @Test
  void aConstraintErrorHoldsNoPartOfTheEventOrHeaders() {
    String intentId = newId("leak");
    AdmittedCreate create =
        new AdmittedCreate(
            newId("ce"),
            SOURCE,
            TYPE,
            1,
            intentId,
            "{\"h\":\"" + MARKER + "\"}",
            "{\"c\":\"" + MARKER + "\"}",
            null);
    sql()
        .execute(
            "alter table intent_resolution_state add constraint ck_test_leak"
                + " check (intent_id not like 'leak-%') not valid");
    Throwable thrown;
    try {
      thrown = catchThrowable(() -> states.recordCreate(create));
    } finally {
      sql().execute("alter table intent_resolution_state drop constraint ck_test_leak");
    }

    StringWriter trace = new StringWriter();
    assertThat(thrown).isNotNull();
    thrown.printStackTrace(new PrintWriter(trace));
    assertThat(trace.toString()).contains("ck_test_leak").doesNotContain(MARKER);
  }
}

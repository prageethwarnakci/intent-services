package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection.Stage;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Reply;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Request;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What a caller-chosen request path can do to the audit record and to its log lines (OpenSpec
 * change {@code id-ms-group-authorization-phase-2-observe}, hardening pass of issue 652, point 9;
 * capability {@code id-ms-group-audit-record}; ADR-021 14.1):
 *
 * <ul>
 *   <li>the {@code operation} and {@code resource_id} columns hold 128 characters, so a longer path
 *       is cut at 128 instead of failing the insert and losing the record, whatever the route's
 *       answer is (the route's normal {@code 404} or {@code 403}, unchanged);
 *   <li>the {@code audit ...} log lines are space-separated {@code key=value} pairs, so a path
 *       holding {@code =} must not add a field or end a value early. The test reads each line as
 *       its pairs and requires the fixed keys in order, one {@code =} per pair.
 * </ul>
 *
 * A test class implements this interface by extending one of the group injection bases, which
 * provide the public methods the contract asks for and the audit write failure of {@link Stage}.
 */
public interface GroupAuditPathBoundsContract {

  String BASE = GroupFunctionalTestBase.SPEC_BASE;
  String CALLER = "path-bounds-caller";
  int COLUMN = 128;
  String UNKNOWN = "/unknown-route/";

  Reply sendOnce(String method, String target, Request request);

  List<IdMsAuditRecord> rowsFor(String correlationId);

  /** The log capture of the test. */
  GroupLogCapture capturedLogs();

  private static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  private static String devops() {
    return GroupTestTokens.withRoles(List.of("devops"), CALLER);
  }

  // ---- the column bound ------------------------------------------------------------------------

  @Test
  @DisplayName("Path bounds: a long unknown route is one record cut at 128, the answer unchanged")
  default void aLongUnknownRouteIsOneRecordCutAtTheColumnLength() {
    String segment = "a".repeat(300);
    Reply shortRoute = sendOnce("GET", UNKNOWN + "a", Request.with(busops()).group("g1"));

    Reply reply = sendOnce("GET", UNKNOWN + segment, Request.with(busops()).group("g1"));

    assertThat(reply.status()).as("the route's normal answer").isEqualTo(shortRoute.status());
    List<IdMsAuditRecord> rows = rowsFor(reply.correlationId());
    assertThat(rows).as("the records of the request: %s", reply.shortBody()).hasSize(1);
    String expectedOperation = ("GET " + UNKNOWN + segment).substring(0, COLUMN);
    assertThat(rows.get(0).getOperation()).isEqualTo(expectedOperation).hasSize(COLUMN);
    assertThat(rows.get(0).getResourceId()).isEqualTo("a".repeat(COLUMN));
    assertThat(rows.get(0).getGroupId()).isEqualTo("g1");
    assertThat(rowsFor(shortRoute.correlationId())).as("the control: a short route").hasSize(1);
  }

  @Test
  @DisplayName(
      "Path bounds: a long unknown route with no header is one record, the answer unchanged")
  default void aLongUnknownRouteWithNoHeaderIsOneRecordCutAtTheColumnLength() {
    String segment = "b".repeat(300);
    Reply shortRoute = sendOnce("GET", UNKNOWN + "b", Request.with(busops()));

    Reply reply = sendOnce("GET", UNKNOWN + segment, Request.with(busops()));

    assertThat(reply.status()).as("the route's normal answer").isEqualTo(shortRoute.status());
    assertThat(reply.body().contains("GROUP_CONTEXT_REQUIRED"))
        .as("the same answer")
        .isEqualTo(shortRoute.body().contains("GROUP_CONTEXT_REQUIRED"));
    List<IdMsAuditRecord> rows = rowsFor(reply.correlationId());
    assertThat(rows).as("the records of the request: %s", reply.shortBody()).hasSize(1);
    assertThat(rows.get(0).getOperation())
        .isEqualTo(("GET " + UNKNOWN + segment).substring(0, COLUMN));
    assertThat(rows.get(0).getReasonCode()).isEqualTo("GROUP_CONTEXT_REQUIRED");
    assertThat(rowsFor(shortRoute.correlationId())).hasSize(1);
  }

  @Test
  @DisplayName("Path bounds: a state change on a long id keeps its record, cut at 128")
  default void aStateChangeOnALongIdKeepsItsRecordCutAtTheColumnLength() {
    String id = "c".repeat(300);

    Reply reply =
        sendOnce("DELETE", BASE + "/" + id, Request.with(devops()).group("g2").ifMatch("\"1\""));

    assertThat(reply.status()).as("a retire of an unknown specification").isEqualTo(404);
    List<IdMsAuditRecord> rows = rowsFor(reply.correlationId());
    assertThat(rows).as("the records of the request: %s", reply.shortBody()).hasSize(1);
    assertThat(rows.get(0).getOperation()).isEqualTo("RETIRE_ACTIVE_SPECIFICATION");
    assertThat(rows.get(0).getResourceId()).isEqualTo("c".repeat(COLUMN));
    assertThat(rows.get(0).getResult()).isEqualTo("FAILURE");
    assertThat(rows.get(0).getGroupId()).isEqualTo("g2");
  }

  // ---- the log lines ---------------------------------------------------------------------------

  /** The audit line of the request, split into its pairs; the keys must be exactly {@code keys}. */
  private Map<String, String> pairs(String prefix, String correlationId, List<String> keys) {
    List<String> lines =
        capturedLogs().lines().stream()
            .filter(line -> line.startsWith(prefix))
            .filter(line -> line.contains("correlationId=" + correlationId))
            .toList();
    assertThat(lines).as("the %s line of the request", prefix).hasSize(1);
    String[] tokens = lines.get(0).substring(prefix.length()).split(" ", -1);
    assertThat(tokens)
        .as("one token per pair, so no value holds a space: %s", lines.get(0))
        .hasSize(keys.size());
    Map<String, String> pairs = new LinkedHashMap<>();
    for (int i = 0; i < tokens.length; i++) {
      int equals = tokens[i].indexOf('=');
      assertThat(equals).as("token %s of %s", tokens[i], lines.get(0)).isPositive();
      assertThat(tokens[i].indexOf('=', equals + 1))
          .as("one = per pair, so no value holds one: %s", lines.get(0))
          .isEqualTo(-1);
      pairs.put(tokens[i].substring(0, equals), tokens[i].substring(equals + 1));
    }
    assertThat(List.copyOf(pairs.keySet())).as("the keys of %s", lines.get(0)).isEqualTo(keys);
    return pairs;
  }

  List<String> AUDIT_KEYS =
      List.of("operation", "resourceId", "correlationId", "result", "reasonCode");

  List<String> AUDIT_FAILED_KEYS =
      List.of("operation", "resourceId", "correlationId", "result", "reasonCode", "errorType");

  @ParameterizedTest(name = "the path {0} cannot split or forge a field of the audit line")
  @ValueSource(
      strings = {
        "/unknown-route/a=b",
        "/unknown-route/a%20b",
        "/unknown-route/x=y%20z=w",
        "/unknown-route/resourceId=forged",
        "/unknown-route/a=b/correlationId=forged/result=SUCCESS"
      })
  @DisplayName("Path bounds: the audit line of an unusual path is still its five pairs")
  default void theAuditLineOfAnUnusualPathIsStillItsFivePairs(String target) {
    Reply reply = sendOnce("GET", target, Request.with(busops()).group("g1"));

    Map<String, String> pairs = pairs("audit ", reply.correlationId(), AUDIT_KEYS);

    assertThat(pairs.get("operation")).startsWith("GET").contains("/unknown-route/");
    assertThat(pairs.get("correlationId")).isEqualTo(reply.correlationId());
    assertThat(pairs.get("result")).isIn("SUCCESS", "FAILURE");
  }

  @ParameterizedTest(name = "the path {0} cannot split or forge a field of the failed-write line")
  @ValueSource(strings = {"/unknown-route/a=b", "/unknown-route/x=y%20z=w"})
  @DisplayName("Path bounds: the audit line of a failed write is still its six pairs")
  default void theAuditLineOfAFailedWriteIsStillItsSixPairs(String target) {
    GroupFailureInjection.arm(Stage.AUDIT_WRITE);

    Reply reply = sendOnce("GET", target, Request.with(busops()).group("g1"));

    Map<String, String> pairs =
        pairs("audit persistence failed ", reply.correlationId(), AUDIT_FAILED_KEYS);
    assertThat(pairs.get("operation")).startsWith("GET").contains("/unknown-route/");
    assertThat(pairs.get("errorType")).isEqualTo("DataAccessResourceFailureException");
    assertThat(rowsFor(reply.correlationId())).as("the write was refused").isEmpty();
  }

  @Test
  @DisplayName("Path bounds: the decision line of an unusual path holds the route template only")
  default void theDecisionLineOfAnUnusualPathHoldsTheRouteTemplateOnly() {
    Reply reply = sendOnce("GET", UNKNOWN + "a=b%20c=d", Request.with(busops()).group("g1"));

    List<String> lines = capturedLogs().decisionLines(reply.correlationId());

    assertThat(lines).hasSize(1);
    String line = lines.get(0);
    assertThat(line).contains(" route=unmatched ").doesNotContain("unknown-route");
    String[] tokens = line.substring("group decision ".length()).split(" ", -1);
    assertThat(tokens)
        .allSatisfy(
            token ->
                assertThat(token.chars().filter(c -> c == '=').count())
                    .as("one = in the token %s of %s", token, line)
                    .isEqualTo(1));
  }
}

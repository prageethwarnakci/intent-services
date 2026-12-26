package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupChainProbe.Failure;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Reply;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Request;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpMethod;

/**
 * What the decision record is when the chain throws after an allowed check (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, hardening pass of issue 652, point 8; capability
 * {@code id-ms-group-audit-record}). A {@link GroupChainProbe} after the security chain throws, so
 * the group-context filter sees the exception come back from the chain it called:
 *
 * <ul>
 *   <li>a failure that nothing in the chain answers leaves exactly one decision record, with result
 *       {@code FAILURE}: never none (the request would leave no trace) and never two;
 *   <li>a failure with an access denial among its causes is answered by the access-denied handling,
 *       which writes the one record, so the filter writes no second one.
 * </ul>
 *
 * A test class implements this interface by extending one of the group bases and importing {@link
 * GroupChainProbe.Config}; it runs the same cases in {@code observe} and {@code enforce}.
 */
public interface GroupChainFailureContract {

  String BASE = GroupFunctionalTestBase.SPEC_BASE;
  String GROUP = "g1";
  String CALLER = "chain-failure-caller";

  Reply send(HttpMethod method, String path, Request request);

  List<IdMsAuditRecord> rowsFor(String correlationId);

  /** The log capture of the test. */
  GroupLogCapture capturedLogs();

  /**
   * The decision an allowed request carries in this mode: {@code ALLOW} or {@code OBSERVE_ALLOW}.
   */
  String allowDecision();

  private static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  private static Request list(Failure failure) {
    Request request = Request.with(busops()).group(GROUP);
    return failure == null
        ? request
        : request.header(GroupChainProbe.FAILURE_HEADER, failure.headerValue());
  }

  @Test
  @DisplayName(
      "Chain failure: with nothing thrown the probe is passive and the read has one record")
  default void withNothingThrownTheReadHasOneRecord() {
    Reply reply = send(HttpMethod.GET, BASE + "?offset=0&limit=20", list(null));

    assertThat(reply.status()).isEqualTo(200);
    List<IdMsAuditRecord> rows = rowsFor(reply.correlationId());
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0).getResult()).isEqualTo("SUCCESS");
    assertThat(rows.get(0).getDecision()).isEqualTo(allowDecision());
    assertThat(capturedLogs().decisionLines(reply.correlationId())).hasSize(1);
  }

  @ParameterizedTest(name = "a {0} thrown after an allowed check leaves one FAILURE record")
  @EnumSource(
      value = Failure.class,
      names = {"IO", "SERVLET", "RUNTIME"})
  @DisplayName("Chain failure: a failure nothing answers leaves exactly one FAILURE record")
  default void aFailureNothingAnswersLeavesExactlyOneFailureRecord(Failure failure) {
    Reply reply = send(HttpMethod.GET, BASE + "?offset=0&limit=20", list(failure));

    assertThat(reply.status()).as("the container answers: %s", reply.shortBody()).isEqualTo(500);
    List<IdMsAuditRecord> rows = rowsFor(reply.correlationId());
    assertThat(rows).as("the records of the request").hasSize(1);
    IdMsAuditRecord row = rows.get(0);
    assertThat(row.getResult()).isEqualTo("FAILURE");
    assertThat(row.getDecision()).isEqualTo(allowDecision());
    assertThat(row.getGroupId()).isEqualTo(GROUP);
    assertThat(row.getCallerIdentity()).isEqualTo(CALLER);
    List<String> decisionLines = capturedLogs().decisionLines(reply.correlationId());
    assertThat(decisionLines).as("the decision log line, once").hasSize(1);
    assertThat(decisionLines.get(0)).contains("decision=" + allowDecision()).contains("status=500");
  }

  @Test
  @DisplayName("Chain failure: a failure on a state change leaves one FAILURE record for it")
  default void aFailureOnAStateChangeLeavesOneFailureRecord() {
    Reply reply =
        send(
            HttpMethod.POST,
            BASE,
            Request.with(busops())
                .group(GROUP)
                .body("{\"specKey\": \"shared-slice\", \"name\": \"Never Created\"}")
                .header(GroupChainProbe.FAILURE_HEADER, Failure.IO.headerValue()));

    assertThat(reply.status()).isEqualTo(500);
    List<IdMsAuditRecord> rows = rowsFor(reply.correlationId());
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0).getOperation()).isEqualTo("CREATE_SPECIFICATION");
    assertThat(rows.get(0).getResult()).isEqualTo("FAILURE");
    assertThat(rows.get(0).getDecision()).isEqualTo(allowDecision());
  }

  @Test
  @DisplayName("Chain failure: an access denial among the causes is answered once, with one record")
  default void anAccessDenialAmongTheCausesIsAnsweredOnceWithOneRecord() {
    Reply reply =
        send(HttpMethod.GET, BASE + "?offset=0&limit=20", list(Failure.ACCESS_DENIED_CAUSE));

    assertThat(reply.status())
        .as("the access-denied handling answers: %s", reply.shortBody())
        .isEqualTo(403);
    assertThat(reply.body()).contains("INSUFFICIENT_ROLE");
    List<IdMsAuditRecord> rows = rowsFor(reply.correlationId());
    assertThat(rows).as("the records of the request").hasSize(1);
    IdMsAuditRecord row = rows.get(0);
    assertThat(row.getResult()).isEqualTo("FAILURE");
    assertThat(row.getReasonCode()).isEqualTo("INSUFFICIENT_ROLE");
    assertThat(row.getDecision()).isEqualTo(allowDecision());
    List<String> decisionLines = capturedLogs().decisionLines(reply.correlationId());
    assertThat(decisionLines).as("the decision log line, once").hasSize(1);
    assertThat(decisionLines.get(0)).contains("status=403");
  }
}

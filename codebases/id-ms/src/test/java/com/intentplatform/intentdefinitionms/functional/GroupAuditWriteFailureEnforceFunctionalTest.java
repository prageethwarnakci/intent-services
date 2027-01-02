package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection.Stage;
import com.intentplatform.intentdefinitionms.functional.support.GroupInjectionEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.functional.support.LostRecordLine;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The audit write fails under {@code enforce} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.7; capability {@code id-ms-group-audit},
 * requirement "The audit record is best effort and the loss is bounded"; ADR-021 14.1): the
 * response is unchanged, the failure is logged at ERROR, the decision is still in the structured
 * log line and the row is not stored. The audit store rejects the decision and failure records
 * through {@link GroupFailureInjection.Stage#AUDIT_WRITE}: every {@code save} on the audit
 * repository throws a data access exception.
 *
 * <p>The success record of a state change is not written through the repository (ID MS
 * specification 3.18), so it is not refused here; see {@code
 * AuditWriteFailureRecordKindsFunctionalTest}. The failure is thrown by the repository, ahead of
 * any transaction, so a failing write in the middle of a business transaction (a database that is
 * down for the whole request) is not what this class tests; the denial and read paths against a
 * real database failure are in {@link GroupAuditOutageFunctionalTest}. H2 in PostgreSQL mode.
 */
class GroupAuditWriteFailureEnforceFunctionalTest extends GroupInjectionEnforceFunctionalTestBase {

  private static final String CALLER = "audit-failure-enforce-caller";

  private static String token(String... roles) {
    return GroupTestTokens.withRoles(List.of(roles), CALLER);
  }

  private boolean auditWriteFailureLogged(String correlationId) {
    return logs.events().stream()
        .filter(event -> event.getLevel() == Level.ERROR)
        .anyMatch(
            event ->
                event.getFormattedMessage().contains("audit persistence failed")
                    && event.getFormattedMessage().contains(correlationId));
  }

  private void assertLostLineIdentity(String correlationId) {
    logs.events().stream()
        .filter(event -> event.getLevel() == Level.ERROR)
        .map(event -> event.getFormattedMessage())
        .filter(message -> message.contains("audit persistence failed"))
        .filter(message -> message.contains(correlationId))
        .forEach(LostRecordLine::assertCarriesRecordIdentity);
  }

  @Test
  @DisplayName(
      "Audit failure, enforce: an allowed read is answered as before and its decision is logged")
  void anAllowedReadIsAnsweredAsBefore() {
    GroupFailureInjection.arm(Stage.AUDIT_WRITE);

    Reply reply = list(Request.with(token("busops")).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(GroupFailureInjection.reached(Stage.AUDIT_WRITE))
        .as("the decision record was attempted through the audit repository")
        .isPositive();
    assertThat(rowsFor(reply.correlationId())).as("the row was not stored").isEmpty();
    assertThat(auditWriteFailureLogged(reply.correlationId())).isTrue();
    assertLostLineIdentity(reply.correlationId());
    assertThat(String.join("\n", logs.decisionLines(reply.correlationId())))
        .contains("groupId=g1")
        .contains("decision=ALLOW")
        .contains("policyVersion=" + FIXTURE.sha256());
  }

  @Test
  @DisplayName("Audit failure, enforce: a denial is still the same 403 and its decision is logged")
  void aDenialIsAnsweredAsBefore() {
    GroupFailureInjection.arm(Stage.AUDIT_WRITE);

    Reply reply = list(Request.with(token("devops")).group(GROUP_ONE));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_ROLE_MISMATCH");
    assertThat(GroupFailureInjection.reached(Stage.AUDIT_WRITE)).isPositive();
    assertThat(rowsFor(reply.correlationId())).isEmpty();
    assertThat(auditWriteFailureLogged(reply.correlationId())).isTrue();
    assertLostLineIdentity(reply.correlationId());
    assertThat(String.join("\n", logs.decisionLines(reply.correlationId())))
        .contains("decision=DENY")
        .contains("reasonCode=GROUP_ROLE_MISMATCH")
        .contains("groupId=g1");
  }

  @Test
  @DisplayName("Audit failure, enforce: a missing header is still the same 403 and is logged")
  void aMissingHeaderIsAnsweredAsBefore() {
    GroupFailureInjection.arm(Stage.AUDIT_WRITE);

    Reply reply = list(Request.with(token("busops")));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_CONTEXT_REQUIRED");
    assertThat(rowsFor(reply.correlationId())).isEmpty();
    assertThat(String.join("\n", logs.decisionLines(reply.correlationId())))
        .contains("decision=DENY")
        .contains("reasonCode=GROUP_CONTEXT_REQUIRED");
  }

  @Test
  @DisplayName(
      "Audit failure, enforce: the success record of a create is written by the service, not the repository")
  void aCreateStoresItsSuccessRecordOutsideTheRepository() {
    long recordsBefore = recordRepository.count();
    GroupFailureInjection.arm(Stage.AUDIT_WRITE);

    Reply created = createDraftAs(token("devops"), GROUP_TWO, SHARED_KEY);

    assertThat(created.status()).as(created.shortBody()).isEqualTo(201);
    assertThat(recordRepository.count()).isEqualTo(recordsBefore + 1);
    assertThat(rowsFor(created.correlationId()))
        .as("the success record is written with plain JDBC in the transaction of the change")
        .hasSize(1);
    assertThat(auditWriteFailureLogged(created.correlationId())).isFalse();
    assertThat(String.join("\n", logs.decisionLines(created.correlationId())))
        .contains("decision=ALLOW");
  }

  @Test
  @DisplayName(
      "Audit failure, enforce: with the store healthy again the next decision is stored, the lost one is not")
  void theLostDecisionIsNotRecoveredWhenTheStoreReturns() {
    GroupFailureInjection.arm(Stage.AUDIT_WRITE);
    Reply lost = list(Request.with(token("busops")).group(GROUP_ONE));
    GroupFailureInjection.disarm();

    Reply next = list(Request.with(token("busops")).group(GROUP_ONE));

    assertThat(rowsFor(lost.correlationId())).as("no retry, buffer or queue").isEmpty();
    check(onlyRowFor(next)).decision("ALLOW").group("g1");
  }
}

package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection.Stage;
import com.intentplatform.intentdefinitionms.functional.support.GroupInjectionObserveFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.functional.support.LostRecordLine;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The audit write fails under {@code observe} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.7; capability {@code id-ms-group-audit},
 * requirement "The audit record is best effort and the loss is bounded"; ID-AC-031, ID-AC-033): the
 * response is today's, the failure is logged at ERROR and the would-be decision is still in the
 * structured log line. See {@link GroupAuditWriteFailureEnforceFunctionalTest} for how the write is
 * made to fail and what it does not cover.
 */
class GroupAuditWriteFailureObserveFunctionalTest extends GroupInjectionObserveFunctionalTestBase {

  private static final String CALLER = "audit-failure-observe-caller";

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
  @DisplayName("Audit failure, observe: a request the group check would deny is answered as before")
  void aWouldBeDenialIsAnsweredAsBefore() {
    GroupFailureInjection.arm(Stage.AUDIT_WRITE);

    Reply reply = list(Request.with(token("busops")));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.body()).doesNotContain("GROUP_");
    assertThat(GroupFailureInjection.reached(Stage.AUDIT_WRITE)).isPositive();
    assertThat(rowsFor(reply.correlationId())).isEmpty();
    assertThat(auditWriteFailureLogged(reply.correlationId())).isTrue();
    assertLostLineIdentity(reply.correlationId());
    assertThat(String.join("\n", logs.decisionLines(reply.correlationId())))
        .contains("decision=OBSERVE_DENY")
        .contains("reasonCode=GROUP_CONTEXT_REQUIRED")
        .contains("policyVersion=" + FIXTURE.sha256());
  }

  @Test
  @DisplayName(
      "Audit failure, observe: a request the group check would allow is answered as before")
  void aWouldBeAllowIsAnsweredAsBefore() {
    GroupFailureInjection.arm(Stage.AUDIT_WRITE);

    Reply reply = list(Request.with(token("busops")).group(GROUP_ONE));

    assertThat(reply.status()).isEqualTo(200);
    assertThat(GroupFailureInjection.reached(Stage.AUDIT_WRITE))
        .as("the decision record was attempted and refused")
        .isPositive();
    assertThat(rowsFor(reply.correlationId())).isEmpty();
    assertThat(auditWriteFailureLogged(reply.correlationId())).isTrue();
    assertLostLineIdentity(reply.correlationId());
    assertThat(String.join("\n", logs.decisionLines(reply.correlationId())))
        .contains("decision=OBSERVE_ALLOW")
        .contains("groupId=g1");
  }

  @Test
  @DisplayName("Audit failure, observe: a refusal by the token's roles is the same 403")
  void aRefusalByTheTokensRolesIsTheSame403() {
    GroupFailureInjection.arm(Stage.AUDIT_WRITE);

    Reply reply = list(Request.with(GroupTestTokens.withEmptyRoles(CALLER)).group(GROUP_ONE));

    assertThat(reply.status()).isEqualTo(403);
    assertThat(json(reply).path("reason").asText()).isEqualTo("INSUFFICIENT_ROLE");
    assertThat(GroupFailureInjection.reached(Stage.AUDIT_WRITE)).isPositive();
    assertThat(rowsFor(reply.correlationId())).isEmpty();
    assertThat(auditWriteFailureLogged(reply.correlationId())).isTrue();
    assertLostLineIdentity(reply.correlationId());
  }

  @Test
  @DisplayName(
      "Audit failure, observe: the success record of a create is written by the service, not the repository")
  void aCreateStoresItsSuccessRecordOutsideTheRepository() {
    long recordsBefore = recordRepository.count();
    GroupFailureInjection.arm(Stage.AUDIT_WRITE);

    Reply created = createDraftAs(token("devops"), GROUP_TWO, SHARED_KEY);

    assertThat(created.status()).isEqualTo(201);
    assertThat(recordRepository.count()).isEqualTo(recordsBefore + 1);
    assertThat(rowsFor(created.correlationId()))
        .as("the success record is written with plain JDBC in the transaction of the change")
        .hasSize(1);
    assertThat(auditWriteFailureLogged(created.correlationId())).isFalse();
  }
}

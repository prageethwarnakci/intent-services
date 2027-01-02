package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection.Stage;
import com.intentplatform.intentdefinitionms.functional.support.GroupInjectionOffFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The audit write fails under {@code off} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.7; capability {@code id-ms-group-audit},
 * requirement "The audit record is best effort and the loss is bounded"): the existing audit
 * writers are unchanged, a failed decision or failure record is logged at ERROR and swallowed, the
 * response is unchanged, and no group decision is logged because none is taken. The create case
 * follows ID-AC-059: the success record does not go through the repository.
 */
class GroupAuditWriteFailureOffFunctionalTest extends GroupInjectionOffFunctionalTestBase {

  private static final String CALLER = "audit-failure-off-caller";

  @Test
  @DisplayName(
      "Audit failure, off: the success record of a create is written by the service, not the repository")
  void aCreateStoresItsSuccessRecordOutsideTheRepository() {
    long recordsBefore = recordRepository.count();
    GroupFailureInjection.arm(Stage.AUDIT_WRITE);

    Reply created =
        createDraftAs(GroupTestTokens.withRoles(List.of("devops"), CALLER), GROUP_TWO, SHARED_KEY);

    assertThat(created.status()).as(created.shortBody()).isEqualTo(201);
    assertThat(recordRepository.count()).isEqualTo(recordsBefore + 1);
    assertThat(rowsFor(created.correlationId()))
        .as("the success record is written with plain JDBC in the transaction of the change")
        .hasSize(1);
    assertThat(
            logs.events().stream()
                .filter(event -> event.getLevel() == Level.ERROR)
                .anyMatch(
                    event ->
                        event.getFormattedMessage().contains("audit persistence failed")
                            && event.getFormattedMessage().contains(created.correlationId())))
        .isFalse();
    assertThat(logs.decisionLines(created.correlationId()))
        .as("no group decision under off")
        .isEmpty();
  }

  @Test
  @DisplayName("Audit failure, off: a refusal is still the same 403")
  void aRefusalIsStillTheSame403() {
    GroupFailureInjection.arm(Stage.AUDIT_WRITE);

    Reply reply = list(Request.with(GroupTestTokens.withEmptyRoles(CALLER)).group(GROUP_TWO));

    assertThat(reply.status()).isEqualTo(403);
    assertThat(json(reply).path("reason").asText()).isEqualTo("INSUFFICIENT_ROLE");
    assertThat(rowsFor(reply.correlationId())).isEmpty();
  }
}

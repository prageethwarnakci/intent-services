package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.ActivationLockPauseSupport;
import com.intentplatform.intentdefinitionms.functional.support.ActivationLockPauseSupport.Coordinator;
import com.intentplatform.intentdefinitionms.functional.support.GroupObserveFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.functional.support.HeldActivationScope;
import com.intentplatform.intentdefinitionms.functional.support.HeldActivationScope.Outcome;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;

/**
 * ID-AC-024 and ID-AC-122: a request that has a group reason and then loses a row lock is answered
 * {@code 409 CONCURRENT_MODIFICATION}, and its FAILURE audit record carries the group reason, not
 * {@code CONCURRENT_MODIFICATION}. Under group mode {@code observe} a request without {@code
 * x-group-id} is served as before and its record holds the reason it would have had under {@code
 * enforce}, {@code GROUP_CONTEXT_REQUIRED}. The lock loss is real: another activation of the same
 * specification holds the activation-scope lock. The contrast is the same loss without a group
 * reason, whose record holds {@code CONCURRENT_MODIFICATION} ({@code
 * ConcurrentModificationFunctionalTest} and {@code ActivationLostLockFunctionalTest}).
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties =
        "spring.datasource.url=jdbc:h2:mem:intent-lost-lock-group-reason;MODE=PostgreSQL;"
            + "DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=300")
@Import(ActivationLockPauseSupport.Config.class)
class LostLockGroupReasonFunctionalTest extends GroupObserveFunctionalTestBase {

  private static final String CALLER = "lost-lock-group-caller";

  @Autowired private Coordinator coordinator;

  private String devops() {
    return GroupTestTokens.withRoles(List.of("devops"), CALLER);
  }

  @Test
  void aLostLockRecordCarriesTheGroupReasonOfTheRequest() throws Exception {
    String key = uniqueKey("llg");
    String winnerDraft = draftIdOf(createDraftAs(devops(), null, key));
    Reply contestedCreated = createDraftAs(devops(), null, key);
    String contestedDraft = draftIdOf(contestedCreated);
    String winnerEtag =
        recordRepository.findAll().stream()
            .filter(row -> winnerDraft.equals(row.getDraftId()))
            .findFirst()
            .orElseThrow()
            .getEtag();
    String contestedEtag =
        recordRepository.findAll().stream()
            .filter(row -> contestedDraft.equals(row.getDraftId()))
            .findFirst()
            .orElseThrow()
            .getEtag();
    Request competing =
        Request.with(devops())
            .ifMatch(contestedEtag)
            .body("{\"specKey\": \"" + key + "\", \"name\": \"Replaced By The Loser\"}");

    Outcome outcome =
        HeldActivationScope.contest(
            coordinator,
            () ->
                send(
                        HttpMethod.PUT,
                        SPEC_BASE + "/draft/" + winnerDraft,
                        Request.with(devops()).ifMatch(winnerEtag).body(activationBody(key)))
                    .response(),
            () ->
                send(HttpMethod.PUT, SPEC_BASE + "/draft/" + contestedDraft, competing).response());

    assertThat(outcome.loser().getStatusCode().value()).isEqualTo(409);
    assertThat(readTree(outcome.loser().getBody()).path("reason").asText())
        .isEqualTo("CONCURRENT_MODIFICATION");
    List<IdMsAuditRecord> rows = rowsFor(competing.correlationId());
    assertThat(rows)
        .as("the audit records of the request that lost the lock")
        .filteredOn(row -> "FAILURE".equals(row.getResult()))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getOperation()).isEqualTo("REPLACE_DRAFT_SPECIFICATION");
              assertThat(row.getResourceId()).isEqualTo(contestedDraft);
              assertThat(row.getReasonCode())
                  .as("the group reason, not the reason of the lost lock")
                  .isEqualTo("GROUP_CONTEXT_REQUIRED");
            });
    assertThat(rows)
        .extracting(IdMsAuditRecord::getReasonCode)
        .doesNotContain("CONCURRENT_MODIFICATION");
  }
}

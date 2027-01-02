package com.intentplatform.intentdefinitionms.functional.support;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/**
 * The If-Match check runs before the lifecycle-state check on the draft routes (ID-AC-113; ID MS
 * specification 3.15, "Evaluation order"): on an {@code ACTIVE} or {@code RETIRED} record a missing
 * {@code If-Match} answers 428 and a stale one 412, and only the current ETag reaches the 409 state
 * refusal. The same cases run in every group mode; a subclass registers the rules file of its mode.
 * The caller belongs to a group with no entry, so no binding narrows the rows it can see.
 */
public abstract class DraftEtagBeforeStateFunctionalTestBase
    extends GroupBindingFunctionalTestBase {

  private static final String STALE = "\"stale-etag-value\"";
  private static final String ACTIVATE_BY_PATCH_BODY = "{\"lifecycleStatus\": \"ACTIVE\"}";

  @Autowired private IdMsAuditRepository auditRepository;

  /** An ACTIVE or RETIRED draft-route record and the ETag its row carries. */
  private record Frozen(Seeded seed, String currentEtag) {}

  private Frozen active(String prefix) {
    Seeded seed = seedActive(uniqueKey(prefix), markerName(prefix));
    return new Frozen(seed, recordRepository.findByDraftId(seed.draftId()).orElseThrow().getEtag());
  }

  private Frozen retired(String prefix) {
    Seeded seed = seedActive(uniqueKey(prefix), markerName(prefix));
    Reply retire =
        send(
            HttpMethod.DELETE,
            SPEC_BASE + "/" + seed.specId(),
            Request.with(devops()).group(UNCONFIGURED_GROUP).ifMatch(seed.activeEtag()));
    assertThat(retire.status()).as("retire: %s", retire.shortBody()).isEqualTo(204);
    return new Frozen(seed, recordRepository.findByDraftId(seed.draftId()).orElseThrow().getEtag());
  }

  private Reply sendDraft(HttpMethod method, Frozen frozen, String ifMatch, String body) {
    Request request = Request.with(devops()).group(UNCONFIGURED_GROUP);
    if (ifMatch != null) {
      request.ifMatch(ifMatch);
    }
    if (body != null) {
      request.body(body);
    }
    return send(method, SPEC_BASE + "/draft/" + frozen.seed().draftId(), request);
  }

  private static String plainPutBody(Frozen frozen) {
    return "{\"specKey\": \"" + frozen.seed().specKey() + "\", \"name\": \"Replaced\"}";
  }

  private static String activatePutBody(Frozen frozen) {
    return activationBody(frozen.seed().specKey());
  }

  private void assertAnswer(Reply reply, int status, String code) {
    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(status);
    JsonNode body = json(reply);
    assertThat(body.path("code").asText()).isEqualTo(code);
  }

  /**
   * The ids of every audit row written so far, whatever its operation or resource id: a success row
   * of a draft-route write is keyed by the specification id, not the draft id. The audit is written
   * in the request thread, so a snapshot taken after the seed work and before the refused requests
   * holds no row that is still on its way.
   */
  private Set<String> auditIds() {
    return auditRepository.findAll().stream()
        .map(IdMsAuditRecord::getAuditId)
        .collect(Collectors.toSet());
  }

  /**
   * The refused requests changed no row and wrote no success audit row of any operation or resource
   * id: each wrote exactly one failure row carrying the reason of its refusal.
   */
  private void assertNothingChanged(
      Frozen frozen, RowState before, Set<String> auditBefore, int refused, String reasonCode) {
    assertThat(stateOfDraft(frozen.seed().draftId())).isEqualTo(before);
    assertOnlyRefusalRowsAdded(auditBefore, refused, reasonCode);
  }

  private void assertOnlyRefusalRowsAdded(Set<String> auditBefore, int refused, String reasonCode) {
    List<IdMsAuditRecord> added =
        auditRepository.findAll().stream()
            .filter(row -> !auditBefore.contains(row.getAuditId()))
            .toList();
    assertThat(added)
        .as("no success audit row for the refused request")
        .noneMatch(row -> "SUCCESS".equals(row.getResult()));
    assertThat(added)
        .as("one failure audit row per refused request, reason %s", reasonCode)
        .hasSize(refused)
        .allSatisfy(
            row -> {
              assertThat(row.getResult()).isEqualTo("FAILURE");
              assertThat(row.getReasonCode()).isEqualTo(reasonCode);
            });
  }

  // ---- a stale If-Match is 412, not the state 409 ----------------------------------------------

  @Test
  @DisplayName("ID-AC-113: a stale If-Match on delete of an ACTIVE or RETIRED record is 412")
  void staleIfMatchOnDeleteIsPreconditionFailed() {
    for (Frozen frozen : new Frozen[] {active("del-act-stale"), retired("del-ret-stale")}) {
      RowState before = stateOfDraft(frozen.seed().draftId());
      Set<String> auditBefore = auditIds();

      Reply reply = sendDraft(HttpMethod.DELETE, frozen, STALE, null);

      assertAnswer(reply, 412, "PRECONDITION_FAILED");
      assertNothingChanged(frozen, before, auditBefore, 1, "ETAG_MISMATCH");
    }
  }

  @Test
  @DisplayName("ID-AC-113: a stale If-Match on PUT of an ACTIVE or RETIRED record is 412")
  void staleIfMatchOnPutIsPreconditionFailed() {
    for (Frozen frozen : new Frozen[] {active("put-act-stale"), retired("put-ret-stale")}) {
      RowState before = stateOfDraft(frozen.seed().draftId());
      Set<String> auditBefore = auditIds();

      Reply reply = sendDraft(HttpMethod.PUT, frozen, STALE, plainPutBody(frozen));

      assertAnswer(reply, 412, "PRECONDITION_FAILED");
      assertNothingChanged(frozen, before, auditBefore, 1, "ETAG_MISMATCH");
    }
  }

  @Test
  @DisplayName("ID-AC-113: a stale If-Match on PATCH of an ACTIVE or RETIRED record is 412")
  void staleIfMatchOnPatchIsPreconditionFailed() {
    for (Frozen frozen : new Frozen[] {active("patch-act-stale"), retired("patch-ret-stale")}) {
      RowState before = stateOfDraft(frozen.seed().draftId());
      Set<String> auditBefore = auditIds();

      Reply reply = sendDraft(HttpMethod.PATCH, frozen, STALE, "{\"name\": \"Patched\"}");

      assertAnswer(reply, 412, "PRECONDITION_FAILED");
      assertNothingChanged(frozen, before, auditBefore, 1, "ETAG_MISMATCH");
    }
  }

  @Test
  @DisplayName("ID-AC-113: a stale If-Match on an activation request of a non-DRAFT record is 412")
  void staleIfMatchOnActivationOfANonDraftIsPreconditionFailed() {
    for (Frozen frozen : new Frozen[] {active("act-act-stale"), retired("act-ret-stale")}) {
      RowState before = stateOfDraft(frozen.seed().draftId());
      Set<String> auditBefore = auditIds();

      assertAnswer(
          sendDraft(HttpMethod.PUT, frozen, STALE, activatePutBody(frozen)),
          412,
          "PRECONDITION_FAILED");
      assertAnswer(
          sendDraft(HttpMethod.PATCH, frozen, STALE, ACTIVATE_BY_PATCH_BODY),
          412,
          "PRECONDITION_FAILED");
      assertNothingChanged(frozen, before, auditBefore, 2, "ETAG_MISMATCH");
    }
  }

  // ---- a missing If-Match is 428 ---------------------------------------------------------------

  @Test
  @DisplayName("ID-AC-113: a missing If-Match on a non-DRAFT record is 428 on every draft route")
  void missingIfMatchOnANonDraftIsPreconditionRequired() {
    for (Frozen frozen : new Frozen[] {active("missing-act"), retired("missing-ret")}) {
      RowState before = stateOfDraft(frozen.seed().draftId());
      Set<String> auditBefore = auditIds();

      assertAnswer(sendDraft(HttpMethod.DELETE, frozen, null, null), 428, "PRECONDITION_REQUIRED");
      assertAnswer(
          sendDraft(HttpMethod.PUT, frozen, null, plainPutBody(frozen)),
          428,
          "PRECONDITION_REQUIRED");
      assertAnswer(
          sendDraft(HttpMethod.PATCH, frozen, null, "{\"name\": \"Patched\"}"),
          428,
          "PRECONDITION_REQUIRED");
      assertAnswer(
          sendDraft(HttpMethod.PUT, frozen, null, activatePutBody(frozen)),
          428,
          "PRECONDITION_REQUIRED");
      assertNothingChanged(frozen, before, auditBefore, 4, "IF_MATCH_REQUIRED");
    }
  }

  // ---- the current ETag still reaches the state 409 --------------------------------------------

  @Test
  @DisplayName("ID-AC-113: the current ETag on delete of a non-DRAFT record is the state 409")
  void currentIfMatchOnDeleteIsTheStateConflict() {
    for (Frozen frozen : new Frozen[] {active("del-act-cur"), retired("del-ret-cur")}) {
      Reply reply = sendDraft(HttpMethod.DELETE, frozen, frozen.currentEtag(), null);

      assertAnswer(reply, 409, "RESOURCE_IMMUTABLE");
      assertThat(json(reply).path("reason").asText()).isEqualTo("SPECIFICATION_DELETE_NOT_ALLOWED");
      assertThat(recordRepository.findByDraftId(frozen.seed().draftId())).isPresent();
    }
  }

  @Test
  @DisplayName("ID-AC-113: the current ETag on PUT or PATCH of a non-DRAFT record is the state 409")
  void currentIfMatchOnPutAndPatchIsTheStateConflict() {
    for (Frozen frozen : new Frozen[] {active("upd-act-cur"), retired("upd-ret-cur")}) {
      RowState before = stateOfDraft(frozen.seed().draftId());
      Set<String> auditBefore = auditIds();

      assertAnswer(
          sendDraft(HttpMethod.PUT, frozen, frozen.currentEtag(), plainPutBody(frozen)),
          409,
          "RESOURCE_IMMUTABLE");
      assertAnswer(
          sendDraft(HttpMethod.PATCH, frozen, frozen.currentEtag(), "{\"name\": \"Patched\"}"),
          409,
          "RESOURCE_IMMUTABLE");
      assertThat(stateOfDraft(frozen.seed().draftId())).isEqualTo(before);
    }
  }

  @Test
  @DisplayName("ID-AC-113: the current ETag on an activation of a non-DRAFT record is the 409")
  void currentIfMatchOnActivationIsTheActivationNotAllowedConflict() {
    for (Frozen frozen : new Frozen[] {active("act-act-cur"), retired("act-ret-cur")}) {
      RowState before = stateOfDraft(frozen.seed().draftId());

      for (Reply reply :
          new Reply[] {
            sendDraft(HttpMethod.PUT, frozen, frozen.currentEtag(), activatePutBody(frozen)),
            sendDraft(HttpMethod.PATCH, frozen, frozen.currentEtag(), ACTIVATE_BY_PATCH_BODY)
          }) {
        assertAnswer(reply, 409, "INVALID_LIFECYCLE_TRANSITION");
        assertThat(json(reply).path("reason").asText())
            .isEqualTo("INTENT_SPECIFICATION_ACTIVATION_NOT_ALLOWED");
      }
      assertThat(stateOfDraft(frozen.seed().draftId())).isEqualTo(before);
    }
  }
}

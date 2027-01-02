package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_THREE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.AuditRowReader;
import com.intentplatform.intentdefinitionms.functional.support.AuditRowReader.Row;
import com.intentplatform.intentdefinitionms.functional.support.GroupEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The {@code operation} and {@code resourceId} of an audit record (ID-AC-122 (c), (d), (e), (f);
 * ID-AC-166 (d); ID MS Design Brief section 7.7). A state change and a refused or failed request on
 * its route hold the operation name of the route; every other request holds the method, a space and
 * the route template, or {@code unmatched} when no route matches. {@code resourceId} holds the
 * identifier the matched route names, cleaned and cut at 128 characters, the {@code draftId} a
 * create assigned, or the {@code draftId} of the version an activation retired; it is empty for a
 * list, a refused create, a request that names no resource and a request no route matches, so a
 * caller-chosen path never becomes a resource. The application runs with the {@code roles-enforce}
 * rules; every row is read straight from the table by its correlation id.
 */
class AuditOperationAndResourceIdFunctionalTest extends GroupEnforceFunctionalTestBase {

  private static final String CALLER = "audit-operation-resource-caller";
  private static final String BY_ID = SPEC_BASE + "/{id}";
  private static final String BY_DRAFT_ID = SPEC_BASE + "/draft/{draftId}";
  private static final String HUB_BY_ID = SPEC_BASE + "/hub/{id}";

  @Autowired private JdbcTemplate jdbc;

  private static String token(String role) {
    return GroupTestTokens.withRoles(List.of(role), CALLER);
  }

  private AuditRowReader reader() {
    return new AuditRowReader(jdbc);
  }

  /**
   * The rows of one request, oldest first. A {@code HEAD} answer can reach the client before the
   * filter writes its decision record, so this waits for the expected number of rows.
   */
  private List<Row> awaitRows(Reply reply, int expected) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    List<Row> rows = reader().ofCorrelation(reply.correlationId());
    while (rows.size() < expected && System.nanoTime() < deadline) {
      try {
        Thread.sleep(50);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      }
      rows = reader().ofCorrelation(reply.correlationId());
    }
    assertThat(rows)
        .as("audit rows of the request (status %s, body %s)", reply.status(), reply.shortBody())
        .hasSize(expected);
    return rows;
  }

  private Row onlyRow(Reply reply) {
    return awaitRows(reply, 1).get(0);
  }

  private static Row rowOf(List<Row> rows, String operation) {
    return rows.stream()
        .filter(row -> operation.equals(row.operation()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no " + operation + " row in " + rows));
  }

  /** A DRAFT of the shared key, created by {@code g2}: its draftId and ETag. */
  private record Draft(String draftId, String etag, String version) {}

  private Draft createDraft() {
    Reply created = createDraftAs(token("devops"), GROUP_TWO, SHARED_KEY);
    String draftId = draftIdOf(created);
    return new Draft(draftId, created.header("ETag"), json(created).path("version").asText(null));
  }

  /** Activates a new DRAFT of the shared key and answers the {@code id} of its track. */
  private String activeSpecificationId(Draft draft) {
    Reply activated =
        activateDraftAs(token("devops"), GROUP_TWO, draft.draftId(), draft.etag(), SHARED_KEY);
    assertThat(activated.status()).as(activated.shortBody()).isEqualTo(200);
    return json(activated).path("id").asText();
  }

  // ---- (c) the operation of a read and of a request no route serves -----------------------------

  @Test
  @DisplayName(
      "ID-AC-122 (c), (f): a read holds the method and the route template, and the identifier the route names")
  void aReadHoldsTheMethodAndTheRouteTemplate() {
    retireActiveVersionOf(SHARED_KEY, token("devops"), GROUP_TWO);
    Draft draft = createDraft();
    String specId = activeSpecificationId(draft);
    Draft other = createDraft();
    Request reader = Request.with(token("busops")).group(GROUP_ONE);

    Reply byId = get(SPEC_BASE + "/" + specId, reader);
    Reply headById =
        send(HttpMethod.HEAD, SPEC_BASE + "/" + specId, Request.with(token("busops")).group("g1"));
    Reply byDraftId =
        get(SPEC_BASE + "/draft/" + other.draftId(), Request.with(token("busops")).group("g1"));
    Reply headByDraftId =
        send(
            HttpMethod.HEAD,
            SPEC_BASE + "/draft/" + other.draftId(),
            Request.with(token("busops")).group("g1"));
    Reply unknownId =
        get(SPEC_BASE + "/no-such-id-" + uniqueKey("r"), Request.with(token("busops")).group("g1"));

    assertThat(byId.status()).as(byId.shortBody()).isEqualTo(200);
    assertThat(headById.status()).isEqualTo(200);
    assertThat(byDraftId.status()).as(byDraftId.shortBody()).isEqualTo(200);
    assertThat(headByDraftId.status()).isEqualTo(200);
    assertThat(unknownId.status()).isEqualTo(404);
    Row get = onlyRow(byId);
    assertThat(get.operation()).isEqualTo("GET " + BY_ID);
    assertThat(get.resourceId()).isEqualTo(specId);
    Row head = onlyRow(headById);
    assertThat(head.operation()).isEqualTo("HEAD " + BY_ID);
    assertThat(head.resourceId()).isEqualTo(specId);
    Row draftRead = onlyRow(byDraftId);
    assertThat(draftRead.operation()).isEqualTo("GET " + BY_DRAFT_ID);
    assertThat(draftRead.resourceId()).isEqualTo(other.draftId());
    Row draftHead = onlyRow(headByDraftId);
    assertThat(draftHead.operation()).isEqualTo("HEAD " + BY_DRAFT_ID);
    assertThat(draftHead.resourceId()).isEqualTo(other.draftId());
    Row missing = onlyRow(unknownId);
    assertThat(missing.operation()).isEqualTo("GET " + BY_ID);
    assertThat(missing.resourceId()).startsWith("no-such-id-");
  }

  @Test
  @DisplayName(
      "ID-AC-122 (c): a list and a HEAD of the list hold the method and the list route, no resource")
  void aListAndAHeadOfTheListHoldTheListRoute() {
    Reply listed = list(Request.with(token("busops")).group(GROUP_ONE));
    Reply head =
        send(
            HttpMethod.HEAD,
            SPEC_BASE + "?offset=0&limit=20",
            Request.with(token("busops")).group(GROUP_ONE));

    assertThat(listed.status()).isEqualTo(200);
    assertThat(head.status()).isEqualTo(200);
    Row listRow = onlyRow(listed);
    assertThat(listRow.operation()).isEqualTo("GET " + SPEC_BASE);
    assertThat(listRow.resourceId()).isNull();
    Row headRow = onlyRow(head);
    assertThat(headRow.operation()).isEqualTo("HEAD " + SPEC_BASE);
    assertThat(headRow.resourceId()).isNull();
  }

  @Test
  @DisplayName(
      "ID-AC-122 (c), (f): a request no route matches holds the method and unmatched, and no resource")
  void anUnknownRouteHoldsUnmatchedAndNoResource() {
    Reply outside =
        sendOnce("GET", "/unknown-route/forged-id", Request.with(token("busops")).group("g1"));
    Reply below =
        sendOnce("GET", SPEC_BASE + "/a/b/forged-id", Request.with(token("busops")).group("g1"));
    Reply post =
        sendOnce(
            "POST",
            SPEC_BASE + "/draft/x/forged-id",
            Request.with(token("devops")).group("g2").body("{}"));

    for (Reply reply : List.of(outside, below)) {
      assertThat(reply.status()).as(reply.shortBody()).isEqualTo(404);
      Row row = onlyRow(reply);
      assertThat(row.operation()).isEqualTo("GET unmatched");
      assertThat(row.resourceId()).as("no caller-chosen text as the resource").isNull();
      assertThat(row.result()).isEqualTo("FAILURE");
    }
    Row postRow = onlyRow(post);
    assertThat(postRow.operation()).isEqualTo("POST unmatched");
    assertThat(postRow.resourceId()).isNull();
  }

  @Test
  @DisplayName("ID-AC-122 (c): a DELETE on a path no route serves is not a retirement")
  void aDeleteOnAnUnknownPathIsNotARetirement() {
    Reply reply =
        sendOnce(
            "DELETE",
            SPEC_BASE + "/a/b/forged-id",
            Request.with(token("devops")).group("g2").ifMatch("\"1\""));
    Reply outside =
        sendOnce(
            "DELETE",
            "/unknown-route/forged-id",
            Request.with(token("devops")).group("g2").ifMatch("\"1\""));

    for (Reply each : List.of(reply, outside)) {
      assertThat(each.status()).as(each.shortBody()).isEqualTo(404);
      Row row = onlyRow(each);
      assertThat(row.operation()).isEqualTo("DELETE unmatched");
      assertThat(row.resourceId()).isNull();
      assertThat(row.result()).isEqualTo("FAILURE");
    }
  }

  @Test
  @DisplayName(
      "ID-AC-122 (c): a method no route serves on a known path holds the method and that path's route template")
  void aMethodNoRouteServesOnAKnownPathHoldsItsRouteTemplate() {
    Reply putById =
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/some-id",
            Request.with(token("devops")).group(GROUP_TWO).body("{}"));
    Reply postOnDraft =
        send(
            HttpMethod.POST,
            SPEC_BASE + "/draft/some-draft",
            Request.with(token("devops")).group(GROUP_TWO).body("{}"));

    assertThat(putById.status()).as(putById.shortBody()).isEqualTo(405);
    assertThat(postOnDraft.status()).as(postOnDraft.shortBody()).isEqualTo(405);
    Row put = onlyRow(putById);
    assertThat(put.operation()).isEqualTo("PUT " + BY_ID);
    assertThat(put.resourceId()).isEqualTo("some-id");
    Row post = onlyRow(postOnDraft);
    assertThat(post.operation()).isEqualTo("POST " + BY_DRAFT_ID);
    assertThat(post.resourceId()).isEqualTo("some-draft");
  }

  @Test
  @DisplayName(
      "ID-AC-122 (c), (f): a record written before the route is served holds the same route and identifier")
  void aRecordWrittenBeforeTheRouteIsServedHoldsTheRouteTemplate() {
    // A malformed group header is refused by the group filter, before any route is served.
    Reply read = get(SPEC_BASE + "/before-dispatch-id", Request.with(token("busops")).group("a b"));
    Reply patch =
        send(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/before-dispatch-draft",
            Request.with(token("devops")).group("a b").ifMatch("\"1\"").body("{}"));

    assertThat(read.status()).isEqualTo(400);
    assertThat(patch.status()).isEqualTo(400);
    Row readRow = onlyRow(read);
    assertThat(readRow.operation()).isEqualTo("GET " + BY_ID);
    assertThat(readRow.resourceId()).isEqualTo("before-dispatch-id");
    assertThat(readRow.reasonCode()).isEqualTo("GROUP_HEADER_MALFORMED");
    Row patchRow = onlyRow(patch);
    assertThat(patchRow.operation()).isEqualTo("PATCH_DRAFT_SPECIFICATION");
    assertThat(patchRow.resourceId()).isEqualTo("before-dispatch-draft");
  }

  // ---- (f) the resource of a success record -----------------------------------------------------

  @Test
  @DisplayName("ID-AC-122 (f): a success record on a draft route holds the draftId")
  void aSuccessRecordOnADraftRouteHoldsTheDraftId() {
    Draft draft = createDraft();

    Reply patched =
        send(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + draft.draftId(),
            Request.with(token("devops"))
                .group(GROUP_TWO)
                .ifMatch(draft.etag())
                .body("{\"description\": \"edited\"}"));

    assertThat(patched.status()).as(patched.shortBody()).isEqualTo(200);
    Row edit = onlyRow(patched);
    assertThat(edit.operation()).isEqualTo("PATCH_DRAFT_SPECIFICATION");
    assertThat(edit.result()).isEqualTo("SUCCESS");
    assertThat(edit.resourceId()).isEqualTo(draft.draftId());

    Reply deleted =
        send(
            HttpMethod.DELETE,
            SPEC_BASE + "/draft/" + draft.draftId(),
            Request.with(token("devops")).group(GROUP_TWO).ifMatch(patched.header("ETag")));

    assertThat(deleted.status()).as(deleted.shortBody()).isEqualTo(204);
    Row delete = onlyRow(deleted);
    assertThat(delete.operation()).isEqualTo("DELETE_DRAFT_SPECIFICATION");
    assertThat(delete.resourceId()).isEqualTo(draft.draftId());
  }

  @Test
  @DisplayName("ID-AC-122 (f): a create that succeeds holds the draftId it assigned")
  void aCreateHoldsTheAssignedDraftId() {
    Reply created = createDraftAs(token("devops"), GROUP_TWO, SHARED_KEY);

    String draftId = draftIdOf(created);
    Row row = onlyRow(created);
    assertThat(row.operation()).isEqualTo("CREATE_SPECIFICATION");
    assertThat(row.result()).isEqualTo("SUCCESS");
    assertThat(row.resourceId()).isEqualTo(draftId);
    assertThat(row.resourceId()).isNotEqualTo(json(created).path("id").asText());
  }

  @Test
  @DisplayName(
      "ID-AC-122 (f): the retire record of an activation holds the draftId of the retired version")
  void theRetireRecordOfAnActivationHoldsTheRetiredDraftId() {
    retireActiveVersionOf(SHARED_KEY, token("devops"), GROUP_TWO);
    Draft first = createDraft();
    activeSpecificationId(first);
    Draft second = createDraft();

    Reply activated =
        activateDraftAs(token("devops"), GROUP_TWO, second.draftId(), second.etag(), SHARED_KEY);

    assertThat(activated.status()).as(activated.shortBody()).isEqualTo(200);
    List<Row> rows = awaitRows(activated, 2);
    assertThat(rowOf(rows, "ACTIVATE_SPECIFICATION").resourceId()).isEqualTo(second.draftId());
    assertThat(rowOf(rows, "RETIRE_PREVIOUS_ACTIVE_SPECIFICATION").resourceId())
        .isEqualTo(first.draftId());
  }

  @Test
  @DisplayName("ID-AC-122 (f): a retirement by id holds the id the route names")
  void aRetirementByIdHoldsTheId() {
    retireActiveVersionOf(SHARED_KEY, token("devops"), GROUP_TWO);
    String specId = activeSpecificationId(createDraft());
    String etag =
        recordRepository
            .findFirstBySpecKeyAndLifecycleStatusOrderByActivatedAtDesc(
                SHARED_KEY,
                com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus
                    .ACTIVE)
            .orElseThrow()
            .getEtag();

    Reply retired =
        send(
            HttpMethod.DELETE,
            SPEC_BASE + "/" + specId,
            Request.with(token("devops")).group(GROUP_TWO).ifMatch(etag));

    assertThat(retired.status()).as(retired.shortBody()).isEqualTo(204);
    Row row = onlyRow(retired);
    assertThat(row.operation()).isEqualTo("RETIRE_ACTIVE_SPECIFICATION");
    assertThat(row.resourceId()).isEqualTo(specId);
  }

  @Test
  @DisplayName(
      "ID-AC-122 (f): a list, a refused create and a request that names no resource leave it empty")
  void aListARefusedCreateAndANoResourceRequestLeaveItEmpty() {
    Reply listed = list(Request.with(token("busops")).group(GROUP_ONE));
    Reply refusedCreate =
        post(
            SPEC_BASE,
            Request.with(token("devops"))
                .group(GROUP_TWO)
                .body("{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"\"}"));
    Reply refusedSubscription =
        post(SPEC_BASE + "/hub", Request.with(token("hubops")).group(GROUP_THREE).body("{}"));

    assertThat(listed.status()).isEqualTo(200);
    assertThat(refusedCreate.status()).as(refusedCreate.shortBody()).isGreaterThanOrEqualTo(400);
    assertThat(refusedSubscription.status())
        .as(refusedSubscription.shortBody())
        .isGreaterThanOrEqualTo(400);
    assertThat(onlyRow(listed).resourceId()).isNull();
    Row create = onlyRow(refusedCreate);
    assertThat(create.operation()).isEqualTo("CREATE_SPECIFICATION");
    assertThat(create.result()).isEqualTo("FAILURE");
    assertThat(create.resourceId()).isNull();
    Row subscription = onlyRow(refusedSubscription);
    assertThat(subscription.operation()).isEqualTo("CREATE_HUB_SUBSCRIPTION");
    assertThat(subscription.result()).isEqualTo("FAILURE");
    assertThat(subscription.resourceId()).isNull();
  }

  @Test
  @DisplayName("ID-AC-122 (f): a read of a hub subscription holds the subscription id")
  void aReadOfAHubSubscriptionHoldsTheSubscriptionId() {
    Reply reply =
        get(SPEC_BASE + "/hub/no-such-subscription", Request.with(token("hubops")).group("g3"));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(404);
    Row row = onlyRow(reply);
    assertThat(row.operation()).isEqualTo("GET " + HUB_BY_ID);
    assertThat(row.resourceId()).isEqualTo("no-such-subscription");
  }

  // ---- (d), (e) the identifier of a matched route is cleaned and cut ---------------------------

  @Test
  @DisplayName(
      "ID-AC-122 (e): an identifier taken from the path of a matched route is stored with ? for each character outside printable ASCII")
  void aPathIdentifierOnAMatchedRouteIsCleaned() {
    // e-acute, sent percent-encoded as the container requires; the route reads it decoded.
    Reply reply =
        sendOnce("GET", SPEC_BASE + "/draft/ab%C3%A9cd", Request.with(token("busops")).group("g1"));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(404);
    Row row = onlyRow(reply);
    assertThat(row.operation()).isEqualTo("GET " + BY_DRAFT_ID);
    assertThat(row.resourceId()).isEqualTo("ab?cd");
  }

  @Test
  @DisplayName(
      "ID-AC-122 (d): a long identifier on a matched route is stored cut at 128, the record written")
  void aLongIdentifierOnAMatchedRouteIsCutAt128() {
    String id = "d".repeat(300);

    Reply reply =
        sendOnce("GET", SPEC_BASE + "/draft/" + id, Request.with(token("busops")).group("g1"));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(404);
    Row row = onlyRow(reply);
    assertThat(row.operation()).isEqualTo("GET " + BY_DRAFT_ID);
    assertThat(row.resourceId()).isEqualTo("d".repeat(128));
  }

  // ---- ID-AC-166 (d)
  // -----------------------------------------------------------------------------

  @Test
  @DisplayName("ID-AC-166 (d): the audit record of a draft delete holds the version the DRAFT had")
  void theDeleteRecordHoldsTheDeletedDraftsVersion() {
    Draft draft = createDraft();
    String version = recordRepository.findByDraftId(draft.draftId()).orElseThrow().getVersion();

    Reply deleted =
        send(
            HttpMethod.DELETE,
            SPEC_BASE + "/draft/" + draft.draftId(),
            Request.with(token("devops")).group(GROUP_TWO).ifMatch(draft.etag()));

    assertThat(deleted.status()).as(deleted.shortBody()).isEqualTo(204);
    assertThat(version).as("the version the DRAFT had").isNotBlank();
    Row row = onlyRow(deleted);
    assertThat(row.operation()).isEqualTo("DELETE_DRAFT_SPECIFICATION");
    assertThat(row.version()).isEqualTo(version);
    assertThat(row.previousStatus()).isEqualTo("DRAFT");
    assertThat(row.newStatus()).isNull();
  }
}

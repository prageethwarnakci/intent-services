package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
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
 * The values of the audit record fields under group mode {@code enforce} (ID-AC-122 (a), (b), (h),
 * (j) to (l); ID-AC-011; ID MS Design Brief section 7.7), read column by column from the table by
 * the correlation id of each request. The application runs with the {@code roles-enforce} rules:
 * {@code g1} holds {@code busops} and {@code g2} holds {@code devops}, both bound to the shared
 * key, and a group with no entry is served under {@code coarse-only}.
 *
 * <p>The evaluated key of a group decision is stored cut at 256 characters with each control
 * character (U+0000 to U+001F and U+007F to U+009F) replaced by {@code ?}; every other character is
 * kept. A success record of a state change keeps the key of the changed row. A change that leaves a
 * DRAFT holds no {@code version}; a draft delete holds the version the DRAFT had.
 */
class AuditFieldValuesFunctionalTest extends GroupEnforceFunctionalTestBase {

  /** An expectation that names the exact policy version of the running rules file. */
  private static AuditRowReader.Expect expect(String operation) {
    return AuditRowReader.expect(operation).decidedUnder(FIXTURE.sha256());
  }

  private static final String CALLER = "audit-field-values-caller";
  private static final String BY_DRAFT_ID = SPEC_BASE + "/draft/{draftId}";

  @Autowired private JdbcTemplate jdbc;

  private static String token(String role) {
    return GroupTestTokens.withRoles(List.of(role), CALLER);
  }

  /** The rows of one request, oldest first, waiting for a decision row written after the reply. */
  private List<Row> awaitRows(Reply reply, int expected) {
    AuditRowReader reader = new AuditRowReader(jdbc);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    List<Row> rows = reader.ofCorrelation(reply.correlationId());
    while (rows.size() < expected && System.nanoTime() < deadline) {
      try {
        Thread.sleep(50);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      }
      rows = reader.ofCorrelation(reply.correlationId());
    }
    assertThat(rows)
        .as("audit rows of the request (status %s, body %s)", reply.status(), reply.shortBody())
        .hasSize(expected);
    return rows;
  }

  private Row onlyRow(Reply reply) {
    return awaitRows(reply, 1).get(0);
  }

  /** A DRAFT of the shared key created by {@code g2}: the create reply, its draftId and ETag. */
  private record Draft(Reply created, String draftId, String etag) {}

  private Draft createDraft() {
    Reply created = createDraftAs(token("devops"), GROUP_TWO, SHARED_KEY);
    return new Draft(created, draftIdOf(created), created.header("ETag"));
  }

  /**
   * The create of {@code key} by {@code g2}, which is not bound to it. Every character outside
   * printable ASCII is sent as a JSON escape, so the body is the same whatever charset carries it.
   */
  private Reply unboundCreate(String key) {
    return post(
        SPEC_BASE,
        Request.with(token("devops"))
            .group(GROUP_TWO)
            .body("{\"specKey\": \"" + jsonEscaped(key) + "\", \"name\": \"Never Made\"}"));
  }

  private static String jsonEscaped(String value) {
    StringBuilder escaped = new StringBuilder();
    for (char c : value.toCharArray()) {
      if (c >= 0x20 && c <= 0x7e && c != '"' && c != '\\') {
        escaped.append(c);
      } else {
        escaped.append(String.format("\\u%04x", (int) c));
      }
    }
    return escaped.toString();
  }

  /** The failure record of a create refused by the binding, holding {@code storedKey}. */
  private static AuditRowReader.Expect refusedCreate(String storedKey) {
    return expect("CREATE_SPECIFICATION")
        .specKey(storedKey)
        .caller(CALLER)
        .result("FAILURE", "GROUP_NOT_AUTHORIZED")
        .group(GROUP_TWO, "devops", "devops", null)
        .decision("DENY", "group");
  }

  // ---- (a) the fields of a record -------------------------------------------------------------

  @Test
  @DisplayName("ID-AC-122 (a): the fields of a read decision record and of a create success record")
  void everyFieldOfAReadDecisionAndSuccessRecord() {
    Draft draft = createDraft();

    Reply read =
        get(
            SPEC_BASE + "/draft/" + draft.draftId(),
            Request.with(token("busops")).group(GROUP_ONE));

    assertThat(read.status()).as(read.shortBody()).isEqualTo(200);
    expect("CREATE_SPECIFICATION")
        .resourceId(draft.draftId())
        .specKey(SHARED_KEY)
        .statuses(null, "DRAFT")
        .caller(CALLER)
        .result("SUCCESS", "SPECIFICATION_CREATED")
        .group(GROUP_TWO, "devops", "devops", null)
        .decision("ALLOW", "group")
        .matches(onlyRow(draft.created()));
    expect("GET " + BY_DRAFT_ID)
        .resourceId(draft.draftId())
        .specKey(SHARED_KEY)
        .caller(CALLER)
        .result("SUCCESS", null)
        .group(GROUP_ONE, "busops", "busops", null)
        .decision("ALLOW", "group")
        .matches(onlyRow(read));
  }

  // ---- (b) the evaluated key ------------------------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-122 (b): a coarse-only decision records the key of the row it evaluated (control)")
  void aCoarseOnlyDecisionRecordsTheRowKey() {
    Draft draft = createDraft();

    Reply read =
        get(
            SPEC_BASE + "/draft/" + draft.draftId(),
            Request.with(token("busops")).group(UNCONFIGURED_GROUP));

    assertThat(read.status()).as(read.shortBody()).isEqualTo(200);
    expect("GET " + BY_DRAFT_ID)
        .resourceId(draft.draftId())
        .specKey(SHARED_KEY)
        .caller(CALLER)
        .result("SUCCESS", null)
        .group(UNCONFIGURED_GROUP, "busops", "busops", null)
        .decision("ALLOW", "coarse-only")
        .matches(onlyRow(read));
  }

  @Test
  @DisplayName(
      "ID-AC-122: a control character in the evaluated key is stored as a question mark and the record is written")
  void aControlCharacterInTheEvaluatedKeyIsStoredAsQuestionMark() {
    Reply refused = unboundCreate("ctl-\u0001-\u0007-\u001f-\u007f-\u0085-\u009f-end");

    assertSecurityErrorResponse(refused, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    refusedCreate("ctl-?-?-?-?-?-?-end").matches(onlyRow(refused));
  }

  @Test
  @DisplayName(
      "ID-AC-122: a non-ASCII letter or another character that is not a control character is kept in the evaluated key")
  void aNonAsciiLetterInTheEvaluatedKeyIsKept() {
    String key = "caf\u00e9-\u043a\u043b\u044e\u0447-\u00a0-\u2028-\u0020-" + uniqueKey("kept");

    Reply refused = unboundCreate(key);

    assertSecurityErrorResponse(refused, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    refusedCreate(key).matches(onlyRow(refused));
  }

  @Test
  @DisplayName(
      "ID-AC-122: an evaluated key longer than 256 characters is stored cut at 256 and the record is written")
  void anEvaluatedKeyLongerThan256IsCutAndWritten() {
    String key = "\u00e9" + "k".repeat(254) + "\u0001" + "tail-beyond-the-column";

    Reply refused = unboundCreate(key);

    assertSecurityErrorResponse(refused, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    refusedCreate("\u00e9" + "k".repeat(254) + "?").matches(onlyRow(refused));
  }

  // ---- (h) the decision of a request a later rule refuses --------------------------------------

  @Test
  @DisplayName(
      "ID-AC-122 (h): a request the group check passes and the role rule refuses holds ALLOW")
  void anInsufficientRoleRefusalUnderEnforceHoldsAllow() {
    String subscriptionId = "role-refused-" + uniqueKey("hub");

    Reply refused =
        get(SPEC_BASE + "/hub/" + subscriptionId, Request.with(token("busops")).group(GROUP_ONE));

    assertSecurityErrorResponse(refused, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    expect("GET " + SPEC_BASE + "/hub/{id}")
        .resourceId(subscriptionId)
        .caller(CALLER)
        .result("FAILURE", "INSUFFICIENT_ROLE")
        .group(GROUP_ONE, "busops", "busops", null)
        .decision("ALLOW", "group")
        .matches(onlyRow(refused));
  }

  // ---- ID-AC-011: null roles when the check ends early -----------------------------------------

  @Test
  @DisplayName(
      "ID-AC-011: derived roles and grant source are null when the header is absent, malformed or repeated")
  void derivedRolesAndGrantSourceAreNullWhenTheCheckEndsEarly() {
    Reply absent = list(Request.with(token("busops")));
    Reply malformed = list(Request.with(token("busops")).group("not a group"));
    Reply repeated = list(Request.with(token("busops")).group(GROUP_ONE, GROUP_ONE));

    assertSecurityErrorResponse(absent, 403, "FORBIDDEN", "GROUP_CONTEXT_REQUIRED");
    assertSecurityErrorResponse(malformed, 400, "BAD_REQUEST", "GROUP_HEADER_MALFORMED");
    assertSecurityErrorResponse(repeated, 400, "BAD_REQUEST", "GROUP_HEADER_MALFORMED");
    for (var refusal :
        List.of(
            List.of(absent, "GROUP_CONTEXT_REQUIRED"),
            List.of(malformed, "GROUP_HEADER_MALFORMED"),
            List.of(repeated, "GROUP_HEADER_MALFORMED"))) {
      Reply reply = (Reply) refusal.get(0);
      expect("GET " + SPEC_BASE)
          .caller(CALLER)
          .result("FAILURE", (String) refusal.get(1))
          .group(null, null, "busops", null)
          .decision("DENY", null)
          .matches(onlyRow(reply));
    }
  }

  // ---- (j) to (l): version and lifecycle statuses ----------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-122 (j), (l): the success record of a create, a PUT and a PATCH of a DRAFT holds no version and DRAFT after")
  void aCreatePutOrPatchOfADraftHoldsNoVersion() {
    Draft draft = createDraft();
    Reply put =
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + draft.draftId(),
            Request.with(token("devops"))
                .group(GROUP_TWO)
                .ifMatch(draft.etag())
                .body("{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"Replaced Name\"}"));
    assertThat(put.status()).as(put.shortBody()).isEqualTo(200);
    Reply patch =
        send(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + draft.draftId(),
            Request.with(token("devops"))
                .group(GROUP_TWO)
                .ifMatch(put.header("ETag"))
                .body("{\"name\": \"Patched Name\"}"));
    assertThat(patch.status()).as(patch.shortBody()).isEqualTo(200);

    Row created = onlyRow(draft.created());
    assertThat(created.operation()).isEqualTo("CREATE_SPECIFICATION");
    assertThat(created.version()).as("the create's version").isNull();
    for (var edit :
        List.of(
            List.of(put, "REPLACE_DRAFT_SPECIFICATION", "DRAFT_SPECIFICATION_REPLACED"),
            List.of(patch, "PATCH_DRAFT_SPECIFICATION", "DRAFT_SPECIFICATION_UPDATED"))) {
      Row row = onlyRow((Reply) edit.get(0));
      expect((String) edit.get(1))
          .resourceId(draft.draftId())
          .specKey(SHARED_KEY)
          .statuses("DRAFT", "DRAFT")
          .caller(CALLER)
          .result("SUCCESS", (String) edit.get(2))
          .group(GROUP_TWO, "devops", "devops", null)
          .decision("ALLOW", "group")
          .matches(row);
    }
  }

  @Test
  @DisplayName("ID-AC-122 (k): a create has no previous status")
  void aCreateHasNoPreviousStatus() {
    Draft draft = createDraft();

    Row created = onlyRow(draft.created());
    assertThat(created.operation()).isEqualTo("CREATE_SPECIFICATION");
    assertThat(created.previousStatus()).isNull();
    assertThat(created.newStatus()).isEqualTo("DRAFT");
  }

  @Test
  @DisplayName(
      "ID-AC-122 (j), (l): a draft delete has no new status and holds the version the DRAFT had")
  void aDraftDeleteHasNoNewStatus() {
    Draft draft = createDraft();
    String version = recordRepository.findByDraftId(draft.draftId()).orElseThrow().getVersion();

    Reply deleted =
        send(
            HttpMethod.DELETE,
            SPEC_BASE + "/draft/" + draft.draftId(),
            Request.with(token("devops")).group(GROUP_TWO).ifMatch(draft.etag()));

    assertThat(deleted.status()).as(deleted.shortBody()).isEqualTo(204);
    assertThat(version).isNotBlank();
    expect("DELETE_DRAFT_SPECIFICATION")
        .resourceId(draft.draftId())
        .specKey(SHARED_KEY)
        .version(version)
        .statuses("DRAFT", null)
        .caller(CALLER)
        .result("SUCCESS", "DRAFT_SPECIFICATION_DELETED")
        .group(GROUP_TWO, "devops", "devops", null)
        .decision("ALLOW", "group")
        .matches(onlyRow(deleted));
  }

  @Test
  @DisplayName(
      "ID-AC-122 (j): an activation holds the official version of the record it leaves (control)")
  void anActivationHoldsTheVersionOfTheRecordItLeaves() {
    retireActiveVersionOf(SHARED_KEY, token("devops"), GROUP_TWO);
    Draft draft = createDraft();

    Reply activated =
        activateDraftAs(token("devops"), GROUP_TWO, draft.draftId(), draft.etag(), SHARED_KEY);

    assertThat(activated.status()).as(activated.shortBody()).isEqualTo(200);
    String version = json(activated).path("version").asText();
    assertThat(version).isNotBlank();
    expect("ACTIVATE_SPECIFICATION")
        .resourceId(draft.draftId())
        .specKey(SHARED_KEY)
        .version(version)
        .statuses("DRAFT", "ACTIVE")
        .caller(CALLER)
        .result("SUCCESS", "SPECIFICATION_ACTIVATED")
        .group(GROUP_TWO, "devops", "devops", null)
        .decision("ALLOW", "group")
        .matches(onlyRow(activated));
  }
}

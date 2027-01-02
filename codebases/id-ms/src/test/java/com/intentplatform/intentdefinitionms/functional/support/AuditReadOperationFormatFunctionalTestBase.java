package com.intentplatform.intentdefinitionms.functional.support;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The {@code operation} of a read decision record starts with its method and a space (OpenSpec
 * change {@code id-ms-audit-retention}, task 3.8; capability {@code id-ms-audit-retention},
 * requirement "Audit rows are classed by decision and request method"; ID-AC-047). The purge
 * classes an audit row as an allowed read by {@code decision in ('ALLOW', 'OBSERVE_ALLOW')} and an
 * {@code operation} that starts with {@code GET } or {@code HEAD }. If a later change renamed the
 * operation of a read, every allowed read would silently fall into the long class and be kept for
 * the long period. This pin makes that rename fail a test.
 *
 * <p>The real application runs with the rules of one mode. Each read the class sends is checked
 * through its audit row: the operation, and whether the design's allowed-read predicate, run as SQL
 * against the row, takes it. An allowed read is taken, in every shape of read (a list, a retrieve
 * by id, a retrieve of a draft, a read of an unknown id, and a {@code HEAD}); a refused or
 * observe-refused read has the same operation format and is not taken, because its decision is not
 * an allowed one. Under {@code off} no read writes a record, so only {@code observe} and {@code
 * enforce} are here. A subclass names the mode. H2 in PostgreSQL mode.
 */
public abstract class AuditReadOperationFormatFunctionalTestBase extends GroupFunctionalTestBase {

  private static final String CALLER = "audit-read-format-caller";

  private static final String ALLOWED_READ_PREDICATE =
      "decision in ('ALLOW', 'OBSERVE_ALLOW')"
          + " and (operation like 'GET %' or operation like 'HEAD %')";

  @Autowired private JdbcTemplate jdbc;

  /** The decision an allowed read carries in this mode. */
  protected abstract String allowDecision();

  /** The decision a read refused by the group check carries in this mode. */
  protected abstract String denyDecision();

  private static String token(String role) {
    return GroupTestTokens.withRoles(List.of(role), CALLER);
  }

  private boolean isAllowedRead(IdMsAuditRecord row) {
    Integer count =
        jdbc.queryForObject(
            "select count(*) from id_ms_audit where audit_id = ? and " + ALLOWED_READ_PREDICATE,
            Integer.class,
            row.getAuditId());
    return count != null && count == 1;
  }

  /**
   * The row of the read has the method and a space first, then the route template, and the decision
   * (ID-AC-122 (c)).
   */
  private void assertReadRecord(
      Reply reply, String method, String route, String decision, boolean allowedRead) {
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    assertThat(row.getOperation())
        .as("operation of the %s record of %s", method, route)
        .isEqualTo(method + " " + route);
    assertThat(row.getDecision()).as("decision").isEqualTo(decision);
    assertThat(isAllowedRead(row))
        .as("the allowed-read predicate on %s", row.getOperation())
        .isEqualTo(allowedRead);
  }

  /**
   * The one row of the request. A {@code HEAD} answer is flushed by the controller before the
   * filter writes the decision record, so the row can land a moment after the client has the
   * response; this waits for it, for the format is what is under test and not the timing.
   */
  private IdMsAuditRecord awaitOnlyRowFor(Reply reply) {
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
    while (rowsFor(reply.correlationId()).isEmpty() && System.nanoTime() < deadline) {
      try {
        Thread.sleep(50);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    return onlyRowFor(reply);
  }

  private String activeSpecificationId(String draftId, String etag) {
    Reply activated = activateDraftAs(token("devops"), GROUP_TWO, draftId, etag, SHARED_KEY);
    assertThat(activated.status()).as(activated.shortBody()).isEqualTo(200);
    return json(activated).path("id").asText();
  }

  @Test
  @DisplayName("ID-AC-047: an allowed list is a GET record the allowed-read predicate takes")
  void anAllowedListIsAnAllowedReadRecord() {
    Reply reply = list(Request.with(token("busops")).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertReadRecord(reply, "GET", SPEC_BASE, allowDecision(), true);
  }

  @Test
  @DisplayName(
      "ID-AC-047: an allowed retrieve by id is a GET record the allowed-read predicate takes")
  void anAllowedRetrieveByIdIsAnAllowedReadRecord() {
    Reply created = createDraftAs(token("devops"), GROUP_TWO, SHARED_KEY);
    String specId = activeSpecificationId(draftIdOf(created), created.header("ETag"));

    Reply reply = get(SPEC_BASE + "/" + specId, Request.with(token("busops")).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertReadRecord(reply, "GET", SPEC_BASE + "/{id}", allowDecision(), true);
  }

  @Test
  @DisplayName(
      "ID-AC-047: an allowed retrieve of a draft is a GET record the allowed-read predicate takes")
  void anAllowedRetrieveOfADraftIsAnAllowedReadRecord() {
    Reply created = createDraftAs(token("devops"), GROUP_TWO, SHARED_KEY);
    String path = SPEC_BASE + "/draft/" + draftIdOf(created);

    Reply reply = get(path, Request.with(token("busops")).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertReadRecord(reply, "GET", SPEC_BASE + "/draft/{draftId}", allowDecision(), true);
  }

  @Test
  @DisplayName(
      "ID-AC-047: a read of an unknown id is a GET record, taken by the allowed-read predicate")
  void aReadOfAnUnknownIdIsAnAllowedReadRecord() {
    String path = SPEC_BASE + "/no-such-specification-" + uniqueKey("read");

    Reply reply = get(path, Request.with(token("busops")).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(404);
    assertReadRecord(reply, "GET", SPEC_BASE + "/{id}", allowDecision(), true);
  }

  @Test
  @DisplayName(
      "ID-AC-047: an allowed HEAD of the list is a HEAD record the allowed-read predicate takes")
  void anAllowedHeadOfTheListIsAnAllowedReadRecord() {
    Reply reply =
        send(
            HttpMethod.HEAD,
            SPEC_BASE + "?offset=0&limit=20",
            Request.with(token("busops")).group(GROUP_ONE));

    assertThat(reply.status()).as("HEAD status").isEqualTo(200);
    assertReadRecord(reply, "HEAD", SPEC_BASE, allowDecision(), true);
  }

  @Test
  @DisplayName(
      "ID-AC-047: a HEAD of an unknown id is a HEAD record the allowed-read predicate takes")
  void aHeadOfAnUnknownIdIsAnAllowedReadRecord() {
    String path = SPEC_BASE + "/no-such-specification-" + uniqueKey("head");

    Reply reply = send(HttpMethod.HEAD, path, Request.with(token("busops")).group(GROUP_ONE));

    assertThat(reply.status()).as("HEAD status").isEqualTo(404);
    assertReadRecord(reply, "HEAD", SPEC_BASE + "/{id}", allowDecision(), true);
  }

  @Test
  @DisplayName(
      "ID-AC-047: a read the group check refuses has the same operation format and is not an allowed read")
  void aRefusedReadHasTheFormatAndIsAGovernanceRecord() {
    // g1 holds busops only, so a token that claims devops is a role mismatch.
    Reply reply = list(Request.with(token("devops")).group(GROUP_ONE));

    assertReadRecord(reply, "GET", SPEC_BASE, denyDecision(), false);
  }

  @Test
  @DisplayName(
      "ID-AC-047: a HEAD the group check refuses has the same operation format and is not an allowed read")
  void aRefusedHeadHasTheFormatAndIsAGovernanceRecord() {
    Reply reply =
        send(
            HttpMethod.HEAD,
            SPEC_BASE + "?offset=0&limit=20",
            Request.with(token("devops")).group(GROUP_ONE));

    assertReadRecord(reply, "HEAD", SPEC_BASE, denyDecision(), false);
  }
}

package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Reads audit rows column by column straight from the table, so a test checks the stored fields of
 * a record (ID-AC-122) against the table and not against the entity. A check covers every column
 * except the timestamp, the service name and the correlation id (the audit id only as not blank);
 * the policy version follows the order described at {@link #expect}: a value the test names, null
 * where the test expects no decision, the exact value of {@code decidedUnder}, otherwise the form
 * (64 hex characters). A test that shares the mirror database must not assume the table is empty:
 * it names an operation, takes the newest rows of it, and compares the rows it wrote by their
 * correlation id.
 */
public final class AuditRowReader {

  private static final String COLUMNS =
      "audit_id, operation, resource_id, spec_key, version, previous_lifecycle_status,"
          + " new_lifecycle_status, correlation_id, caller_identity, result, reason_code,"
          + " group_id, derived_roles, token_roles, peer_identity, decision, grant_source,"
          + " policy_version";

  private final JdbcTemplate jdbc;

  public AuditRowReader(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * One audit row: every column except the timestamp and the service name (they vary by nature).
   */
  public record Row(
      String auditId,
      String operation,
      String resourceId,
      String specKey,
      String version,
      String previousStatus,
      String newStatus,
      String correlationId,
      String callerIdentity,
      String result,
      String reasonCode,
      String groupId,
      String derivedRoles,
      String tokenRoles,
      String peerIdentity,
      String decision,
      String grantSource,
      String policyVersion) {}

  /** The newest {@code limit} rows of an operation, newest first. */
  public List<Row> newestOfOperation(String operation, int limit) {
    return jdbc.query(
        "select "
            + COLUMNS
            + " from id_ms_audit where operation = ? order by audit_timestamp desc, audit_id desc"
            + " limit "
            + limit,
        (rows, n) -> row(rows),
        operation);
  }

  /** The rows of one request, oldest first, found by its correlation id. */
  public List<Row> ofCorrelation(String correlationId) {
    return jdbc.query(
        "select "
            + COLUMNS
            + " from id_ms_audit where correlation_id = ? order by audit_timestamp, audit_id",
        (rows, n) -> row(rows),
        correlationId);
  }

  /** The one row of a request; fails when there is none or more than one. */
  public Row onlyOfCorrelation(String correlationId) {
    List<Row> found = ofCorrelation(correlationId);
    assertThat(found).as("audit rows of correlation %s", correlationId).hasSize(1);
    return found.get(0);
  }

  private static Row row(java.sql.ResultSet rows) throws java.sql.SQLException {
    return new Row(
        rows.getString(1),
        rows.getString(2),
        rows.getString(3),
        rows.getString(4),
        rows.getString(5),
        rows.getString(6),
        rows.getString(7),
        rows.getString(8),
        rows.getString(9),
        rows.getString(10),
        rows.getString(11),
        rows.getString(12),
        rows.getString(13),
        rows.getString(14),
        rows.getString(15),
        rows.getString(16),
        rows.getString(17),
        rows.getString(18));
  }

  /**
   * What a test expects of a row; a field left unset is expected to be null, except the result,
   * which is expected to be {@code SUCCESS}, and the policy version. The policy version is taken in
   * this order: a value the test names (null included); null when the test expects no decision; the
   * exact value of {@code decidedUnder} for a decision record; otherwise only the form of a
   * decision record's value, 64 lower-case hex characters, so a wrong valid-looking hash is
   * rejected only where a test names the exact value. The audit id is checked only as not blank;
   * the correlation id is not compared (a test selects its row by it); the record timestamp and the
   * service name vary by nature (the time of the write, the deployment's own name), so this
   * expectation does not compare them.
   */
  public static Expect expect(String operation) {
    return new Expect(operation);
  }

  /**
   * The expected value of the fields of one record: the columns the reader returns, except the
   * audit id (only not blank) and the correlation id (not compared); see {@link #expect}.
   */
  public static final class Expect {
    private final String operation;
    private String resourceId;
    private String specKey;
    private String version;
    private String previousStatus;
    private String newStatus;
    private String callerIdentity;
    private String result = "SUCCESS";
    private String reasonCode;
    private String groupId;
    private String derivedRoles;
    private String tokenRoles;
    private String peerIdentity;
    private String decision;
    private String grantSource;
    private boolean policyVersionNamed;
    private String policyVersion;
    private String decidedUnder;

    private Expect(String operation) {
      this.operation = operation;
    }

    public Expect resourceId(String value) {
      this.resourceId = value;
      return this;
    }

    public Expect specKey(String value) {
      this.specKey = value;
      return this;
    }

    public Expect version(String value) {
      this.version = value;
      return this;
    }

    public Expect statuses(String previous, String next) {
      this.previousStatus = previous;
      this.newStatus = next;
      return this;
    }

    public Expect caller(String value) {
      this.callerIdentity = value;
      return this;
    }

    public Expect result(String value, String reason) {
      this.result = value;
      this.reasonCode = reason;
      return this;
    }

    public Expect group(String id, String derived, String token, String peer) {
      this.groupId = id;
      this.derivedRoles = derived;
      this.tokenRoles = token;
      this.peerIdentity = peer;
      return this;
    }

    public Expect decision(String decisionValue, String grant) {
      this.decision = decisionValue;
      this.grantSource = grant;
      return this;
    }

    /** Names the exact policy version the record holds; null expects none. */
    public Expect policyVersion(String value) {
      this.policyVersionNamed = true;
      this.policyVersion = value;
      return this;
    }

    /**
     * Names the exact policy version a record that carries a group decision holds; a record with no
     * decision still expects none. Without this or {@link #policyVersion}, a decision record is
     * checked for the form only (64 lower-case hex characters).
     */
    public Expect decidedUnder(String value) {
      this.decidedUnder = value;
      return this;
    }

    /**
     * Asserts every field of the row that the expectation names; the audit id is only checked not
     * blank, and the correlation id is not checked here (a test selects its rows by it).
     */
    public void matches(Row row) {
      assertThat(row.auditId()).as("auditId").isNotBlank();
      assertThat(row.operation()).as("operation").isEqualTo(operation);
      assertThat(row.resourceId()).as("resourceId").isEqualTo(resourceId);
      assertThat(row.specKey()).as("specKey").isEqualTo(specKey);
      assertThat(row.version()).as("version").isEqualTo(version);
      assertThat(row.previousStatus()).as("previousStatus").isEqualTo(previousStatus);
      assertThat(row.newStatus()).as("newStatus").isEqualTo(newStatus);
      assertThat(row.callerIdentity()).as("callerIdentity").isEqualTo(callerIdentity);
      assertThat(row.result()).as("result").isEqualTo(result);
      assertThat(row.reasonCode()).as("reasonCode").isEqualTo(reasonCode);
      assertThat(row.groupId()).as("groupId").isEqualTo(groupId);
      assertThat(row.derivedRoles()).as("derivedRoles").isEqualTo(derivedRoles);
      assertThat(row.tokenRoles()).as("tokenRoles").isEqualTo(tokenRoles);
      assertThat(row.peerIdentity()).as("peerIdentity").isEqualTo(peerIdentity);
      assertThat(row.decision()).as("decision").isEqualTo(decision);
      assertThat(row.grantSource()).as("grantSource").isEqualTo(grantSource);
      if (policyVersionNamed) {
        assertThat(row.policyVersion()).as("policyVersion").isEqualTo(policyVersion);
      } else if (decision == null) {
        assertThat(row.policyVersion()).as("policyVersion").isNull();
      } else if (decidedUnder != null) {
        assertThat(row.policyVersion()).as("policyVersion").isEqualTo(decidedUnder);
      } else {
        assertThat(row.policyVersion()).as("policyVersion").matches("[0-9a-f]{64}");
      }
    }
  }
}

package com.intentplatform.intentdefinitionms.functional.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import org.h2.api.Trigger;

/**
 * An H2 trigger on {@code id_ms_audit} that refuses the insert of selected audit rows, or ends the
 * session that inserts them, so that a test injects the audit fault in the database and not in a
 * double in front of the repository: the fault is then independent of how the service writes the
 * row (JPA or plain JDBC). It is armed and disarmed through the static methods; install it with
 * {@code create trigger ... before insert on id_ms_audit for each row call "<class name>"}.
 *
 * <p>The refusal carries {@link #SECRET_DETAIL}, a text that a log line of the audit failure must
 * never repeat (specification 3.18: the type of the failure without its message). H2 in PostgreSQL
 * mode, so this is a test of the service's handling of a refused write, not of the production
 * database.
 */
public final class FaultyAuditInsertTrigger implements Trigger {

  /** The text of the injected failure; a log line of the failed write must not contain it. */
  public static final String SECRET_DETAIL = "injected-audit-fault-7f3a91";

  /** What the trigger does to a row it is armed for. */
  public enum Fault {
    /** Refuses the insert; the transaction stays usable (a rollback to a savepoint works). */
    REFUSE_INSERT,
    /** Ends the session that inserts the row, as a lost connection does. */
    LOSE_CONNECTION
  }

  private static volatile Fault fault = Fault.REFUSE_INSERT;
  private static volatile Set<String> operations = Set.of();
  private static volatile boolean armed;
  private static volatile String abortUrl;
  private static volatile String onlyResult;

  private int operationIndex = -1;
  private int resultIndex = -1;

  /**
   * Arms the trigger for the rows of {@code onlyOperations}, or for every row when none is named.
   *
   * @param url the JDBC URL of the database, for {@link Fault#LOSE_CONNECTION}
   */
  public static void arm(Fault kind, String url, String... onlyOperations) {
    fault = kind;
    abortUrl = url;
    operations = Set.of(onlyOperations);
    armed = true;
  }

  /** Narrows the armed trigger to rows with this {@code result}, such as {@code SUCCESS}. */
  public static void onlyForResult(String result) {
    onlyResult = result;
  }

  public static void disarm() {
    armed = false;
    onlyResult = null;
    operations = Set.of();
    fault = Fault.REFUSE_INSERT;
  }

  @Override
  public void init(
      Connection conn,
      String schemaName,
      String triggerName,
      String tableName,
      boolean before,
      int type)
      throws SQLException {
    operationIndex = ordinal(conn, schemaName, tableName, "operation");
    resultIndex = ordinal(conn, schemaName, tableName, "result");
  }

  private static int ordinal(Connection conn, String schema, String table, String column)
      throws SQLException {
    try (ResultSet columns = conn.getMetaData().getColumns(null, schema, table, column)) {
      return columns.next() ? columns.getInt("ORDINAL_POSITION") - 1 : -1;
    }
  }

  @Override
  public void fire(Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
    if (!armed) {
      return;
    }
    Set<String> only = operations;
    if (!only.isEmpty()
        && (operationIndex < 0 || !only.contains(String.valueOf(newRow[operationIndex])))) {
      return;
    }
    String result = onlyResult;
    if (result != null
        && (resultIndex < 0 || !result.equals(String.valueOf(newRow[resultIndex])))) {
      return;
    }
    if (fault == Fault.LOSE_CONNECTION) {
      endThisSession(connection);
    }
    throw new SQLException(SECRET_DETAIL, "HY000");
  }

  private static void endThisSession(Connection connection) throws SQLException {
    int sessionId;
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("call SESSION_ID()")) {
      result.next();
      sessionId = result.getInt(1);
    }
    try (Connection other = DriverManager.getConnection(abortUrl, "sa", "");
        Statement statement = other.createStatement()) {
      statement.execute("call ABORT_SESSION(" + sessionId + ")");
    }
  }
}

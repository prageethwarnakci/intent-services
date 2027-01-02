package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Migration and storage test for the group audit columns (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.13; capability {@code id-ms-group-audit},
 * requirement "The audit table gains seven nullable columns and nothing else changes").
 *
 * <p>The database is migrated to version 12, the last migration before this change, and given audit
 * rows; then the remaining migrations run. The version of the new migration is not named here, so
 * the test holds whichever version is next free when the change is built.
 *
 * <p>The database is H2 in PostgreSQL mode, as everywhere in the test suite, so the types and
 * lengths are those H2 reports for the migration script; PostgreSQL itself is not exercised here.
 */
class AuditGroupColumnsMigrationTest {

  private static final String LAST_MIGRATION_BEFORE_THE_CHANGE = "12";
  private static final String TABLE = "id_ms_audit";

  private static final List<String> EXISTING_COLUMNS =
      List.of(
          "audit_id",
          "audit_timestamp",
          "service",
          "operation",
          "resource_id",
          "spec_key",
          "version",
          "previous_lifecycle_status",
          "new_lifecycle_status",
          "correlation_id",
          "caller_identity",
          "result",
          "reason_code");

  private static final List<String> GROUP_COLUMNS =
      List.of(
          "group_id",
          "derived_roles",
          "token_roles",
          "peer_identity",
          "decision",
          "grant_source",
          "policy_version");

  private static final String SEEDED_SUCCESS_ID = "11111111-1111-1111-1111-111111111111";
  private static final String SEEDED_FAILURE_ID = "22222222-2222-2222-2222-222222222222";

  /** What JDBC metadata says about one column. */
  record Column(String name, int sqlType, int size, boolean nullable) {}

  private static String url;
  private static Map<String, Column> columnsBefore;
  private static List<List<String>> rowsBefore;
  private static Map<String, Column> columnsAfter;

  @BeforeAll
  static void migrateAPopulatedDatabase() throws Exception {
    url =
        "jdbc:h2:mem:audit-group-columns-"
            + UUID.randomUUID()
            + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1";

    flyway(LAST_MIGRATION_BEFORE_THE_CHANGE).migrate();
    try (Connection connection = connect()) {
      columnsBefore = columns(connection);
      insertExistingRows(connection);
      rowsBefore = existingColumnValues(connection);
    }

    flyway(null).migrate();
    try (Connection connection = connect()) {
      columnsAfter = columns(connection);
    }
  }

  private static Flyway flyway(String target) {
    var configuration =
        Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/migration");
    if (target != null) {
      configuration = configuration.target(target);
    }
    return configuration.load();
  }

  private static Connection connect() throws SQLException {
    return DriverManager.getConnection(url, "sa", "");
  }

  // ---- the seven columns -----------------------------------------------------------------------

  @ParameterizedTest(name = "{0} is a nullable varchar({1})")
  @CsvSource({
    "group_id,128",
    "derived_roles,256",
    "token_roles,256",
    "peer_identity,512",
    "decision,16",
    "grant_source,16",
    "policy_version,64"
  })
  @DisplayName("Migration: each new column exists, is nullable and has the type and length")
  void eachNewColumnExistsWithTheTypeAndLength(String name, int length) {
    assertThat(columnsAfter).as("columns of %s after the migration", TABLE).containsKey(name);

    Column column = columnsAfter.get(name);
    assertThat(column.sqlType()).isEqualTo(Types.VARCHAR);
    assertThat(column.size()).isEqualTo(length);
    assertThat(column.nullable()).isTrue();
  }

  @Test
  @DisplayName("Migration: exactly the seven columns are added and the table gains nothing else")
  void exactlyTheSevenColumnsAreAdded() {
    assertThat(columnsBefore.keySet()).containsExactlyInAnyOrderElementsOf(EXISTING_COLUMNS);
    assertThat(columnsAfter.keySet())
        .containsExactlyInAnyOrderElementsOf(
            Stream.concat(EXISTING_COLUMNS.stream(), GROUP_COLUMNS.stream()).toList());
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "group_id,128",
    "derived_roles,256",
    "token_roles,256",
    "peer_identity,512",
    "decision,16",
    "grant_source,16",
    "policy_version,64"
  })
  @DisplayName("Storage: a value of exactly the column length is stored, one more is refused")
  void aValueOfTheColumnLengthIsStoredAndOneMoreIsRefused(String name, int length)
      throws Exception {
    assertThat(columnsAfter).as("columns of %s after the migration", TABLE).containsKey(name);
    try (Connection connection = connect()) {
      insertRowWith(connection, name, "x".repeat(length));
      assertThat(selectColumn(connection, name, "x".repeat(length))).isEqualTo(1);

      assertThatThrownBy(() -> insertRowWith(connection, name, "x".repeat(length + 1)))
          .isInstanceOfSatisfying(
              SQLException.class, refusal -> assertThat(refusal.getSQLState()).isEqualTo("22001"));
    }
  }

  @Test
  @DisplayName("Storage: a row that names none of the new columns is stored with all of them null")
  void aRowWithoutTheNewColumnsHasThemNull() throws Exception {
    assertThat(columnsAfter.keySet()).containsAll(GROUP_COLUMNS);
    String auditId = UUID.randomUUID().toString();
    try (Connection connection = connect();
        PreparedStatement insert =
            connection.prepareStatement(
                "insert into id_ms_audit (audit_id, audit_timestamp, service, operation, result)"
                    + " values (?, ?, ?, ?, ?)")) {
      insert.setString(1, auditId);
      insert.setTimestamp(2, Timestamp.from(Instant.now()));
      insert.setString(3, "intent-definition-ms");
      insert.setString(4, "CREATE_SPECIFICATION");
      insert.setString(5, "SUCCESS");
      insert.executeUpdate();

      assertThat(groupColumnValues(connection, auditId)).containsOnlyNulls().hasSize(7);
    }
  }

  // ---- everything else is as before ------------------------------------------------------------

  @Test
  @DisplayName("Migration: the existing columns have the same type, length and nullability")
  void theExistingColumnsAreAsBefore() {
    for (String name : EXISTING_COLUMNS) {
      assertThat(columnsAfter.get(name)).as("column %s", name).isEqualTo(columnsBefore.get(name));
    }
  }

  @Test
  @DisplayName("Migration: the existing rows are unchanged and the new columns are null in them")
  void theExistingRowsAreUnchanged() throws Exception {
    assertThat(columnsAfter.keySet()).containsAll(GROUP_COLUMNS);
    try (Connection connection = connect()) {
      assertThat(existingColumnValues(connection)).isEqualTo(rowsBefore).hasSize(2);

      for (List<String> row : rowsBefore) {
        assertThat(groupColumnValues(connection, row.get(0))).containsOnlyNulls().hasSize(7);
      }
    }
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static Map<String, Column> columns(Connection connection) throws SQLException {
    Map<String, Column> columns = new LinkedHashMap<>();
    DatabaseMetaData metaData = connection.getMetaData();
    try (ResultSet rows = metaData.getColumns(null, null, "%", "%")) {
      while (rows.next()) {
        if (TABLE.equalsIgnoreCase(rows.getString("TABLE_NAME"))
            && "public".equalsIgnoreCase(rows.getString("TABLE_SCHEM"))) {
          String name = rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
          columns.put(
              name,
              new Column(
                  name,
                  rows.getInt("DATA_TYPE"),
                  rows.getInt("COLUMN_SIZE"),
                  rows.getInt("NULLABLE") == DatabaseMetaData.columnNullable));
        }
      }
    }
    return columns;
  }

  private static void insertExistingRows(Connection connection) throws SQLException {
    String sql =
        "insert into id_ms_audit (audit_id, audit_timestamp, service, operation, resource_id,"
            + " spec_key, version, previous_lifecycle_status, new_lifecycle_status,"
            + " correlation_id, caller_identity, result, reason_code)"
            + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement insert = connection.prepareStatement(sql)) {
      String[] success = {
        SEEDED_SUCCESS_ID,
        null,
        "intent-definition-ms",
        "ACTIVATE_SPECIFICATION",
        "ispec-existing-1",
        "hospital-slice",
        "1.0.0",
        "DRAFT",
        "ACTIVE",
        "corr-existing-1",
        "caller-" + "c".repeat(300),
        "SUCCESS",
        "SPECIFICATION_ACTIVATED"
      };
      String[] failure = {
        SEEDED_FAILURE_ID,
        null,
        "intent-definition-ms",
        "DELETE_DRAFT_SPECIFICATION",
        "id-draft-existing-2",
        null,
        null,
        null,
        null,
        "unknown",
        null,
        "FAILURE",
        "IF_MATCH_REQUIRED"
      };
      for (String[] row : new String[][] {success, failure}) {
        for (int i = 0; i < row.length; i++) {
          if (i == 1) {
            insert.setTimestamp(2, Timestamp.from(Instant.parse("2026-01-02T03:04:05Z")));
          } else {
            insert.setString(i + 1, row[i]);
          }
        }
        insert.executeUpdate();
      }
    }
  }

  private static List<List<String>> existingColumnValues(Connection connection)
      throws SQLException {
    List<List<String>> rows = new ArrayList<>();
    try (PreparedStatement select =
            connection.prepareStatement(
                "select "
                    + String.join(", ", EXISTING_COLUMNS)
                    + " from id_ms_audit where audit_id in ('"
                    + SEEDED_SUCCESS_ID
                    + "', '"
                    + SEEDED_FAILURE_ID
                    + "') order by audit_id");
        ResultSet result = select.executeQuery()) {
      ResultSetMetaData metaData = result.getMetaData();
      while (result.next()) {
        List<String> row = new ArrayList<>();
        for (int i = 1; i <= metaData.getColumnCount(); i++) {
          row.add(result.getString(i));
        }
        rows.add(row);
      }
    }
    return rows;
  }

  private static List<String> groupColumnValues(Connection connection, String auditId)
      throws SQLException {
    List<String> values = new ArrayList<>();
    try (PreparedStatement select =
        connection.prepareStatement(
            "select "
                + String.join(", ", GROUP_COLUMNS)
                + " from id_ms_audit where audit_id = ?")) {
      select.setString(1, auditId);
      try (ResultSet result = select.executeQuery()) {
        assertThat(result.next()).as("a row for audit id %s", auditId).isTrue();
        for (int i = 1; i <= GROUP_COLUMNS.size(); i++) {
          values.add(result.getString(i));
        }
      }
    }
    return values;
  }

  private static void insertRowWith(Connection connection, String column, String value)
      throws SQLException {
    try (PreparedStatement insert =
        connection.prepareStatement(
            "insert into id_ms_audit (audit_id, audit_timestamp, service, operation, result, "
                + column
                + ") values (?, ?, ?, ?, ?, ?)")) {
      insert.setString(1, UUID.randomUUID().toString());
      insert.setTimestamp(2, Timestamp.from(Instant.now()));
      insert.setString(3, "intent-definition-ms");
      insert.setString(4, "CREATE_SPECIFICATION");
      insert.setString(5, "SUCCESS");
      insert.setString(6, value);
      insert.executeUpdate();
    }
  }

  private static int selectColumn(Connection connection, String column, String value)
      throws SQLException {
    try (PreparedStatement select =
        connection.prepareStatement("select count(*) from id_ms_audit where " + column + " = ?")) {
      select.setString(1, value);
      try (ResultSet result = select.executeQuery()) {
        result.next();
        return result.getInt(1);
      }
    }
  }
}

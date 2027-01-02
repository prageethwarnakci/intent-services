package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * What the major-track migration (V17) leaves in the schema, stated once and run on each database
 * (OpenSpec change {@code feat-1770-id-ms-major-tracks}, task 1.2; ID-SL-001; ID-AC-005; ID MS
 * Design Brief section 5.3). A subclass migrates a database and supplies a connection to it.
 *
 * <p>The change adds {@code naas_id}, {@code naas_major_version} and {@code naas_lifecycle_status}
 * to {@code intent_specification}, makes {@code version} not null, and adds {@code
 * naas_major_track}: one row for each NaaS major, unique on {@code (spec_key, naas_major_version)}
 * and on {@code naas_id}. The columns for the last accepted version and status belong to slice 02E
 * and are not created here.
 */
abstract class MajorTrackSchemaContract {

  static final String SPECIFICATION_TABLE = "intent_specification";
  static final String TRACK_TABLE = "naas_major_track";
  private static final String UNIQUE_VIOLATION = "23505";
  private static final String NOT_NULL_VIOLATION = "23502";

  /** What JDBC metadata says about one column. */
  record Column(String name, int sqlType, int size, boolean nullable) {}

  /** A connection to the migrated database. */
  abstract Connection connect() throws SQLException;

  // ---- the new columns of a specification -------------------------------------------------------

  @Test
  @DisplayName("Schema: version is a varchar(64) and no longer accepts null")
  void versionIsNotNull() throws Exception {
    try (Connection connection = connect()) {
      assertThat(columns(connection, SPECIFICATION_TABLE).get("version"))
          .isEqualTo(new Column("version", Types.VARCHAR, 64, false));
    }
  }

  @Test
  @DisplayName("Schema: naas_id, naas_major_version and naas_lifecycle_status are not null")
  void theNaasColumnsOfASpecificationAreNotNull() throws Exception {
    try (Connection connection = connect()) {
      Map<String, Column> columns = columns(connection, SPECIFICATION_TABLE);
      assertThat(columns.get("naas_id")).isEqualTo(new Column("naas_id", Types.VARCHAR, 36, false));
      assertThat(columns.get("naas_lifecycle_status"))
          .isEqualTo(new Column("naas_lifecycle_status", Types.VARCHAR, 32, false));
      Column major = columns.get("naas_major_version");
      assertThat(major).isNotNull();
      assertThat(major.nullable()).isFalse();
      assertThat(major.sqlType()).isIn(Types.NUMERIC, Types.DECIMAL);
      assertThat(major.size()).as("room for a major of up to 59 digits").isEqualTo(59);
    }
  }

  @Test
  @DisplayName(
      "Storage: a specification row without a version, or without a NaaS column, is refused")
  void aRowMissingAnyNewColumnIsRefused() throws Exception {
    try (Connection connection = connect()) {
      assertThatCode(
              () ->
                  insertSpecification(
                      connection, draft(), "spec-ok", "v1.0.0", naasId(), 1, "In Study"))
          .doesNotThrowAnyException();

      assertThatThrownBy(
              () ->
                  insertSpecification(
                      connection, draft(), "spec-no-version", null, naasId(), 1, "In Study"))
          .isInstanceOfSatisfying(
              SQLException.class,
              refusal -> assertThat(refusal.getSQLState()).isEqualTo(NOT_NULL_VIOLATION));
      assertThatThrownBy(
              () ->
                  insertSpecification(
                      connection, draft(), "spec-no-naas-id", "v1.0.0", null, 1, "In Study"))
          .isInstanceOfSatisfying(
              SQLException.class,
              refusal -> assertThat(refusal.getSQLState()).isEqualTo(NOT_NULL_VIOLATION));
      assertThatThrownBy(
              () ->
                  insertSpecification(
                      connection, draft(), "spec-no-major", "v1.0.0", naasId(), null, "In Study"))
          .isInstanceOfSatisfying(
              SQLException.class,
              refusal -> assertThat(refusal.getSQLState()).isEqualTo(NOT_NULL_VIOLATION));
      assertThatThrownBy(
              () ->
                  insertSpecification(
                      connection, draft(), "spec-no-stage", "v1.0.0", naasId(), 1, null))
          .isInstanceOfSatisfying(
              SQLException.class,
              refusal -> assertThat(refusal.getSQLState()).isEqualTo(NOT_NULL_VIOLATION));
    }
  }

  @Test
  @DisplayName("Storage: one id holds a version once, and one naasId holds a version once")
  void aVersionIsUniqueInATrack() throws Exception {
    try (Connection connection = connect()) {
      String naasId = naasId();
      insertSpecification(
          connection, draft(), "spec-version-once", "v1.0.0", naasId, 1, "In Study");

      assertThatThrownBy(
              () ->
                  insertSpecification(
                      connection, draft(), "spec-version-once", "v1.0.0", naasId, 1, "In Study"))
          .isInstanceOfSatisfying(
              SQLException.class,
              refusal -> assertThat(refusal.getSQLState()).isEqualTo(UNIQUE_VIOLATION));
      assertThatCode(
              () ->
                  insertSpecification(
                      connection, draft(), "spec-version-once", "v1.1.0", naasId, 1, "In Study"))
          .as("a second version in the same track")
          .doesNotThrowAnyException();
    }
  }

  // ---- the track table --------------------------------------------------------------------------

  @Test
  @DisplayName("Schema: naas_major_track holds spec_id, spec_key, naas_id and naas_major_version")
  void theTrackTableHasExactlyTheFourColumns() throws Exception {
    try (Connection connection = connect()) {
      Map<String, Column> columns = columns(connection, TRACK_TABLE);

      assertThat(columns.keySet())
          .as("no column for the last accepted version and status: slice 02E adds them")
          .containsExactlyInAnyOrder("spec_id", "spec_key", "naas_id", "naas_major_version");
      assertThat(columns.get("spec_id"))
          .isEqualTo(new Column("spec_id", Types.VARCHAR, 128, false));
      assertThat(columns.get("spec_key"))
          .isEqualTo(new Column("spec_key", Types.VARCHAR, 256, false));
      assertThat(columns.get("naas_id")).isEqualTo(new Column("naas_id", Types.VARCHAR, 36, false));
      Column major = columns.get("naas_major_version");
      assertThat(major.nullable()).isFalse();
      assertThat(major.sqlType()).isIn(Types.NUMERIC, Types.DECIMAL);
      assertThat(major.size()).isEqualTo(59);
    }
  }

  @Test
  @DisplayName("Storage: a track is unique on spec_id, on (spec_key, major) and on naas_id")
  void aTrackIsUniqueOnItsThreeKeys() throws Exception {
    try (Connection connection = connect()) {
      String specKey = "track-key-" + UUID.randomUUID();
      String firstSpecId = "track-" + UUID.randomUUID();
      String firstNaasId = naasId();
      insertTrack(connection, firstSpecId, specKey, firstNaasId, 1);

      assertThatCode(
              () -> insertTrack(connection, "track-" + UUID.randomUUID(), specKey, naasId(), 2))
          .as("a second major of the same specKey")
          .doesNotThrowAnyException();
      assertThatCode(
              () ->
                  insertTrack(
                      connection,
                      "track-" + UUID.randomUUID(),
                      "other-key-" + UUID.randomUUID(),
                      naasId(),
                      1))
          .as("major 1 of another specKey")
          .doesNotThrowAnyException();

      assertUniqueViolation(
          () -> insertTrack(connection, firstSpecId, "other-" + UUID.randomUUID(), naasId(), 7),
          "the same spec_id");
      assertUniqueViolation(
          () -> insertTrack(connection, "track-" + UUID.randomUUID(), specKey, naasId(), 1),
          "the same specKey and major");
      assertUniqueViolation(
          () ->
              insertTrack(
                  connection,
                  "track-" + UUID.randomUUID(),
                  "other-key-" + UUID.randomUUID(),
                  firstNaasId,
                  9),
          "the same naasId under another specKey");
      assertUniqueViolation(
          () -> insertTrack(connection, "track-" + UUID.randomUUID(), specKey, firstNaasId, 5),
          "the same naasId under the same specKey and another major");
    }
  }

  @Test
  @DisplayName("Storage: a major of 59 digits is stored and read back exactly")
  void aVeryLargeMajorIsStored() throws Exception {
    try (Connection connection = connect()) {
      String major = "9".repeat(59);
      String specId = "track-" + UUID.randomUUID();
      try (PreparedStatement insert =
          connection.prepareStatement(
              "insert into naas_major_track (spec_id, spec_key, naas_id, naas_major_version)"
                  + " values (?, ?, ?, ?)")) {
        insert.setString(1, specId);
        insert.setString(2, "big-" + UUID.randomUUID());
        insert.setString(3, naasId());
        insert.setBigDecimal(4, new java.math.BigDecimal(major));
        insert.executeUpdate();
      }
      try (PreparedStatement select =
          connection.prepareStatement(
              "select naas_major_version from naas_major_track where spec_id = ?")) {
        select.setString(1, specId);
        try (ResultSet rows = select.executeQuery()) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getBigDecimal(1).toBigInteger().toString()).isEqualTo(major);
        }
      }
    }
  }

  // ---- helpers ----------------------------------------------------------------------------------

  private static void assertUniqueViolation(ThrowingRunnable statement, String what) {
    assertThatThrownBy(statement::run)
        .as(what)
        .isInstanceOfSatisfying(
            SQLException.class,
            refusal -> assertThat(refusal.getSQLState()).isEqualTo(UNIQUE_VIOLATION));
  }

  @FunctionalInterface
  interface ThrowingRunnable {
    void run() throws Exception;
  }

  static String draft() {
    return "draft-" + UUID.randomUUID();
  }

  static String naasId() {
    return UUID.randomUUID().toString();
  }

  static void insertTrack(
      Connection connection, String specId, String specKey, String naasId, long major)
      throws SQLException {
    try (PreparedStatement insert =
        connection.prepareStatement(
            "insert into naas_major_track (spec_id, spec_key, naas_id, naas_major_version)"
                + " values (?, ?, ?, ?)")) {
      insert.setString(1, specId);
      insert.setString(2, specKey);
      insert.setString(3, naasId);
      insert.setLong(4, major);
      insert.executeUpdate();
    }
  }

  static void insertSpecification(
      Connection connection,
      String draftId,
      String specId,
      String version,
      String naasId,
      Integer major,
      String stage)
      throws SQLException {
    try (PreparedStatement insert =
        connection.prepareStatement(
            "insert into intent_specification (spec_id, spec_key, draft_id, version,"
                + " lifecycle_status, lineage_id, etag, resource_body, created_at, updated_at,"
                + " naas_id, naas_major_version, naas_lifecycle_status)"
                + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      insert.setString(1, specId);
      insert.setString(2, "key-" + specId);
      insert.setString(3, draftId);
      insert.setString(4, version);
      insert.setString(5, "DRAFT");
      insert.setString(6, specId);
      insert.setString(7, draftId);
      insert.setString(8, "{}");
      insert.setTimestamp(9, Timestamp.from(Instant.now()));
      insert.setTimestamp(10, Timestamp.from(Instant.now()));
      insert.setString(11, naasId);
      if (major == null) {
        insert.setNull(12, Types.NUMERIC);
      } else {
        insert.setInt(12, major);
      }
      insert.setString(13, stage);
      insert.executeUpdate();
    }
  }

  static Map<String, Column> columns(Connection connection, String table) throws SQLException {
    Map<String, Column> columns = new LinkedHashMap<>();
    DatabaseMetaData metadata = connection.getMetaData();
    try (ResultSet rows = metadata.getColumns(null, null, null, null)) {
      while (rows.next()) {
        if (!table.equalsIgnoreCase(rows.getString("TABLE_NAME"))
            || !isCurrentSchema(connection, rows.getString("TABLE_SCHEM"))) {
          continue;
        }
        String name = rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
        columns.put(
            name,
            new Column(
                name,
                rows.getInt("DATA_TYPE"),
                rows.getInt("COLUMN_SIZE"),
                "YES".equals(rows.getString("IS_NULLABLE"))));
      }
    }
    return columns;
  }

  private static boolean isCurrentSchema(Connection connection, String schema) throws SQLException {
    return schema != null && schema.equalsIgnoreCase(connection.getSchema());
  }
}

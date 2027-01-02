package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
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
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Migration and storage test for the ETag of a specification (OpenSpec change {@code
 * id-ms-etag-capacity}, task 2.4; capability {@code id-ms-draft-id-etag-limits}). The ETag after a
 * write is the draft id, {@code -r} and 13 digits, up to 143 characters, so {@code
 * intent_specification.etag} must hold more than the 128 characters it held; the draft id and the
 * ETag of a hub subscription are not changed.
 *
 * <p>The database is migrated to version 13, the last migration before this change, and given a
 * specification row and a subscription row; then the remaining migrations run. The version of the
 * new migration is not named here, so the test holds whichever version is next free when the change
 * is built.
 *
 * <p>The database is H2 in PostgreSQL mode, as everywhere in the test suite, so the types and
 * lengths are those H2 reports for the migration script; PostgreSQL itself is not exercised here.
 */
class DraftIdEtagLimitsMigrationTest {

  private static final String LAST_MIGRATION_BEFORE_THE_CHANGE = "13";

  /**
   * The last migration this test runs. V17 adds not null columns that the row seeded here does not
   * have, so the run stops before it (the shared folder holds V14 and then V17).
   */
  private static final String LAST_MIGRATION_OF_THE_CHANGE = "14";

  private static final String SPECIFICATION_TABLE = "intent_specification";
  private static final String SUBSCRIPTION_TABLE = "intent_specification_subscription";

  /** The longest ETag a write stores: a draft id of 128 characters, {@code -r} and 13 digits. */
  private static final int LONGEST_ETAG_WRITTEN = 143;

  private static final String SEEDED_DRAFT_ID = "id-draft-seeded-before-the-change";
  private static final String SEEDED_SUBSCRIPTION_ID = "sub-seeded-before-the-change";

  /** What JDBC metadata says about one column. */
  record Column(String name, int sqlType, int size, boolean nullable) {}

  private static String url;
  private static Map<String, Column> specificationColumnsBefore;
  private static Map<String, Column> specificationColumnsAfter;
  private static Map<String, Column> subscriptionColumnsBefore;
  private static Map<String, Column> subscriptionColumnsAfter;
  private static List<String> specificationRowBefore;
  private static List<String> subscriptionRowBefore;

  @BeforeAll
  static void migrateAPopulatedDatabase() throws Exception {
    url =
        "jdbc:h2:mem:draft-id-etag-limits-"
            + UUID.randomUUID()
            + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1";

    flyway(LAST_MIGRATION_BEFORE_THE_CHANGE).migrate();
    try (Connection connection = connect()) {
      specificationColumnsBefore = columns(connection, SPECIFICATION_TABLE);
      subscriptionColumnsBefore = columns(connection, SUBSCRIPTION_TABLE);
      insertSeededSpecification(connection);
      insertSeededSubscription(connection);
      specificationRowBefore =
          rowValues(connection, SPECIFICATION_TABLE, "draft_id", SEEDED_DRAFT_ID);
      subscriptionRowBefore =
          rowValues(connection, SUBSCRIPTION_TABLE, "subscription_id", SEEDED_SUBSCRIPTION_ID);
    }

    flyway(LAST_MIGRATION_OF_THE_CHANGE).migrate();
    try (Connection connection = connect()) {
      specificationColumnsAfter = columns(connection, SPECIFICATION_TABLE);
      subscriptionColumnsAfter = columns(connection, SUBSCRIPTION_TABLE);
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

  // ---- the etag column of a specification ------------------------------------------------------

  @Test
  @DisplayName("Migration: the etag of a specification was a varchar(128) and is a varchar(256)")
  void theEtagColumnOfASpecificationIsWidenedTo256() {
    assertThat(specificationColumnsBefore.get("etag"))
        .isEqualTo(new Column("etag", Types.VARCHAR, 128, false));
    assertThat(specificationColumnsAfter.get("etag"))
        .isEqualTo(new Column("etag", Types.VARCHAR, 256, false));
  }

  @Test
  @DisplayName("Storage: an etag of 256 characters is stored and one of 257 is refused")
  void anEtagOf256CharactersIsStoredAndOneMoreIsRefused() throws Exception {
    try (Connection connection = connect()) {
      assertThatCode(() -> insertSpecification(connection, uniqueDraftId(), "e".repeat(256)))
          .as("a specification with an etag of 256 characters")
          .doesNotThrowAnyException();

      assertThatThrownBy(() -> insertSpecification(connection, uniqueDraftId(), "e".repeat(257)))
          .isInstanceOfSatisfying(
              SQLException.class, refusal -> assertThat(refusal.getSQLState()).isEqualTo("22001"));
    }
  }

  @Test
  @DisplayName("Storage: a draft stored before the change takes the longest etag a write stores")
  void aDraftStoredBeforeTheChangeTakesTheLongestEtagAWriteStores() throws Exception {
    String draftId = "d".repeat(128);
    try (Connection connection = connect()) {
      insertSpecification(connection, draftId, draftId);
      String etag = draftId + "-r1790000000000";
      assertThat(etag).hasSize(LONGEST_ETAG_WRITTEN);

      try (PreparedStatement update =
          connection.prepareStatement(
              "update intent_specification set etag = ? where draft_id = ?")) {
        update.setString(1, etag);
        update.setString(2, draftId);
        assertThatCode(update::executeUpdate)
            .as("the write of the next etag of a draft with a 110-character slug")
            .doesNotThrowAnyException();
      }

      try (PreparedStatement select =
          connection.prepareStatement("select etag from intent_specification where draft_id = ?")) {
        select.setString(1, draftId);
        try (ResultSet result = select.executeQuery()) {
          assertThat(result.next()).isTrue();
          assertThat(result.getString(1)).isEqualTo(etag);
        }
      }
    }
  }

  // ---- everything else is as before ------------------------------------------------------------

  @Test
  @DisplayName("Migration: the draft id is still a varchar(128) and no other column changes")
  void theDraftIdAndEveryOtherColumnOfASpecificationAreAsBefore() {
    assertThat(specificationColumnsAfter.get("draft_id"))
        .isEqualTo(new Column("draft_id", Types.VARCHAR, 128, false));
    assertThat(specificationColumnsAfter.keySet())
        .containsExactlyInAnyOrderElementsOf(specificationColumnsBefore.keySet());
    for (String name : specificationColumnsBefore.keySet()) {
      if (!"etag".equals(name)) {
        assertThat(specificationColumnsAfter.get(name))
            .as("column %s", name)
            .isEqualTo(specificationColumnsBefore.get(name));
      }
    }
  }

  @Test
  @DisplayName("Storage: a draft id of 128 characters is stored and one of 129 is refused")
  void aDraftIdOf128CharactersIsStoredAndOneMoreIsRefused() throws Exception {
    try (Connection connection = connect()) {
      assertThatCode(() -> insertSpecification(connection, "d".repeat(127) + "1", "etag"))
          .as("a specification with a draft id of 128 characters")
          .doesNotThrowAnyException();

      assertThatThrownBy(() -> insertSpecification(connection, "d".repeat(129), "etag"))
          .isInstanceOfSatisfying(
              SQLException.class, refusal -> assertThat(refusal.getSQLState()).isEqualTo("22001"));
    }
  }

  @Test
  @DisplayName("Migration: a specification stored before the change keeps all its values")
  void aSpecificationStoredBeforeTheChangeKeepsAllItsValues() throws Exception {
    try (Connection connection = connect()) {
      assertThat(rowValues(connection, SPECIFICATION_TABLE, "draft_id", SEEDED_DRAFT_ID))
          .isEqualTo(specificationRowBefore)
          .contains("e".repeat(128));
    }
  }

  @Test
  @DisplayName("Migration: the etag of a hub subscription is still a varchar(128)")
  void theEtagColumnOfAHubSubscriptionIsAsBefore() {
    assertThat(subscriptionColumnsBefore.get("etag"))
        .isEqualTo(new Column("etag", Types.VARCHAR, 128, false));
    assertThat(subscriptionColumnsAfter).isEqualTo(subscriptionColumnsBefore);
  }

  @Test
  @DisplayName("Storage: a subscription etag of 128 characters is stored and one of 129 is refused")
  void aSubscriptionEtagOf128CharactersIsStoredAndOneMoreIsRefused() throws Exception {
    try (Connection connection = connect()) {
      assertThatCode(
              () -> insertSubscription(connection, UUID.randomUUID().toString(), "s".repeat(128)))
          .as("a subscription with an etag of 128 characters")
          .doesNotThrowAnyException();

      assertThatThrownBy(
              () -> insertSubscription(connection, UUID.randomUUID().toString(), "s".repeat(129)))
          .isInstanceOfSatisfying(
              SQLException.class, refusal -> assertThat(refusal.getSQLState()).isEqualTo("22001"));
    }
  }

  @Test
  @DisplayName("Migration: a subscription stored before the change keeps all its values")
  void aSubscriptionStoredBeforeTheChangeKeepsAllItsValues() throws Exception {
    try (Connection connection = connect()) {
      assertThat(
              rowValues(connection, SUBSCRIPTION_TABLE, "subscription_id", SEEDED_SUBSCRIPTION_ID))
          .isEqualTo(subscriptionRowBefore);
    }
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static Map<String, Column> columns(Connection connection, String table)
      throws SQLException {
    Map<String, Column> columns = new LinkedHashMap<>();
    DatabaseMetaData metaData = connection.getMetaData();
    try (ResultSet rows = metaData.getColumns(null, null, "%", "%")) {
      while (rows.next()) {
        if (table.equalsIgnoreCase(rows.getString("TABLE_NAME"))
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

  private static String uniqueDraftId() {
    return "id-draft-" + UUID.randomUUID();
  }

  /** A row with every value set, a draft id of 128 characters and an etag of its full length. */
  private static void insertSeededSpecification(Connection connection) throws SQLException {
    String draftId = SEEDED_DRAFT_ID;
    try (PreparedStatement insert =
        connection.prepareStatement(
            "insert into intent_specification (spec_id, spec_key, draft_id, version,"
                + " lifecycle_status, lineage_id, etag, resource_body, created_at, updated_at,"
                + " activated_at, retired_at, name, description, is_bundle, intent_layer)"
                + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      insert.setString(1, "ispec-seeded");
      insert.setString(2, "seeded");
      insert.setString(3, draftId);
      insert.setString(4, "1.1");
      insert.setString(5, "ACTIVE");
      insert.setString(6, "ispec-seeded");
      insert.setString(7, "e".repeat(128));
      insert.setString(8, "{\"name\":\"Seeded before the change\"}");
      insert.setTimestamp(9, Timestamp.from(Instant.parse("2026-01-02T03:04:05Z")));
      insert.setTimestamp(10, Timestamp.from(Instant.parse("2026-01-03T03:04:05Z")));
      insert.setTimestamp(11, Timestamp.from(Instant.parse("2026-01-04T03:04:05Z")));
      insert.setTimestamp(12, null);
      insert.setString(13, "Seeded before the change");
      insert.setString(14, "A specification written before the etag column was widened");
      insert.setBoolean(15, true);
      insert.setString(16, "BUSINESS");
      insert.executeUpdate();
    }
  }

  private static void insertSpecification(Connection connection, String draftId, String etag)
      throws SQLException {
    try (PreparedStatement insert =
        connection.prepareStatement(
            "insert into intent_specification (spec_id, spec_key, draft_id, lifecycle_status,"
                + " lineage_id, etag, resource_body, created_at, updated_at)"
                + " values (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      insert.setString(1, "ispec-storage");
      insert.setString(2, "storage");
      insert.setString(3, draftId);
      insert.setString(4, "DRAFT");
      insert.setString(5, "ispec-storage");
      insert.setString(6, etag);
      insert.setString(7, "{}");
      insert.setTimestamp(8, Timestamp.from(Instant.now()));
      insert.setTimestamp(9, Timestamp.from(Instant.now()));
      insert.executeUpdate();
    }
  }

  private static void insertSeededSubscription(Connection connection) throws SQLException {
    insertSubscription(connection, SEEDED_SUBSCRIPTION_ID, "s".repeat(128));
  }

  private static void insertSubscription(Connection connection, String subscriptionId, String etag)
      throws SQLException {
    try (PreparedStatement insert =
        connection.prepareStatement(
            "insert into intent_specification_subscription (record_id, subscription_id,"
                + " callback_url, query_expression, etag, resource_body, created_at, updated_at)"
                + " values (?, ?, ?, ?, ?, ?, ?, ?)")) {
      insert.setString(1, UUID.randomUUID().toString());
      insert.setString(2, subscriptionId);
      insert.setString(3, "https://consumer.example.com/listener/migration");
      insert.setString(4, "");
      insert.setString(5, etag);
      insert.setString(6, "{\"id\":\"migration\"}");
      insert.setTimestamp(7, Timestamp.from(Instant.parse("2026-01-02T03:04:05Z")));
      insert.setTimestamp(8, Timestamp.from(Instant.parse("2026-01-02T03:04:05Z")));
      insert.executeUpdate();
    }
  }

  /** Every column of the row with the given key, as text, in the order of the table. */
  private static List<String> rowValues(
      Connection connection, String table, String keyColumn, String key) throws SQLException {
    List<String> values = new ArrayList<>();
    try (PreparedStatement select =
        connection.prepareStatement("select * from " + table + " where " + keyColumn + " = ?")) {
      select.setString(1, key);
      try (ResultSet result = select.executeQuery()) {
        assertThat(result.next()).as("a row of %s for %s", table, key).isTrue();
        ResultSetMetaData metaData = result.getMetaData();
        for (int i = 1; i <= metaData.getColumnCount(); i++) {
          values.add(result.getString(i));
        }
      }
    }
    return values;
  }
}

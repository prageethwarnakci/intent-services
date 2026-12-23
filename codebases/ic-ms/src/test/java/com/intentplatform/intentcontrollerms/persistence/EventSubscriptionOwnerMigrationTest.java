package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentcontrollerms.functional.support.HubOwnerTestSupport;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/**
 * D6 part 2 migration: the new migration adds a nullable owner column to {@code event_subscription}
 * (additive, no default, no backfill), so a row written before it survives with a null owner and is
 * therefore {@code DEVOPS} only (ic-ms specification section 26.1). There was no existing migration
 * test; this applies the real migrations with Flyway itself to a throwaway in-memory H2 database,
 * stopping at the previous version (V6) to insert the legacy row, then migrating to the latest.
 */
class EventSubscriptionOwnerMigrationTest {

  private static final String URL =
      "jdbc:h2:mem:icsubownermigration;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1";

  @Test
  void aLegacyRowSurvivesTheOwnerMigrationWithANullOwner() throws Exception {
    Flyway.configure()
        .dataSource(URL, "sa", "")
        .locations("classpath:db/migration")
        .target("6")
        .load()
        .migrate();
    try (Connection connection = DriverManager.getConnection(URL, "sa", "");
        PreparedStatement insert =
            connection.prepareStatement(
                "insert into event_subscription (record_id, subscription_id, callback_url,"
                    + " query_expression, route_family, etag, created_at, updated_at, version)"
                    + " values ('rec-legacy', 'sub-legacy-1', 'https://ime.example.com/l',"
                    + " 'eventType=IntentCreateEvent', 'DOMAIN_INTENT_HUB',"
                    + " 'subscription-sub-legacy-1-v1', ?, ?, 0)")) {
      Timestamp now = Timestamp.from(Instant.now());
      insert.setTimestamp(1, now);
      insert.setTimestamp(2, now);
      insert.executeUpdate();
    }

    Flyway.configure()
        .dataSource(URL, "sa", "")
        .locations("classpath:db/migration")
        .load()
        .migrate();

    try (Connection connection = DriverManager.getConnection(URL, "sa", "");
        Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "select subscription_id, callback_url, "
                    + HubOwnerTestSupport.OWNER_COLUMN
                    + " from event_subscription where subscription_id = 'sub-legacy-1'")) {
      assertThat(rows.next()).as("the legacy row survived").isTrue();
      assertThat(rows.getString("callback_url")).isEqualTo("https://ime.example.com/l");
      assertThat(rows.getString(HubOwnerTestSupport.OWNER_COLUMN))
          .as("no backfill: the owner is null")
          .isNull();
    }
  }

  @Test
  void theOwnerColumnIsNullableWithNoDefault() throws Exception {
    String url = URL.replace("icsubownermigration", "icsubownercolumn");
    Flyway.configure()
        .dataSource(url, "sa", "")
        .locations("classpath:db/migration")
        .load()
        .migrate();

    try (Connection connection = DriverManager.getConnection(url, "sa", "");
        ResultSet column =
            connection
                .getMetaData()
                .getColumns(null, null, "event_subscription", HubOwnerTestSupport.OWNER_COLUMN)) {
      assertThat(column.next()).as("the owner column exists").isTrue();
      assertThat(column.getString("IS_NULLABLE")).isEqualTo("YES");
      assertThat(column.getString("COLUMN_DEF")).as("no default").isNull();
    }
  }
}

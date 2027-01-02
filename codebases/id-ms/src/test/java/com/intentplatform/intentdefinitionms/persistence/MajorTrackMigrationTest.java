package com.intentplatform.intentdefinitionms.persistence;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;

/**
 * The major-track migration on H2, with the locations the application names: the shared folder and
 * the folder for H2. The database is migrated to version 16, the last before the change, and then
 * to the end, so the test holds whichever migrations follow. The assertions are in {@link
 * MajorTrackSchemaContract}. The PostgreSQL run is {@link MajorTrackMigrationPostgresTest}.
 */
class MajorTrackMigrationTest extends MajorTrackSchemaContract {

  private static final String LAST_MIGRATION_BEFORE_THE_CHANGE = "16";
  private static String url;

  @BeforeAll
  static void migrate() {
    url =
        "jdbc:h2:mem:major-track-"
            + UUID.randomUUID()
            + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1";
    flyway(LAST_MIGRATION_BEFORE_THE_CHANGE).migrate();
    flyway(null).migrate();
  }

  private static Flyway flyway(String target) {
    var configuration =
        Flyway.configure()
            .dataSource(url, "sa", "")
            .locations("classpath:db/migration", "classpath:db/h2");
    if (target != null) {
      configuration = configuration.target(target);
    }
    return configuration.load();
  }

  @Override
  Connection connect() throws SQLException {
    return DriverManager.getConnection(url, "sa", "");
  }
}

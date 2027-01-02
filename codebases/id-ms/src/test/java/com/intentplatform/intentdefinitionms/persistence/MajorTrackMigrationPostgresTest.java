package com.intentplatform.intentdefinitionms.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The major-track migration on PostgreSQL 18.4, the version the platform pins, with the locations
 * the application names: the shared folder and the folder for PostgreSQL. The class is skipped, not
 * passed, on a machine without Docker. The assertions are in {@link MajorTrackSchemaContract}.
 */
@Testcontainers(disabledWithoutDocker = true)
class MajorTrackMigrationPostgresTest extends MajorTrackSchemaContract {

  private static final String LAST_MIGRATION_BEFORE_THE_CHANGE = "16";

  @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.4");

  @BeforeAll
  static void migrate() {
    flyway(LAST_MIGRATION_BEFORE_THE_CHANGE).migrate();
    flyway(null).migrate();
  }

  private static Flyway flyway(String target) {
    var configuration =
        Flyway.configure()
            .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
            .locations("classpath:db/migration", "classpath:db/postgresql")
            // The V16 index is built concurrently, which cannot run inside Flyway's lock
            // transaction.
            .configuration(java.util.Map.of("flyway.postgresql.transactional.lock", "false"));
    if (target != null) {
      configuration = configuration.target(target);
    }
    return configuration.load();
  }

  @Override
  Connection connect() throws SQLException {
    return POSTGRES.createConnection("");
  }
}

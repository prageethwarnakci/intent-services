package com.intentplatform.intentintelligencems.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentintelligencems.IntentIntelligenceApplication;
import com.intentplatform.intentintelligencems.resolution.ConsumedSequenceRepository;
import com.intentplatform.intentintelligencems.resolution.ResolutionStateRepository;
import com.intentplatform.intentintelligencems.resolution.SharedPostgres;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

class PersistenceStartupTest {

  private static ConfigurableApplicationContext start(String... settings) {
    List<String> arguments = new ArrayList<>(List.of("--server.port=0"));
    for (String setting : settings) {
      arguments.add("--" + setting);
    }
    return SpringApplication.run(
        IntentIntelligenceApplication.class, arguments.toArray(String[]::new));
  }

  @Test
  void withTheDatabaseOffTheServiceStartsWithNoDataSourceFlywayOrRepository() {
    try (ConfigurableApplicationContext context = start()) {
      assertThat(context.getBeansOfType(DataSource.class)).isEmpty();
      assertThat(context.getBeansOfType(Flyway.class)).isEmpty();
      assertThat(context.getBeansOfType(ResolutionStateRepository.class)).isEmpty();
      assertThat(context.getBeansOfType(ConsumedSequenceRepository.class)).isEmpty();
    }
  }

  @Test
  void withTheDatabaseOnTheServiceMigratesItFromTheIntentDatasourceVariables() {
    PostgreSQLContainer postgres = SharedPostgres.container();
    String database = "startup_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(
            new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()))
        .execute("create database " + database);
    String url = postgres.getJdbcUrl().replace("/" + postgres.getDatabaseName(), "/" + database);

    try (ConfigurableApplicationContext context =
        start(
            "intent.external.postgres.enabled=true",
            "INTENT_DATASOURCE_URL=" + url,
            "INTENT_DATASOURCE_USERNAME=" + postgres.getUsername(),
            "INTENT_DATASOURCE_PASSWORD=" + postgres.getPassword())) {
      assertThat(context.getBeansOfType(DataSource.class)).hasSize(1);
      assertThat(context.getBeansOfType(Flyway.class)).hasSize(1);
      assertThat(context.getBeansOfType(ResolutionStateRepository.class)).hasSize(1);
      assertThat(context.getBeansOfType(ConsumedSequenceRepository.class)).hasSize(1);
      assertThat(
              new JdbcTemplate(context.getBean(DataSource.class))
                  .queryForList(
                      "select version from flyway_schema_history where success", String.class))
          .containsExactly("1");
    }
  }

  @Test
  void withTheDatabaseOnAndNoUrlTheStartFails() {
    assertThatThrownBy(() -> start("intent.external.postgres.enabled=true").close())
        .hasStackTraceContaining("DataSource");
  }

  @Test
  void withTheDatabaseOnAndUnreachableTheStartFails() {
    assertThatThrownBy(
            () ->
                start(
                        "intent.external.postgres.enabled=true",
                        "spring.datasource.url=jdbc:postgresql://127.0.0.1:1/intent",
                        "spring.datasource.username=intent",
                        "spring.datasource.password=unused",
                        "spring.datasource.hikari.connection-timeout=2000")
                    .close())
        .hasStackTraceContaining("127.0.0.1:1");
  }
}

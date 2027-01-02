package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.Location;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The Flyway locations of the group list cost fix on H2 (OpenSpec change {@code
 * id-ms-group-list-cost}, task 2.2; design D-H; capability {@code id-ms-group-list-cost},
 * requirement "The schema additions are expand-only").
 *
 * <p>The main {@code application.yml} is to set {@code spring.flyway.locations} to {@code
 * classpath:db/migration,classpath:db/{vendor}}. Spring Boot replaces {@code {vendor}} with the id
 * of the connected database, so PostgreSQL meets {@code db/postgresql} and H2 meets {@code db/h2},
 * a folder that does not exist. The tests run on H2 and the PostgreSQL-only script uses {@code
 * text_pattern_ops}, which H2 cannot parse, so the whole design rests on H2 never reaching that
 * script. This class starts Boot's own Flyway configuration on a fresh in-memory H2 database in
 * PostgreSQL mode, as the service's tests configure it, with the value the main file holds (read
 * from {@code src/main/resources}, because {@code src/test/resources/application.yml} shadows it
 * and sets no location), and reads what Flyway did. The context is the data source and Flyway
 * configuration of the application, not the whole application, so the verdict is about the
 * locations alone.
 *
 * <p>The tests on the main value are red before the change: the main file sets no location, and the
 * script that H2 must not run does not exist. The test with the shared location alone passes before
 * and after.
 */
class GroupListVendorLocationTest {

  private static final String SHARED_LOCATION = "classpath:db/migration";
  private static final String VENDOR_LOCATION = "classpath:db/{vendor}";
  private static final String H2_LOCATION = "classpath:db/h2";
  private static final String MIGRATION_PATH = "db/postgresql/V15__add_group_list_indexes.sql";
  private static final String H2_MIGRATION_PATH = "db/h2/V16__add_audit_timestamp_index.sql";
  private static final String LAST_SHARED_VERSION = "17";
  private static final String H2_VERSION = "16";

  private static final List<String> SHARED_VERSIONS =
      List.of("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13", "14", "17");

  /** What Flyway did in one context. */
  private record Outcome(
      Throwable startupFailure,
      List<String> locations,
      List<String> appliedVersions,
      String currentVersion,
      long pending,
      long failedRows,
      List<String> historyRows,
      List<String> indexes) {}

  // ---- the main value on H2 --------------------------------------------------------------------

  @Test
  @DisplayName(
      "Locations: the main value starts on H2 and ends at version 17, with its own V16 audit timestamp index before it")
  void theMainValueStartsOnH2AndEndsAtVersion16() {
    Outcome outcome = start(mainValue());
    List<String> sharedThenH2 = new ArrayList<>(SHARED_VERSIONS);
    sharedThenH2.add(sharedThenH2.indexOf(LAST_SHARED_VERSION), H2_VERSION);

    assertThat(outcome.startupFailure()).as("the context started").isNull();
    assertThat(outcome.appliedVersions())
        .as(
            "H2 applies the shared migrations V1 to V14 and V17 and its own V16, and never the PostgreSQL V15")
        .containsExactlyElementsOf(sharedThenH2);
    assertThat(outcome.currentVersion()).isEqualTo(LAST_SHARED_VERSION);
    assertThat(outcome.pending()).as("migrations left pending").isZero();
    assertThat(outcome.failedRows()).as("failed rows in the history").isZero();
  }

  @Test
  @DisplayName(
      "Locations: {vendor} becomes h2 on H2, a folder that holds only the audit timestamp index")
  void theVendorLocationBecomesH2AndHoldsOnlyTheAuditTimestampIndex() {
    Outcome outcome = start(mainValue());

    assertThat(outcome.startupFailure()).as("the context started").isNull();
    assertThat(outcome.locations())
        .as(
            "the locations Flyway scanned, whatever order it reports them in: the shared one and"
                + " the one {vendor} resolved to, and no other")
        .containsExactlyInAnyOrder(SHARED_LOCATION, H2_LOCATION);
    assertThat(GroupListVendorLocationTest.class.getClassLoader().getResource(H2_MIGRATION_PATH))
        .as(
            "db/h2 on the main classpath holds V16, the one migration H2 takes besides the shared ones")
        .isNotNull();
  }

  @Test
  @DisplayName(
      "Locations: the PostgreSQL script is on the classpath and H2 neither applies nor attempts it")
  void noMigrationOfTheVendorLocationIsAppliedOrAttemptedOnH2() {
    assertThat(GroupListVendorLocationTest.class.getClassLoader().getResource(MIGRATION_PATH))
        .as(
            "%s on the main classpath: without it 'H2 never meets V15' proves nothing (design D-H)",
            MIGRATION_PATH)
        .isNotNull();

    Outcome outcome = start(mainValue());

    assertThat(outcome.startupFailure()).as("H2 did not fail on the PostgreSQL script").isNull();
    assertThat(outcome.appliedVersions()).as("applied versions").doesNotContain("15");
    assertThat(outcome.historyRows())
        .as("rows of the history table, applied or failed: V15 is not among them")
        .noneMatch(row -> row.startsWith("15 "));
    assertThat(outcome.failedRows()).as("failed attempts").isZero();
    assertThat(outcome.pending())
        .as("pending, which would be an attempt at the next start")
        .isZero();
    assertThat(outcome.indexes())
        .as("the indexes of the script do not exist on H2")
        .doesNotContain(
            "idx_intent_specification_created_at", "idx_intent_specification_spec_key_bytes");
  }

  @Test
  @DisplayName(
      "Locations: the main value leaves the history of the shared location alone, plus the one V16 row")
  void theMainValueLeavesTheHistoryOfTheSharedLocationAlonePlusV16() {
    Outcome withVendor = start(mainValue());
    Outcome sharedOnly = start(SHARED_LOCATION);

    assertThat(withVendor.startupFailure()).as("main value").isNull();
    assertThat(sharedOnly.startupFailure()).as("shared location alone").isNull();
    int shared = sharedOnly.historyRows().size();
    assertThat(withVendor.historyRows())
        .as("one more row than the shared location alone leaves: H2's V16")
        .hasSize(shared + 1);
    List<String> withoutV16 =
        withVendor.historyRows().stream().filter(row -> !row.startsWith(H2_VERSION + " ")).toList();
    assertThat(withoutV16)
        .as(
            "the history rows (version, description, script, checksum, success) of the shared"
                + " migrations V1 to V14 and V17")
        .isEqualTo(sharedOnly.historyRows());
    assertThat(withVendor.historyRows().stream().filter(row -> row.startsWith(H2_VERSION + " ")))
        .as("the extra row is V16, applied")
        .singleElement()
        .satisfies(row -> assertThat(row).endsWith(" true"));
    assertThat(withVendor.indexes())
        .as("the indexes of the schema")
        .isEqualTo(sharedOnly.indexes());
  }

  @Test
  @DisplayName(
      "Locations: a fixed db/postgresql folder would break H2, which is why {vendor} selects it")
  void aFixedPostgreSqlFolderWouldBreakH2() {
    assertThat(GroupListVendorLocationTest.class.getClassLoader().getResource(MIGRATION_PATH))
        .as("%s on the main classpath: the script that H2 cannot run", MIGRATION_PATH)
        .isNotNull();

    Outcome outcome = start(SHARED_LOCATION + ",classpath:db/postgresql");

    assertThat(outcome.startupFailure())
        .as("H2 reads text_pattern_ops in V15 as a syntax error, so this context must not start")
        .isNotNull();
    assertThat(messagesOf(outcome.startupFailure()))
        .as("the failure names the migration that H2 could not run")
        .contains("V15__add_group_list_indexes");
  }

  // ---- the shared location alone: the negative case that passes before and after ----------------

  @Test
  @DisplayName(
      "Locations: with the shared location alone H2 also ends at version 17 (the vendor location is optional)")
  void theSharedLocationAloneAlsoEndsAtVersion14() {
    Outcome outcome = start(SHARED_LOCATION);

    assertThat(outcome.startupFailure()).as("the context started").isNull();
    assertThat(outcome.locations()).containsExactly(SHARED_LOCATION);
    assertThat(outcome.appliedVersions()).containsExactlyElementsOf(SHARED_VERSIONS);
    assertThat(outcome.currentVersion()).isEqualTo(LAST_SHARED_VERSION);
    assertThat(outcome.pending()).isZero();
    assertThat(outcome.failedRows()).isZero();
  }

  // ---- helpers ---------------------------------------------------------------------------------

  /** The value the main {@code application.yml} sets, which the application runs with. */
  private static String mainValue() {
    List<String> locations = MainFlywayLocations.ofMainApplicationYaml();
    assertThat(locations)
        .as(
            "spring.flyway.locations in src/main/resources/application.yml: the vendor location is"
                + " what keeps the PostgreSQL script off H2 (design D-H)")
        .containsExactly(SHARED_LOCATION, VENDOR_LOCATION);
    return String.join(",", locations);
  }

  private static ApplicationContextRunner runner(String locations) {
    String database = "vendor-location-" + UUID.randomUUID();
    return new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class))
        .withPropertyValues(
            "spring.datasource.url=jdbc:h2:mem:"
                + database
                + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.flyway.enabled=true",
            "spring.flyway.locations=" + locations);
  }

  private static Outcome start(String locations) {
    AtomicReference<Outcome> outcome = new AtomicReference<>();
    runner(locations)
        .run(
            context -> {
              if (context.getStartupFailure() != null) {
                outcome.set(
                    new Outcome(
                        context.getStartupFailure(),
                        List.of(),
                        List.of(),
                        null,
                        0,
                        0,
                        List.of(),
                        List.of()));
                return;
              }
              Flyway flyway = context.getBean(Flyway.class);
              JdbcTemplate jdbc = new JdbcTemplate(context.getBean(DataSource.class));
              outcome.set(
                  new Outcome(
                      null,
                      Arrays.stream(flyway.getConfiguration().getLocations())
                          .map(Location::getDescriptor)
                          .toList(),
                      Arrays.stream(flyway.info().applied())
                          .filter(info -> info.getVersion() != null)
                          .map(info -> info.getVersion().getVersion())
                          .toList(),
                      flyway.info().current() == null
                          ? null
                          : flyway.info().current().getVersion().getVersion(),
                      Arrays.stream(flyway.info().pending()).count(),
                      jdbc.queryForObject(
                          "select count(*) from flyway_schema_history where success = false",
                          Long.class),
                      jdbc.query(
                          "select version, description, script, checksum, success"
                              + " from flyway_schema_history order by installed_rank",
                          (row, number) ->
                              row.getString("version")
                                  + " "
                                  + row.getString("description")
                                  + " "
                                  + row.getString("script")
                                  + " "
                                  + row.getObject("checksum")
                                  + " "
                                  + row.getBoolean("success")),
                      jdbc.queryForList(
                          "select lower(INDEX_NAME) from INFORMATION_SCHEMA.INDEXES"
                              + " where lower(TABLE_NAME) = 'intent_specification'"
                              + " order by 1",
                          String.class)));
            });
    return outcome.get();
  }

  private static String messagesOf(Throwable failure) {
    StringBuilder messages = new StringBuilder();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      messages.append(cause.getMessage()).append('\n');
    }
    return messages.toString();
  }
}

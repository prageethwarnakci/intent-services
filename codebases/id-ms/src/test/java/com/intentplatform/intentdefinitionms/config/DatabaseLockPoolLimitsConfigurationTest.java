package com.intentplatform.intentdefinitionms.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.util.stream.Stream;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.Environment;

/**
 * OpenSpec change {@code id-ms-lock-timeout-and-pool-limits}, designs D-A and D-B: the lock
 * timeout, the pool size and the connection wait are explicit settings with defaults (5000 ms, 10
 * connections, 5000 ms) that deployment configuration can override one by one.
 *
 * <p>The files are the real ones, read the way Spring Boot reads them: an {@link
 * ApplicationContextRunner} with the {@link ConfigDataApplicationContextInitializer} loads {@code
 * application.yml} and the file of the active profile from {@code src/main/resources} (the test
 * resource {@code application.yml} shadows the main file on the classpath, so the config location
 * is pointed at the source directory) and resolves {@code ${NAME:default}} placeholders against the
 * environment. The three keys are then bound onto a {@link HikariDataSource} as Boot binds {@code
 * spring.datasource.hikari}, so a key that Hikari does not know cannot pass. Placeholders resolve
 * from system properties as from environment variables, so the override cases set the {@code
 * INTENT_DATASOURCE_*} variables as system properties for the run of one context only; the runner
 * clears them afterwards.
 *
 * <p>{@code connection-init-sql} is set in the {@code prod} and {@code kind} profiles only: H2 (the
 * default profile in tests, and {@code local}) accepts {@code SET lock_timeout} and applies it as
 * its own session lock timeout, which would replace the {@code LOCK_TIMEOUT} that the tests and the
 * {@code local} profile choose.
 */
class DatabaseLockPoolLimitsConfigurationTest {

  private static final String LOCK_TIMEOUT = "INTENT_DATASOURCE_LOCK_TIMEOUT_MS";
  private static final String POOL_MAX_SIZE = "INTENT_DATASOURCE_POOL_MAX_SIZE";
  private static final String CONNECTION_TIMEOUT = "INTENT_DATASOURCE_CONNECTION_TIMEOUT_MS";
  private static final String MAIN_RESOURCES = "file:src/main/resources/";
  private static final String STATEMENT_TIMEOUT = "INTENT_DATASOURCE_STATEMENT_TIMEOUT_MS";
  private static final String DEFAULT_LOCK_TIMEOUT_SQL =
      "SET lock_timeout = 5000; SET statement_timeout = 30000";

  /** The three settings as Hikari holds them after Boot has bound the profile's files. */
  private record Settings(
      int maximumPoolSize, long connectionTimeoutMs, String connectionInitSql) {}

  private static Settings settings(String profile, String... systemProperties) {
    Settings[] bound = new Settings[1];
    ApplicationContextRunner runner =
        new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withPropertyValues(
                "spring.config.location=" + MAIN_RESOURCES,
                "INTENT_DATASOURCE_URL=jdbc:postgresql://postgres.intent.svc.cluster.local:5432/intent",
                "INTENT_DATASOURCE_USERNAME=intent",
                "INTENT_DATASOURCE_PASSWORD=intent",
                "INTENT_DATASOURCE_SSL_ROOT_CERT=/x.crt")
            .withSystemProperties(systemProperties);
    if (profile != null) {
      runner = runner.withPropertyValues("spring.profiles.active=" + profile);
    }
    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          bound[0] = bind(context.getEnvironment());
        });
    return bound[0];
  }

  private static Settings bind(Environment environment) {
    assertThat(environment.getProperty("spring.application.name"))
        .as("the main application.yml was read, not the test resource that shadows it")
        .isEqualTo("intent-definition-ms");
    HikariDataSource hikari = new HikariDataSource();
    Binder.get(environment).bind("spring.datasource.hikari", Bindable.ofInstance(hikari));
    return new Settings(
        hikari.getMaximumPoolSize(), hikari.getConnectionTimeout(), hikari.getConnectionInitSql());
  }

  /** Every setting is compared, so one failing run lists every value that is not as expected. */
  private static void assertSettings(
      Settings actual, int maximumPoolSize, long connectionTimeoutMs, String connectionInitSql) {
    SoftAssertions.assertSoftly(
        soft -> {
          soft.assertThat(actual.maximumPoolSize())
              .as("maximum-pool-size")
              .isEqualTo(maximumPoolSize);
          soft.assertThat(actual.connectionTimeoutMs())
              .as("connection-timeout")
              .isEqualTo(connectionTimeoutMs);
          soft.assertThat(actual.connectionInitSql())
              .as("connection-init-sql")
              .isEqualTo(connectionInitSql);
        });
  }

  static Stream<Arguments> deployedProfiles() {
    return Stream.of(Arguments.of("prod"), Arguments.of("kind"));
  }

  /** The default profile (no profile is active, as in a unit test) and {@code local}. */
  static Stream<Arguments> profilesOnH2() {
    return Stream.of(Arguments.of((String) null), Arguments.of("local"));
  }

  static Stream<Arguments> allProfiles() {
    return Stream.concat(deployedProfiles(), profilesOnH2());
  }

  // ---- the deployed profiles -------------------------------------------------------------------

  @ParameterizedTest(name = "profile {0}")
  @MethodSource("deployedProfiles")
  @DisplayName("a deployed profile defaults to a 5000 ms lock timeout, 10 connections and 5000 ms")
  void aDeployedProfileHasTheDefaultLockTimeoutAndPoolLimits(String profile) {
    assertSettings(settings(profile), 10, 5000, DEFAULT_LOCK_TIMEOUT_SQL);
  }

  @ParameterizedTest(name = "profile {0}")
  @MethodSource("deployedProfiles")
  @DisplayName("a deployed profile uses 2000 ms, 20 connections and 3000 ms when all three are set")
  void aDeployedProfileUsesTheValuesOfTheThreeVariables(String profile) {
    Settings settings =
        settings(
            profile, LOCK_TIMEOUT + "=2000", POOL_MAX_SIZE + "=20", CONNECTION_TIMEOUT + "=3000");

    assertSettings(settings, 20, 3000, "SET lock_timeout = 2000; SET statement_timeout = 30000");
  }

  @ParameterizedTest(name = "profile {0}")
  @MethodSource("deployedProfiles")
  void theLockTimeoutVariableMovesOnlyTheLockTimeout(String profile) {
    assertSettings(
        settings(profile, LOCK_TIMEOUT + "=2000"),
        10,
        5000,
        "SET lock_timeout = 2000; SET statement_timeout = 30000");
  }

  @ParameterizedTest(name = "profile {0}")
  @MethodSource("deployedProfiles")
  void theStatementTimeoutVariableMovesOnlyTheStatementTimeout(String profile) {
    assertSettings(
        settings(profile, STATEMENT_TIMEOUT + "=12000"),
        10,
        5000,
        "SET lock_timeout = 5000; SET statement_timeout = 12000");
  }

  @ParameterizedTest(name = "profile {0}")
  @MethodSource("deployedProfiles")
  void thePoolSizeVariableMovesOnlyThePoolSize(String profile) {
    assertSettings(settings(profile, POOL_MAX_SIZE + "=20"), 20, 5000, DEFAULT_LOCK_TIMEOUT_SQL);
  }

  @ParameterizedTest(name = "profile {0}")
  @MethodSource("deployedProfiles")
  void theConnectionTimeoutVariableMovesOnlyTheConnectionWait(String profile) {
    assertSettings(
        settings(profile, CONNECTION_TIMEOUT + "=3000"), 10, 3000, DEFAULT_LOCK_TIMEOUT_SQL);
  }

  @Test
  @DisplayName("the TLS settings of the prod profile stay beside the lock timeout statement")
  void theProdProfileKeepsItsTlsDataSourcePropertiesBesideTheLockTimeoutStatement() {
    new ApplicationContextRunner()
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withPropertyValues(
            "spring.config.location=" + MAIN_RESOURCES,
            "spring.profiles.active=prod",
            "INTENT_DATASOURCE_SSL_ROOT_CERT=/x.crt")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              Environment environment = context.getEnvironment();
              SoftAssertions.assertSoftly(
                  soft -> {
                    soft.assertThat(
                            environment.getProperty(
                                "spring.datasource.hikari.data-source-properties.sslmode"))
                        .as("sslmode")
                        .isEqualTo("verify-full");
                    soft.assertThat(
                            environment.getProperty(
                                "spring.datasource.hikari.data-source-properties.sslrootcert"))
                        .as("sslrootcert")
                        .isEqualTo("/x.crt");
                    soft.assertThat(
                            environment.getProperty("spring.datasource.hikari.connection-init-sql"))
                        .as("connection-init-sql")
                        .isEqualTo(DEFAULT_LOCK_TIMEOUT_SQL);
                  });
            });
  }

  // ---- the default profile and local: H2 -------------------------------------------------------

  @ParameterizedTest(name = "profile {0}")
  @MethodSource("profilesOnH2")
  @DisplayName("the default profile and local state the two pool limits and no lock timeout")
  void theDefaultProfileAndLocalHaveThePoolLimitsAndNoLockTimeoutStatement(String profile) {
    assertSettings(settings(profile), 10, 5000, null);
  }

  @ParameterizedTest(name = "profile {0}")
  @MethodSource("profilesOnH2")
  @DisplayName("the default profile and local use the pool variables and ignore the lock timeout")
  void theDefaultProfileAndLocalUseThePoolVariablesButNeverSetALockTimeoutStatement(
      String profile) {
    Settings settings =
        settings(
            profile,
            LOCK_TIMEOUT + "=2000",
            STATEMENT_TIMEOUT + "=12000",
            POOL_MAX_SIZE + "=20",
            CONNECTION_TIMEOUT + "=3000");

    assertSettings(settings, 20, 3000, null);
  }

  // ---- every profile: the two pool variables are independent -----------------------------------

  @ParameterizedTest(name = "profile {0}")
  @MethodSource("allProfiles")
  void thePoolSizeVariableDoesNotMoveTheConnectionWaitInAnyProfile(String profile) {
    assertThat(settings(profile, POOL_MAX_SIZE + "=20").connectionTimeoutMs()).isEqualTo(5000);
  }

  @ParameterizedTest(name = "profile {0}")
  @MethodSource("allProfiles")
  void theConnectionTimeoutVariableDoesNotMoveThePoolSizeInAnyProfile(String profile) {
    assertThat(settings(profile, CONNECTION_TIMEOUT + "=3000").maximumPoolSize()).isEqualTo(10);
  }
}

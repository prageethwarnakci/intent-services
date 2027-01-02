package com.intentplatform.intentdefinitionms.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.scheduling.support.CronExpression;

/**
 * The settings of the audit retention purge (OpenSpec change {@code id-ms-audit-retention}, task
 * 3.1; capability {@code id-ms-audit-retention}, requirement "Retention settings are validated at
 * start-up"; ID MS specification 3.17 "Settings"; ID-AC-052 to ID-AC-055).
 *
 * <p>The settings are the record {@link AuditRetentionProperties} bound to {@code
 * intent.audit.retention}, in a context that holds nothing but that binding, the way the other
 * start-up tests of this module do it; an invalid value must stop that context, and a valid one
 * must start it with the values it was given. The defaults live in the record, not in an {@code
 * application.yml}, because the test {@code application.yml} replaces the main one, so every
 * context that binds the record gets them. That the application itself registers the record, and so
 * stops on an invalid value, is {@code AuditRetentionApplicationStartupTest}.
 *
 * <p>Each invalid value is tried with the purge disabled and with it enabled (with both periods set
 * where the case is not about the periods), because the specification validates at start-up whether
 * or not the purge runs.
 */
class AuditRetentionSettingsTest {

  private static final String PREFIX = "intent.audit.retention.";
  private static final String NEVER_FIRES = "0 0 0 31 2 *";

  @TestConfiguration(proxyBeanMethods = false)
  @EnableConfigurationProperties(AuditRetentionProperties.class)
  static class Wiring {}

  private static ApplicationContextRunner runner(List<String> settings) {
    return new ApplicationContextRunner()
        .withUserConfiguration(Wiring.class)
        .withPropertyValues(settings.toArray(String[]::new));
  }

  /** The settings as {@code intent.audit.retention.<setting>} property values. */
  private static List<String> with(String... settings) {
    return Arrays.stream(settings).map(setting -> PREFIX + setting).toList();
  }

  // ---- the defaults and the names --------------------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-052: with no setting the purge is disabled, dry run is on, the batch limits and the schedule are the documented defaults, and the periods have none")
  void theDefaultsBind() {
    runner(List.of())
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              AuditRetentionProperties settings = context.getBean(AuditRetentionProperties.class);
              assertThat(settings.enabled()).as("enabled").isFalse();
              assertThat(settings.dryRun()).as("dry-run").isTrue();
              assertThat((Object) settings.allowedReadDays()).as("allowed-read-days").isNull();
              assertThat((Object) settings.governanceDays()).as("governance-days").isNull();
              assertThat(settings.batchSize()).as("batch-size").isEqualTo(5000);
              assertThat(settings.maxBatches()).as("max-batches").isEqualTo(200);
              assertThat(settings.cron()).as("cron, in UTC").isEqualTo("0 15 * * * *");
            });
  }

  @Test
  @DisplayName(
      "ID-AC-052: the default schedule and the schedule these tests use are valid cron expressions")
  void theDefaultScheduleAndTheNeverFiringOneAreValid() {
    assertThat(CronExpression.isValidExpression("0 15 * * * *")).isTrue();
    assertThat(CronExpression.isValidExpression(NEVER_FIRES))
        .as("the test schedule is accepted by Spring")
        .isTrue();
    assertThat(CronExpression.parse(NEVER_FIRES).next(java.time.LocalDateTime.now()))
        .as("and it never fires, so a context that enables the purge runs nothing by itself")
        .isNull();
  }

  @Test
  @DisplayName("ID-AC-052: every setting binds the value it is given")
  void everyValidSettingBinds() {
    runner(
            with(
                "enabled=true",
                "dry-run=false",
                "allowed-read-days=90",
                "governance-days=365",
                "batch-size=250",
                "max-batches=7",
                "cron=" + NEVER_FIRES))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              AuditRetentionProperties settings = context.getBean(AuditRetentionProperties.class);
              assertThat(settings.enabled()).isTrue();
              assertThat(settings.dryRun()).isFalse();
              assertThat(settings.allowedReadDays()).isEqualTo(90);
              assertThat(settings.governanceDays()).isEqualTo(365);
              assertThat(settings.batchSize()).isEqualTo(250);
              assertThat(settings.maxBatches()).isEqualTo(7);
              assertThat(settings.cron()).isEqualTo(NEVER_FIRES);
            });
  }

  @Test
  @DisplayName(
      "ID-AC-052: the settings are read from the INTENT_AUDIT_RETENTION_* variables of ID MS specification 3.17")
  void theSettingsBindFromTheEnvironmentVariablesOfTheSpecification() {
    Map<String, Object> environment =
        Map.of(
            "INTENT_AUDIT_RETENTION_ENABLED", "true",
            "INTENT_AUDIT_RETENTION_DRY_RUN", "false",
            "INTENT_AUDIT_RETENTION_ALLOWED_READ_DAYS", "90",
            "INTENT_AUDIT_RETENTION_GOVERNANCE_DAYS", "365",
            "INTENT_AUDIT_RETENTION_BATCH_SIZE", "250",
            "INTENT_AUDIT_RETENTION_MAX_BATCHES", "7",
            "INTENT_AUDIT_RETENTION_CRON", NEVER_FIRES);

    new ApplicationContextRunner()
        .withUserConfiguration(Wiring.class)
        .withInitializer(
            context ->
                context
                    .getEnvironment()
                    .getPropertySources()
                    .addFirst(new SystemEnvironmentPropertySource("testEnvironment", environment)))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              AuditRetentionProperties settings = context.getBean(AuditRetentionProperties.class);
              assertThat(settings.enabled()).isTrue();
              assertThat(settings.dryRun()).isFalse();
              assertThat(settings.allowedReadDays()).isEqualTo(90);
              assertThat(settings.governanceDays()).isEqualTo(365);
              assertThat(settings.batchSize()).isEqualTo(250);
              assertThat(settings.maxBatches()).isEqualTo(7);
              assertThat(settings.cron()).isEqualTo(NEVER_FIRES);
            });
  }

  // ---- start-up fails --------------------------------------------------------------------------

  static Stream<Arguments> invalidSettings() {
    String both = "allowed-read-days=90";
    String long365 = "governance-days=365";
    return Stream.of(
        // ID-AC-053: an enabled purge needs both periods, with dry run on or off.
        Arguments.of("enabled, dry run on by default, no period", with("enabled=true")),
        Arguments.of(
            "enabled, dry run on, only the short period",
            with("enabled=true", "dry-run=true", both)),
        Arguments.of(
            "enabled, dry run on, only the long period",
            with("enabled=true", "dry-run=true", long365)),
        Arguments.of("enabled, dry run off, no period", with("enabled=true", "dry-run=false")),
        Arguments.of(
            "enabled, dry run off, only the short period",
            with("enabled=true", "dry-run=false", both)),
        Arguments.of(
            "enabled, dry run off, only the long period",
            with("enabled=true", "dry-run=false", long365)),
        // ID-AC-053: the short period has a floor of 30 days, disabled or enabled.
        Arguments.of("short period 29, disabled", with("allowed-read-days=29", long365)),
        Arguments.of("short period 29 alone, disabled", with("allowed-read-days=29")),
        Arguments.of(
            "short period 29, enabled", with("enabled=true", "allowed-read-days=29", long365)),
        Arguments.of("short period 0, disabled", with("allowed-read-days=0")),
        Arguments.of("short period -1, disabled", with("allowed-read-days=-1")),
        // ID-AC-053: the long period is not under the short one, disabled or enabled.
        Arguments.of(
            "long 60 under short 90, disabled", with("allowed-read-days=90", "governance-days=60")),
        Arguments.of(
            "long 60 under short 90, enabled",
            with("enabled=true", "allowed-read-days=90", "governance-days=60")),
        Arguments.of(
            "long 89 under short 90, disabled", with("allowed-read-days=90", "governance-days=89")),
        // ID-AC-054: the batch size is 1 to 10000.
        Arguments.of("batch-size 0, disabled", with("batch-size=0")),
        Arguments.of(
            "batch-size 0, enabled with both periods",
            with("enabled=true", both, long365, "batch-size=0")),
        Arguments.of("batch-size 10001, disabled", with("batch-size=10001")),
        Arguments.of(
            "batch-size 10001, enabled with both periods",
            with("enabled=true", both, long365, "batch-size=10001")),
        Arguments.of("batch-size -1, disabled", with("batch-size=-1")),
        // ID-AC-054: at least one batch per step.
        Arguments.of("max-batches 0, disabled", with("max-batches=0")),
        Arguments.of(
            "max-batches 0, enabled with both periods",
            with("enabled=true", both, long365, "max-batches=0")),
        Arguments.of("max-batches -1, disabled", with("max-batches=-1")),
        // ID-AC-054: the schedule is a valid Spring cron expression of six fields.
        Arguments.of(
            "cron that is not an expression, disabled", with("cron=not a cron expression")),
        Arguments.of(
            "cron that is not an expression, enabled with both periods",
            with("enabled=true", both, long365, "cron=not a cron expression")),
        Arguments.of("cron of five fields, disabled", with("cron=0 15 * * *")),
        Arguments.of(
            "cron of five fields, enabled with both periods",
            with("enabled=true", both, long365, "cron=0 15 * * *")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidSettings")
  @DisplayName("ID-AC-053, ID-AC-054: an invalid setting stops start-up")
  void anInvalidSettingStopsStartUp(String name, List<String> settings) {
    runner(settings)
        .run(context -> assertThat(context).as("start-up with %s", settings).hasFailed());
  }

  // ---- start-up succeeds -----------------------------------------------------------------------

  static Stream<Arguments> validSettings() {
    String both = "allowed-read-days=90";
    String long365 = "governance-days=365";
    return Stream.of(
        Arguments.of("no setting at all", with()),
        Arguments.of(
            "enabled with the example periods, dry run on by default",
            with("enabled=true", both, long365)),
        Arguments.of(
            "enabled with the example periods, dry run on",
            with("enabled=true", "dry-run=true", both, long365)),
        Arguments.of(
            "enabled with the example periods, dry run off",
            with("enabled=true", "dry-run=false", both, long365)),
        Arguments.of(
            "boundaries: both periods 30 and batch size 10000, disabled",
            with("allowed-read-days=30", "governance-days=30", "batch-size=10000")),
        Arguments.of(
            "boundaries: both periods 30 and batch size 10000, enabled",
            with("enabled=true", "allowed-read-days=30", "governance-days=30", "batch-size=10000")),
        Arguments.of(
            "smallest batch limits 1 and 1, disabled", with("batch-size=1", "max-batches=1")),
        Arguments.of(
            "smallest batch limits 1 and 1, enabled",
            with("enabled=true", both, long365, "batch-size=1", "max-batches=1")),
        Arguments.of(
            "long equal to short, 90 and 90",
            with("enabled=true", "allowed-read-days=90", "governance-days=90")),
        Arguments.of("short period exactly 30", with("allowed-read-days=30", long365)),
        Arguments.of("the default schedule written out", with("cron=0 15 * * * *")),
        Arguments.of("the never-firing schedule", with("cron=" + NEVER_FIRES)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("validSettings")
  @DisplayName("ID-AC-052, ID-AC-053, ID-AC-055: a valid setting starts the context")
  void aValidSettingStartsTheContext(String name, List<String> settings) {
    runner(settings)
        .run(context -> assertThat(context).as("start-up with %s", settings).hasNotFailed());
  }

  @Test
  @DisplayName("ID-AC-055: the boundary values bind as given: periods 30 and 30, batch size 10000")
  void theBoundaryValuesBindAsGiven() {
    runner(with("enabled=true", "allowed-read-days=30", "governance-days=30", "batch-size=10000"))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              AuditRetentionProperties settings = context.getBean(AuditRetentionProperties.class);
              assertThat(settings.allowedReadDays()).isEqualTo(30);
              assertThat(settings.governanceDays()).isEqualTo(30);
              assertThat(settings.batchSize()).isEqualTo(10000);
              assertThat(settings.maxBatches()).as("left at its default").isEqualTo(200);
            });
  }

  @Test
  @DisplayName("ID-AC-055: the smallest batch limits bind as given: batch size 1, max batches 1")
  void theSmallestBatchLimitsBindAsGiven() {
    runner(with("batch-size=1", "max-batches=1"))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              AuditRetentionProperties settings = context.getBean(AuditRetentionProperties.class);
              assertThat(settings.batchSize()).isEqualTo(1);
              assertThat(settings.maxBatches()).isEqualTo(1);
            });
  }
}

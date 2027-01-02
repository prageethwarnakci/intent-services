package com.intentplatform.intentdefinitionms.persistence;

import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.NEVER_FIRES;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.h2Url;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The whole application stops on an invalid retention setting and starts on a valid one (OpenSpec
 * change {@code id-ms-audit-retention}, task 3.1; capability {@code id-ms-audit-retention},
 * requirement "Retention settings are validated at start-up"; ID-AC-053 to ID-AC-055). {@code
 * AuditRetentionSettingsTest} shows the validation on the binding of the settings; this class shows
 * that the application registers that binding, so the validation is in force at start-up and not
 * only in a test context. Each case starts a whole application on a database of its own. The valid
 * case is the control: it shows the harness starts when nothing is wrong, so a failure of the
 * others is the setting's.
 */
class AuditRetentionApplicationStartupTest {

  private static List<String> properties(String... retentionSettings) {
    List<String> all = new ArrayList<>();
    all.add("spring.datasource.url=" + h2Url("idms-audit-retention-start-" + UUID.randomUUID()));
    all.add("spring.datasource.driver-class-name=org.h2.Driver");
    all.add("spring.datasource.username=sa");
    all.add("spring.datasource.password=");
    all.add("spring.flyway.locations=classpath:db/migration");
    all.add("intent.audit.retention.cron=" + NEVER_FIRES);
    for (String setting : retentionSettings) {
      all.add("intent.audit.retention." + setting);
    }
    return all;
  }

  private static ConfigurableApplicationContext start(List<String> properties) {
    return AuditRetentionTestSupport.start(properties.toArray(String[]::new));
  }

  @Test
  @DisplayName(
      "ID-AC-053, ID-AC-055: the application starts with the purge enabled, both periods set and the boundary batch limits")
  void theApplicationStartsWithValidSettings() {
    try (ConfigurableApplicationContext application =
        start(
            properties(
                "enabled=true",
                "allowed-read-days=30",
                "governance-days=30",
                "batch-size=1",
                "max-batches=1"))) {
      assertThat(application.isRunning()).isTrue();
    }
  }

  static Stream<Arguments> settingsThatMustStopTheApplication() {
    return Stream.of(
        Arguments.of("batch-size 0 with the purge disabled", List.of("batch-size=0")),
        Arguments.of("enabled without either period", List.of("enabled=true")),
        Arguments.of(
            "a short period of 29 days with the purge disabled", List.of("allowed-read-days=29")),
        Arguments.of(
            "a long period under the short one, enabled",
            List.of("enabled=true", "allowed-read-days=90", "governance-days=60")),
        Arguments.of("max-batches 0 with the purge disabled", List.of("max-batches=0")),
        Arguments.of("a cron expression of five fields", List.of("cron=0 15 * * *")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("settingsThatMustStopTheApplication")
  @DisplayName(
      "ID-AC-053, ID-AC-054: the application does not start on an invalid retention setting")
  void theApplicationDoesNotStartOnAnInvalidSetting(String name, List<String> settings) {
    List<String> all = properties(settings.toArray(String[]::new));
    // A setting given here replaces the default schedule of the helper when it names the cron.
    if (settings.stream().anyMatch(setting -> setting.startsWith("cron="))) {
      all.remove("intent.audit.retention.cron=" + NEVER_FIRES);
    }

    assertThatThrownBy(() -> start(all).close())
        .as("start-up with %s", settings)
        .isInstanceOf(RuntimeException.class);
  }
}

package com.intentplatform.intentdefinitionms.persistence;

import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.h2Url;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentdefinitionms.config.AuditRetentionProperties;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The schedule has six fields, seconds first, and nothing else is valid (OpenSpec change
 * feat-1775-audit-values-retention-alerts, group 2; ID-AC-054). A schedule macro has one field, so
 * it is refused at start-up, with the purge disabled or enabled.
 */
class AuditRetentionCronSettingTest {

  private static AuditRetentionProperties withCron(String cron) {
    return new AuditRetentionProperties(null, null, null, null, null, null, cron);
  }

  @ParameterizedTest(name = "{0} is refused")
  @ValueSource(
      strings = {
        "@yearly",
        "@annually",
        "@monthly",
        "@weekly",
        "@daily",
        "@midnight",
        "@hourly",
        "15 * * * *",
        "0 15 * * * * *",
        ""
      })
  @DisplayName("ID-AC-054: a macro, or an expression of any other number of fields, is not valid")
  void anExpressionThatIsNotSixFieldsIsRefused(String cron) {
    assertThatThrownBy(() -> withCron(cron))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("intent.audit.retention.cron");
  }

  @Test
  @DisplayName("ID-AC-054: the default and a six-field expression are valid")
  void sixFieldsAreValid() {
    assertThat(withCron(null).cron()).isEqualTo("0 15 * * * *");
    assertThat(withCron("0 0 3 * * *").cron()).isEqualTo("0 0 3 * * *");
  }

  private static final String CRON_MESSAGE =
      "intent.audit.retention.cron is not a valid cron expression of six fields";

  private static List<String> startUpProperties(String cron, boolean enabled) {
    List<String> properties = new ArrayList<>();
    properties.add(
        "spring.datasource.url=" + h2Url("idms-audit-retention-cron-" + UUID.randomUUID()));
    properties.add("spring.datasource.driver-class-name=org.h2.Driver");
    properties.add("spring.datasource.username=sa");
    properties.add("spring.datasource.password=");
    properties.add("spring.flyway.locations=classpath:db/migration");
    properties.add("intent.audit.retention.cron=" + cron);
    if (enabled) {
      properties.add("intent.audit.retention.enabled=true");
      properties.add("intent.audit.retention.allowed-read-days=90");
      properties.add("intent.audit.retention.governance-days=365");
    }
    return properties;
  }

  @ParameterizedTest(name = "@hourly with the purge enabled={0} stops start-up")
  @ValueSource(booleans = {false, true})
  @DisplayName("ID-AC-054: a schedule macro stops start-up, with the purge disabled and enabled")
  void aScheduleMacroStopsStartUp(boolean enabled) {
    List<String> properties = startUpProperties("@hourly", enabled);

    assertThatThrownBy(
            () -> {
              try (ConfigurableApplicationContext application =
                  AuditRetentionTestSupport.start(properties.toArray(String[]::new))) {
                assertThat(application.isRunning()).isTrue();
              }
            })
        .isInstanceOf(RuntimeException.class)
        .hasRootCauseInstanceOf(IllegalArgumentException.class)
        .hasStackTraceContaining(CRON_MESSAGE);
  }

  @ParameterizedTest(name = "a six-field schedule with the purge enabled={0} starts")
  @ValueSource(booleans = {false, true})
  @DisplayName("ID-AC-054: control, the same set-up with a six-field schedule starts")
  void aSixFieldScheduleStartsTheApplication(boolean enabled) {
    List<String> properties = startUpProperties("0 0 0 31 2 *", enabled);

    try (ConfigurableApplicationContext application =
        AuditRetentionTestSupport.start(properties.toArray(String[]::new))) {
      assertThat(application.isRunning()).isTrue();
    }
  }
}

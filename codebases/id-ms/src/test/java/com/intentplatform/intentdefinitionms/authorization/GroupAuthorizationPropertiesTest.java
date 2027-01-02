package com.intentplatform.intentdefinitionms.authorization;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * The setting of the group rules file (OpenSpec change {@code
 * id-ms-group-authorization-phase-1-file-and-chart}, tasks 2.3; spec "The rules file is read once
 * at start-up"): the property name, the environment variable the chart passes, and the default.
 */
class GroupAuthorizationPropertiesTest {

  private static final String PREFIX = "intent.authorization.group";

  private static GroupAuthorizationProperties bind(Map<String, Object> properties) {
    return new Binder(new MapConfigurationPropertySource(properties))
        .bindOrCreate(PREFIX, GroupAuthorizationProperties.class);
  }

  private static GroupAuthorizationProperties bindEnvironment(Map<String, Object> environment) {
    return new Binder(
            ConfigurationPropertySources.from(
                new SystemEnvironmentPropertySource("testEnvironment", environment)))
        .bindOrCreate(PREFIX, GroupAuthorizationProperties.class);
  }

  @Test
  @DisplayName("Properties: with nothing set the path is unset")
  void withNothingSetThePathIsUnset() {
    GroupAuthorizationProperties properties = bind(Map.of());

    assertThat(properties.rulesPath()).isNull();
  }

  @Test
  @DisplayName("Properties: the path binds from its property name")
  void thePathBindsFromItsPropertyName() {
    GroupAuthorizationProperties properties =
        bind(Map.of(PREFIX + ".rules-path", "/etc/intent/group-authorization/rules.yaml"));

    assertThat(properties.rulesPath()).isEqualTo("/etc/intent/group-authorization/rules.yaml");
  }

  @Test
  @DisplayName("Properties: the chart's environment variable reaches the path")
  void theChartsEnvironmentVariableReachesThePath() {
    GroupAuthorizationProperties properties =
        bindEnvironment(
            Map.of(
                "INTENT_AUTHORIZATION_GROUP_RULES_PATH",
                "/etc/intent/group-authorization/rules.yaml"));

    assertThat(properties.rulesPath()).isEqualTo("/etc/intent/group-authorization/rules.yaml");
  }
}

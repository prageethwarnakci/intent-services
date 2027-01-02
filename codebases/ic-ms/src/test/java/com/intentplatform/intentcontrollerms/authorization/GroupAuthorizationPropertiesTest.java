package com.intentplatform.intentcontrollerms.authorization;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * The one setting of the group rules file (OpenSpec change {@code ic-ms-group-authorization-build},
 * task 2.2; capability {@code ic-ms-group-rules-file}; IC MS specification 26.2 "Configuration"):
 * the property name {@code intent.authorization.group.rules-path} and the environment variable the
 * chart passes, {@code INTENT_AUTHORIZATION_GROUP_RULES_PATH}.
 *
 * <p>The Spring Boot reference states only the canonical no-underscore environment form (for this
 * property {@code INTENT_AUTHORIZATION_GROUP_RULESPATH}), so the binding of the chart's name is
 * proved here instead of assumed. IC MS has no peer-identity source, so the record holds the rules
 * path and nothing else.
 */
class GroupAuthorizationPropertiesTest {

  private static final String PREFIX = "intent.authorization.group";
  private static final String MOUNTED_FILE = "/etc/intent/group-authorization/rules.yaml";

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
  @DisplayName("Properties: with nothing set the rules path is unset")
  void withNothingSetThePathIsUnset() {
    assertThat(bind(Map.of()).rulesPath()).isNull();
    assertThat(new GroupAuthorizationProperties(null).rulesPath()).isNull();
  }

  @Test
  @DisplayName("Properties: the path binds from intent.authorization.group.rules-path")
  void thePathBindsFromItsPropertyName() {
    GroupAuthorizationProperties properties = bind(Map.of(PREFIX + ".rules-path", MOUNTED_FILE));

    assertThat(properties.rulesPath()).isEqualTo(MOUNTED_FILE);
  }

  @Test
  @DisplayName("Properties: the chart's INTENT_AUTHORIZATION_GROUP_RULES_PATH reaches the path")
  void theChartsEnvironmentVariableReachesThePath() {
    GroupAuthorizationProperties properties =
        bindEnvironment(Map.of("INTENT_AUTHORIZATION_GROUP_RULES_PATH", MOUNTED_FILE));

    assertThat(properties.rulesPath()).isEqualTo(MOUNTED_FILE);
  }

  @Test
  @DisplayName("Properties: a name that is not the chart's does not reach the path")
  void aNearMissEnvironmentNameDoesNotReachThePath() {
    for (String nearMiss :
        List.of(
            "INTENT_AUTHORIZATION_GROUP_RULE_PATH",
            "INTENT_AUTHORIZATION_RULES_PATH",
            "INTENT_GROUP_RULES_PATH",
            "AUTHORIZATION_GROUP_RULES_PATH")) {
      assertThat(bindEnvironment(Map.of(nearMiss, MOUNTED_FILE)).rulesPath()).as(nearMiss).isNull();
    }
  }

  @Test
  @DisplayName("Properties: IC MS has no peer identity source, the record holds the path alone")
  void theRecordHoldsTheRulesPathAndNothingElse() {
    List<String> components =
        Arrays.stream(GroupAuthorizationProperties.class.getRecordComponents())
            .map(RecordComponent::getName)
            .toList();

    assertThat(components).containsExactly("rulesPath");
  }
}

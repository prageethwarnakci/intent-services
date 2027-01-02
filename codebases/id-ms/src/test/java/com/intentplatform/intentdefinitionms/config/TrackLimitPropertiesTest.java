package com.intentplatform.intentdefinitionms.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * The DRAFT limit of a major track, {@code INTENT_TRACK_MAX_DRAFTS} (OpenSpec change {@code
 * feat-1770-id-ms-major-tracks}, task 2.3; ID MS specification section 3.19, Create; ID-AC-151).
 * The value is a whole number above 0, 20 when unset, and any other value stops start-up.
 */
class TrackLimitPropertiesTest {

  @TestConfiguration(proxyBeanMethods = false)
  @EnableConfigurationProperties(TrackLimitProperties.class)
  static class Wiring {}

  private static ApplicationContextRunner runner(String... settings) {
    return new ApplicationContextRunner()
        .withUserConfiguration(Wiring.class)
        .withPropertyValues(settings);
  }

  @Test
  @DisplayName("ID-AC-151: with no setting the limit is 20")
  void theDefaultIsTwenty() {
    runner()
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean(TrackLimitProperties.class).maxDrafts()).isEqualTo(20);
            });
  }

  @Test
  @DisplayName("ID-AC-151: a whole number above 0 is taken as it is, 1 included")
  void aPositiveWholeNumberIsTaken() {
    runner("intent.track.max-drafts=1")
        .run(
            context ->
                assertThat(context.getBean(TrackLimitProperties.class).maxDrafts()).isEqualTo(1));
    runner("intent.track.max-drafts=250")
        .run(
            context ->
                assertThat(context.getBean(TrackLimitProperties.class).maxDrafts()).isEqualTo(250));
  }

  @Test
  @DisplayName("ID-AC-151: the setting is read from INTENT_TRACK_MAX_DRAFTS")
  void theEnvironmentVariableBinds() {
    new ApplicationContextRunner()
        .withUserConfiguration(Wiring.class)
        .withInitializer(
            context ->
                context
                    .getEnvironment()
                    .getPropertySources()
                    .addFirst(
                        new SystemEnvironmentPropertySource(
                            "testEnvironment", Map.of("INTENT_TRACK_MAX_DRAFTS", "7"))))
        .run(
            context ->
                assertThat(context.getBean(TrackLimitProperties.class).maxDrafts()).isEqualTo(7));
  }

  @ParameterizedTest(name = "ID-AC-151: the value \"{0}\" stops start-up")
  @ValueSource(strings = {"0", "-1", "-20", "abc", "1.5", "2e1", "99999999999"})
  void aValueThatIsNotAWholeNumberAbove0StopsStartUp(String value) {
    runner("intent.track.max-drafts=" + value).run(context -> assertThat(context).hasFailed());
  }
}

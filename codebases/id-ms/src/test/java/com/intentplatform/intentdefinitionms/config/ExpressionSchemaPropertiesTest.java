package com.intentplatform.intentdefinitionms.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/** {@code intent.expression-schema.project-url}: default, trailing slashes, start-up refusal. */
class ExpressionSchemaPropertiesTest {

  private static final String NAME = "intent.expression-schema.project-url";

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner().withUserConfiguration(Settings.class);

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(ExpressionSchemaProperties.class)
  static class Settings {}

  @Test
  void anUnsetProjectUrlIsTheRealSchemasProject() {
    contextRunner.run(
        context ->
            assertThat(context.getBean(ExpressionSchemaProperties.class).projectUrl())
                .isEqualTo(ExpressionSchemaProperties.DEFAULT_PROJECT_URL));
  }

  @ParameterizedTest(name = "{0} is used without trailing slashes")
  @ValueSource(
      strings = {
        "https://schemas.example/group/schemas",
        "https://schemas.example/group/schemas/",
        "https://schemas.example/group/schemas///"
      })
  void trailingSlashesAreDropped(String projectUrl) {
    contextRunner
        .withPropertyValues(NAME + "=" + projectUrl)
        .run(
            context ->
                assertThat(context.getBean(ExpressionSchemaProperties.class).projectUrl())
                    .isEqualTo("https://schemas.example/group/schemas"));
  }

  @Test
  void anExplicitDefaultPortIsAccepted() {
    contextRunner
        .withPropertyValues(NAME + "=https://schemas.example:443/group/schemas")
        .run(context -> assertThat(context).hasNotFailed());
  }

  @ParameterizedTest(name = "start-up refuses \"{0}\"")
  @ValueSource(
      strings = {
        "",
        "   ",
        "/",
        "not a url",
        "schemas.example/group/schemas",
        "http://schemas.example/group/schemas",
        "https:///group/schemas",
        "https://schemas.example",
        "https://schemas.example/",
        "https://user@schemas.example/group/schemas",
        "https://schemas.example:8443/group/schemas",
        "https://schemas.example/group/schemas?ref=main",
        "https://schemas.example/group/schemas?",
        "https://schemas.example/group/schemas#top",
        "https://schemas.example/group/schemas#",
        "https://schemas.example/group/../schemas",
        "https://schemas.example/group/./schemas",
        "https://schemas.example/group/%73chemas"
      })
  void startUpRefusesAnUnusableProjectUrl(String projectUrl) {
    contextRunner
        .withPropertyValues(NAME + "=" + projectUrl)
        .run(context -> assertThat(context).hasFailed());
  }

  /** RFC 3986 pchar without percent-encoding, beyond letters and digits, and "/". */
  @Test
  void legalPunctuationInTheProjectPathIsAccepted() {
    String projectUrl = "https://schemas.example/Az09/-._~!$&'()*+,;=:@/a:b@c";

    contextRunner
        .withPropertyValues(NAME + "=" + projectUrl)
        .run(
            context ->
                assertThat(context.getBean(ExpressionSchemaProperties.class).projectUrl())
                    .isEqualTo(projectUrl));
  }

  /** Controls, space, the excluded ASCII punctuation, DEL and non-ASCII. */
  static IntStream illegalCodePoints() {
    return IntStream.concat(
        IntStream.rangeClosed(0x00, 0x20),
        IntStream.concat(
            "\"<>[]\\^`{|}".chars(),
            IntStream.of(0x7F, 0x80, 0x85, 0xA0, 0xE9, 0x2028, 0x4E2D, 0xFF41, 0x1F600)));
  }

  // Each character sits inside the value, so no trimming of the property can remove it.

  @ParameterizedTest(name = "start-up refuses code point {0} in the path, without echoing it")
  @MethodSource("illegalCodePoints")
  void startUpRefusesACharacterIllegalInAUriInThePath(int codePoint) {
    assertRefusedWithoutEcho(
        "https://schemas.example/marker-group/sch" + Character.toString(codePoint) + "emas");
  }

  @ParameterizedTest(name = "start-up refuses code point {0} in the host, without echoing it")
  @MethodSource("illegalCodePoints")
  void startUpRefusesACharacterIllegalInAUriInTheHost(int codePoint) {
    assertRefusedWithoutEcho(
        "https://sche" + Character.toString(codePoint) + "mas.example/marker-group/schemas");
  }

  private void assertRefusedWithoutEcho(String projectUrl) {
    contextRunner
        .withPropertyValues(NAME + "=" + projectUrl)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .hasStackTraceContaining(NAME)
                  .satisfies(
                      failure -> {
                        StringWriter trace = new StringWriter();
                        failure.printStackTrace(new PrintWriter(trace));
                        assertThat(trace.toString()).doesNotContain("marker-group");
                      });
            });
  }
}

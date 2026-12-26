package com.intentplatform.intentcontrollerms.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * The group IC MS asserts on the specification lookup (OpenSpec change {@code
 * ic-ms-group-authorization-build}, task 2.2; capability {@code ic-ms-group-rules-file},
 * requirement "The lookup group is configured and checked"; IC MS specification 26.2
 * "Configuration"): property {@code intent.id-ms.group-id}, environment variable {@code
 * INTENT_ID_MS_GROUP_ID}, default {@code platform-ic-ms}, and a value outside the header syntax (2
 * to 128 characters, {@code ^[a-z0-9][a-z0-9._-]{1,127}$}) stops start-up naming the property.
 *
 * <p>The value is read through the bound {@link IdMsClientProperties#groupId()}. Nothing here loads
 * {@code application.yml}: {@code src/test/resources/application.yml} shadows the main file
 * entirely on the test classpath, so a default that only the main file supplies would not reach
 * these tests, and the default {@code platform-ic-ms} has to come from the code itself.
 *
 * <p>The existing six-argument constructor stays, because {@code IdMsClientPropertiesTest} calls it
 * and must pass unmodified; {@code groupId} is the seventh component of the record.
 */
class IdMsClientGroupIdTest {

  private static final String PREFIX = "intent.id-ms";
  private static final String PROPERTY = "intent.id-ms.group-id";
  private static final String DEFAULT_GROUP_ID = "platform-ic-ms";
  private static final String SECRET = "a".repeat(32);

  /** The three settings an {@link IdMsClientProperties} cannot be built without. */
  private static Map<String, Object> requiredSettings() {
    Map<String, Object> settings = new LinkedHashMap<>();
    settings.put(PREFIX + ".service-jwt-secret", SECRET);
    settings.put(PREFIX + ".service-jwt-issuer", "issuer");
    settings.put(PREFIX + ".service-jwt-audience", "audience");
    return settings;
  }

  private static IdMsClientProperties bind(Map<String, Object> extra) {
    Map<String, Object> properties = requiredSettings();
    properties.putAll(extra);
    return new Binder(new MapConfigurationPropertySource(properties))
        .bindOrCreate(PREFIX, IdMsClientProperties.class);
  }

  private static IdMsClientProperties bindEnvironment(Map<String, Object> environment) {
    List<ConfigurationPropertySource> sources = new ArrayList<>();
    ConfigurationPropertySources.from(new SystemEnvironmentPropertySource("env", environment))
        .forEach(sources::add);
    sources.add(new MapConfigurationPropertySource(requiredSettings()));
    return new Binder(sources).bindOrCreate(PREFIX, IdMsClientProperties.class);
  }

  // ---- the default comes from the code ---------------------------------------------------------

  @Test
  @DisplayName("Group id: with no property set the bound value is platform-ic-ms")
  void withNoPropertySetTheBoundValueIsThePlatformGroup() {
    assertThat(bind(Map.of()).groupId()).isEqualTo(DEFAULT_GROUP_ID);
  }

  @Test
  @DisplayName("Group id: the six-argument constructor still exists and defaults the group")
  void theSixArgumentConstructorDefaultsTheGroup() {
    IdMsClientProperties properties =
        new IdMsClientProperties(null, Duration.ofMinutes(5), SECRET, "issuer", "audience", null);

    assertThat(properties.groupId()).isEqualTo(DEFAULT_GROUP_ID);
  }

  @Test
  @DisplayName("Group id: a null group id given to the seven-argument constructor is the default")
  void aNullGroupIdIsTheDefault() {
    IdMsClientProperties properties =
        new IdMsClientProperties(
            null, Duration.ofMinutes(5), SECRET, "issuer", "audience", null, null);

    assertThat(properties.groupId()).isEqualTo(DEFAULT_GROUP_ID);
  }

  @Test
  @DisplayName("Group id: the seven-argument constructor keeps the six earlier components")
  void theSevenArgumentConstructorKeepsTheEarlierComponents() {
    IdMsClientProperties properties =
        new IdMsClientProperties(
            "http://id-ms:8080",
            Duration.ofMinutes(2),
            SECRET,
            "issuer",
            "audience",
            "busops",
            "other-group");

    assertThat(properties.baseUrl()).isEqualTo("http://id-ms:8080");
    assertThat(properties.activeSpecificationCacheTtl()).isEqualTo(Duration.ofMinutes(2));
    assertThat(properties.serviceJwtSecret()).isEqualTo(SECRET);
    assertThat(properties.serviceJwtIssuer()).isEqualTo("issuer");
    assertThat(properties.serviceJwtAudience()).isEqualTo("audience");
    assertThat(properties.serviceJwtRole()).isEqualTo("busops");
    assertThat(properties.groupId()).isEqualTo("other-group");
  }

  // ---- a value in the header syntax binds ------------------------------------------------------

  @Test
  @DisplayName("Group id: the property intent.id-ms.group-id binds")
  void thePropertyBinds() {
    assertThat(bind(Map.of(PROPERTY, "campus-lookup")).groupId()).isEqualTo("campus-lookup");
  }

  @Test
  @DisplayName("Group id: the chart's INTENT_ID_MS_GROUP_ID binds to intent.id-ms.group-id")
  void theChartsEnvironmentVariableBinds() {
    assertThat(bindEnvironment(Map.of("INTENT_ID_MS_GROUP_ID", "platform-ic-ms")).groupId())
        .isEqualTo("platform-ic-ms");
    assertThat(bindEnvironment(Map.of("INTENT_ID_MS_GROUP_ID", "campus-lookup")).groupId())
        .isEqualTo("campus-lookup");
  }

  @Test
  @DisplayName("Group id: a near-miss environment name does not bind, so the default holds")
  void aNearMissEnvironmentNameDoesNotBind() {
    assertThat(bindEnvironment(Map.of("INTENT_IC_MS_GROUP_ID", "campus-lookup")).groupId())
        .as("INTENT_IC_MS_GROUP_ID")
        .isEqualTo(DEFAULT_GROUP_ID);
    assertThat(bindEnvironment(Map.of("INTENT_ID_MS_GROUP", "campus-lookup")).groupId())
        .as("INTENT_ID_MS_GROUP")
        .isEqualTo(DEFAULT_GROUP_ID);
  }

  static Stream<Arguments> validGroupIds() {
    return Stream.of(
        Arguments.of("the platform group", "platform-ic-ms"),
        Arguments.of("the shortest id, 2 characters", "ab"),
        Arguments.of("a digit first", "0a"),
        Arguments.of("every allowed punctuation mark", "a.b_c-d"),
        Arguments.of("the longest id, 128 characters", "a" + "b".repeat(127)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("validGroupIds")
  @DisplayName("Group id: a value in the header syntax is accepted, at its edges")
  void aValueInTheHeaderSyntaxIsAccepted(String name, String value) {
    assertThat(value.length()).isBetween(2, 128);

    assertThat(bind(Map.of(PROPERTY, value)).groupId()).isEqualTo(value);
    assertThatNoException()
        .isThrownBy(
            () ->
                new IdMsClientProperties(
                    null, Duration.ofMinutes(5), SECRET, "issuer", "audience", null, value));
  }

  // ---- a value outside the header syntax is refused, naming the property -----------------------

  static Stream<Arguments> malformedGroupIds() {
    return Stream.of(
        Arguments.of("the example of the specification", "Platform IC"),
        Arguments.of("a space inside", "platform ic"),
        Arguments.of("1 character", "a"),
        Arguments.of("129 characters", "a" + "b".repeat(128)),
        Arguments.of("a leading hyphen", "-platform"),
        Arguments.of("a leading dot", ".platform"),
        Arguments.of("a leading underscore", "_platform"),
        Arguments.of("a slash", "platform/ic"),
        Arguments.of("a colon", "platform:ic"),
        Arguments.of("a comma", "platform,ic"),
        Arguments.of("a non-ASCII letter", "platform-\u00F6"),
        Arguments.of("the Kelvin sign, which lower-casing would fold into k", "platform-\u212A"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("malformedGroupIds")
  @DisplayName(
      "Group id: a value outside the header syntax is refused naming intent.id-ms.group-id")
  void aValueOutsideTheHeaderSyntaxIsRefusedNamingTheProperty(String name, String value) {
    assertThatThrownBy(() -> bind(Map.of(PROPERTY, value))).hasStackTraceContaining(PROPERTY);
    assertThatThrownBy(() -> bindEnvironment(Map.of("INTENT_ID_MS_GROUP_ID", value)))
        .hasStackTraceContaining(PROPERTY);
    assertThatThrownBy(
            () ->
                new IdMsClientProperties(
                    null, Duration.ofMinutes(5), SECRET, "issuer", "audience", null, value))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(PROPERTY);
  }

  // ---- start-up --------------------------------------------------------------------------------

  @TestConfiguration(proxyBeanMethods = false)
  @EnableConfigurationProperties(IdMsClientProperties.class)
  static class ClientPropertiesOnly {}

  private static ApplicationContextRunner contextRunner(String... properties) {
    return new ApplicationContextRunner()
        .withUserConfiguration(ClientPropertiesOnly.class)
        .withPropertyValues(
            PREFIX + ".service-jwt-secret=" + SECRET,
            PREFIX + ".service-jwt-issuer=issuer",
            PREFIX + ".service-jwt-audience=audience")
        .withPropertyValues(properties);
  }

  @Test
  @DisplayName("Start-up: with no group id set the context starts and the group is platform-ic-ms")
  void startUpWithNoGroupIdUsesTheDefault() {
    contextRunner()
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean(IdMsClientProperties.class).groupId())
                  .isEqualTo(DEFAULT_GROUP_ID);
            });
  }

  @Test
  @DisplayName("Start-up: a group id in the header syntax starts the context")
  void startUpWithAValidGroupIdStarts() {
    contextRunner(PROPERTY + "=campus-lookup")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean(IdMsClientProperties.class).groupId())
                  .isEqualTo("campus-lookup");
            });
  }

  @ParameterizedTest(name = "[{0}]")
  @ValueSource(strings = {"Platform IC", "a", "-platform", "platform/ic"})
  @DisplayName("Start-up: a group id outside the header syntax stops start-up, naming the property")
  void startUpWithAMalformedGroupIdStops(String value) {
    contextRunner(PROPERTY + "=" + value)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure()).hasStackTraceContaining(PROPERTY);
            });
  }

  @Test
  @DisplayName("Start-up: a malformed INTENT_ID_MS_GROUP_ID stops start-up, naming the property")
  void startUpWithAMalformedEnvironmentVariableStops() {
    new ApplicationContextRunner()
        .withUserConfiguration(ClientPropertiesOnly.class)
        .withPropertyValues(
            PREFIX + ".service-jwt-secret=" + SECRET,
            PREFIX + ".service-jwt-issuer=issuer",
            PREFIX + ".service-jwt-audience=audience")
        .withInitializer(
            context ->
                context
                    .getEnvironment()
                    .getPropertySources()
                    .addFirst(
                        new SystemEnvironmentPropertySource(
                            "testEnvironment", Map.of("INTENT_ID_MS_GROUP_ID", "Platform IC"))))
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure()).hasStackTraceContaining(PROPERTY);
            });
  }
}

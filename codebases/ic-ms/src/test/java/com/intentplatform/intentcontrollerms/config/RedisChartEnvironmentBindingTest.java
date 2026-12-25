package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.FileSystemResource;

/**
 * RED for code-review finding CR-004 (OpenSpec change {@code cache-refresh-at-lifecycle}): the Helm
 * chart and the application must agree on the Redis environment variable names. The chart renders
 * {@code INTENT_REDIS_*}; the application binds {@code intent.external.redis.*}. Spring's relaxed
 * binding maps {@code INTENT_REDIS_CLUSTER_NODES} to {@code intent.redis.cluster-nodes}, not to
 * {@code intent.external.redis.cluster-nodes}, so a name only reaches the bound property when a
 * main-profile placeholder ({@code ${INTENT_REDIS_CLUSTER_NODES:}}) or a chart rename to {@code
 * INTENT_EXTERNAL_REDIS_*} joins them.
 *
 * <p>The test reads the names the chart actually renders and loads the real {@code
 * src/main/resources/application.yml} and {@code application-prod.yml} as the packaged service does
 * (prod over main), with the names supplied as operating-system environment variables. It accepts
 * either fix.
 */
class RedisChartEnvironmentBindingTest {

  private static final Path CHART_DEPLOYMENT = Path.of("helm/templates/deployment.yaml");
  private static final String MAIN_APPLICATION_YAML = "src/main/resources/application.yml";
  private static final String PROD_APPLICATION_YAML = "src/main/resources/application-prod.yml";
  private static final Pattern REDIS_ENV_NAME =
      Pattern.compile("^\\s*-\\s*name:\\s*(INTENT_\\w*REDIS_\\w+)\\s*$", Pattern.MULTILINE);

  /** Chart variable suffix (after {@code REDIS_}) -> supplied value -> bound setting. */
  private static final Map<String, String> VALUES =
      Map.of(
          "HOST", "cache.example.test",
          "PORT", "7001",
          "CLUSTER_NODES", "c:6379",
          "SSL_ENABLED", "true",
          "USERNAME", "ic-ms-cache",
          "PASSWORD", "chart-secret-value");

  private static final Map<String, Function<ExternalDependencyProperties.Redis, Object>> BOUND =
      Map.of(
          "HOST", ExternalDependencyProperties.Redis::host,
          "PORT", ExternalDependencyProperties.Redis::port,
          "CLUSTER_NODES", ExternalDependencyProperties.Redis::clusterNodes,
          "SSL_ENABLED", ExternalDependencyProperties.Redis::sslEnabled,
          "USERNAME", ExternalDependencyProperties.Redis::username,
          "PASSWORD", ExternalDependencyProperties.Redis::password);

  @Configuration
  @EnableConfigurationProperties({ExternalDependencyProperties.class, ReadCacheProperties.class})
  static class PropertiesConfiguration {}

  @Test
  @DisplayName("the chart renders Redis environment variables (guards the parsing)")
  void chartRendersRedisEnvironmentVariables() throws IOException {
    assertThat(chartRedisEnvironmentNames())
        .as("Redis environment variable names in the chart deployment template")
        .isNotEmpty()
        .allSatisfy(name -> assertThat(suffix(name)).isIn(VALUES.keySet()));
  }

  @Test
  @DisplayName("CR-004: every chart Redis variable reaches its bound intent.external.redis setting")
  void chartNamesReachTheBoundRedisProperties() throws IOException {
    Map<String, String> environmentVariables = chartEnvironment();

    ExternalDependencyProperties.Redis redis = boundRedis(environmentVariables);

    assertThat(redis.clusterNodes()).as("intent.external.redis.cluster-nodes").isEqualTo("c:6379");
    assertThat(redis.sslEnabled()).as("intent.external.redis.ssl-enabled").isTrue();
    assertThat(redis.username()).as("intent.external.redis.username").isEqualTo("ic-ms-cache");
    assertThat(redis.password())
        .as("intent.external.redis.password")
        .isEqualTo("chart-secret-value");
    assertThat(redis.host()).as("intent.external.redis.host").isEqualTo("cache.example.test");
    assertThat(redis.port()).as("intent.external.redis.port").isEqualTo(7001);
  }

  @Test
  @DisplayName("CR-004: no chart Redis variable is ignored by the application")
  void noChartRedisVariableIsIgnored() throws IOException {
    ExternalDependencyProperties.Redis baseline = boundRedis(Map.of());

    for (String name : chartRedisEnvironmentNames()) {
      ExternalDependencyProperties.Redis redis = boundRedis(Map.of(name, VALUES.get(suffix(name))));

      assertThat(BOUND.get(suffix(name)).apply(redis))
          .as("supplying %s alone must change the bound Redis setting", name)
          .isNotEqualTo(BOUND.get(suffix(name)).apply(baseline))
          .isEqualTo(expected(name));
    }
  }

  @Test
  @DisplayName("CR-004: the prod guard accepts the settings the chart's variables deliver")
  void prodGuardAcceptsTheChartDeliveredSettings() throws IOException {
    Map<String, String> environmentVariables = chartEnvironment();

    new ApplicationContextRunner()
        .withUserConfiguration(PropertiesConfiguration.class, ReadCacheConfiguration.class)
        .withInitializer(
            context -> {
              ConfigurableEnvironment environment = context.getEnvironment();
              environment.getPropertySources().remove("systemEnvironment");
              applyChartInputs(environment, environmentVariables);
            })
        .withPropertyValues("spring.profiles.active=prod")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean(ExternalDependencyProperties.class).redis().clusterNodes())
                  .as("intent.external.redis.cluster-nodes seen by the guard")
                  .isEqualTo("c:6379");
            });
  }

  private static Object expected(String name) {
    String value = VALUES.get(suffix(name));
    return switch (suffix(name)) {
      case "PORT" -> Integer.valueOf(value);
      case "SSL_ENABLED" -> Boolean.valueOf(value);
      default -> value;
    };
  }

  private static String suffix(String name) {
    return name.substring(name.indexOf("REDIS_") + "REDIS_".length());
  }

  private static Set<String> chartRedisEnvironmentNames() throws IOException {
    Matcher matcher = REDIS_ENV_NAME.matcher(Files.readString(CHART_DEPLOYMENT));
    Set<String> names = new LinkedHashSet<>();
    while (matcher.find()) {
      names.add(matcher.group(1));
    }
    return names;
  }

  private static Map<String, String> chartEnvironment() throws IOException {
    Map<String, String> environment = new LinkedHashMap<>();
    for (String name : chartRedisEnvironmentNames()) {
      environment.put(name, VALUES.get(suffix(name)));
    }
    return environment;
  }

  private static ExternalDependencyProperties.Redis boundRedis(Map<String, String> variables)
      throws IOException {
    ConfigurableEnvironment environment = new StandardEnvironment();
    environment.getPropertySources().remove("systemEnvironment");
    environment.setActiveProfiles("prod");
    applyChartInputs(environment, variables);
    return Binder.get(environment)
        .bind("intent.external", ExternalDependencyProperties.class)
        .get()
        .redis();
  }

  /** Operating-system variables first, then prod over main, as the packaged service resolves. */
  private static void applyChartInputs(
      ConfigurableEnvironment environment, Map<String, String> variables) {
    try {
      Map<String, Object> systemEnvironment = new LinkedHashMap<>(variables);
      environment
          .getPropertySources()
          .addFirst(new SystemEnvironmentPropertySource("systemEnvironment", systemEnvironment));
      addYaml(environment, PROD_APPLICATION_YAML);
      addYaml(environment, MAIN_APPLICATION_YAML);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void addYaml(ConfigurableEnvironment environment, String file) throws IOException {
    List<PropertySource<?>> sources =
        new YamlPropertySourceLoader().load(file, new FileSystemResource(file));
    sources.forEach(source -> environment.getPropertySources().addLast(source));
  }
}

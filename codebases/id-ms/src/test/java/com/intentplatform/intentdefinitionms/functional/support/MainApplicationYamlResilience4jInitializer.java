package com.intentplatform.intentdefinitionms.functional.support;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;

/**
 * Makes a {@code @SpringBootTest} context use the real {@code resilience4j.*} block from {@code
 * src/main/resources/application.yml}.
 *
 * <p>{@code src/test/resources/application.yml} shadows the main file on the test classpath
 * entirely (see its own header comment), so without this the functional-test contexts would never
 * see the governed circuit-breaker configuration and would silently fall back to Resilience4j's
 * library defaults. Only the {@code resilience4j.} keys are copied, and they are added with the
 * lowest precedence, so anything a test sets explicitly (for example a shortened open-state wait)
 * still wins and nothing else in the test configuration is disturbed. Placeholders such as {@code
 * ${NAME:default}} are left unresolved here and resolved by the environment as usual.
 */
public final class MainApplicationYamlResilience4jInitializer
    implements ApplicationContextInitializer<ConfigurableApplicationContext> {

  private static final String MAIN_APPLICATION_YAML = "src/main/resources/application.yml";
  private static final String PREFIX = "resilience4j.";

  @Override
  public void initialize(ConfigurableApplicationContext context) {
    Map<String, Object> resilience4jProperties = new LinkedHashMap<>();
    try {
      List<PropertySource<?>> sources =
          new YamlPropertySourceLoader()
              .load("mainApplicationYaml", new FileSystemResource(MAIN_APPLICATION_YAML));
      for (PropertySource<?> source : sources) {
        if (source instanceof EnumerablePropertySource<?> enumerable) {
          for (String name : enumerable.getPropertyNames()) {
            if (name.startsWith(PREFIX)) {
              resilience4jProperties.put(name, enumerable.getProperty(name));
            }
          }
        }
      }
    } catch (IOException exception) {
      throw new IllegalStateException("Could not read " + MAIN_APPLICATION_YAML, exception);
    }
    context
        .getEnvironment()
        .getPropertySources()
        .addLast(new MapPropertySource("mainApplicationYamlResilience4j", resilience4jProperties));
  }
}

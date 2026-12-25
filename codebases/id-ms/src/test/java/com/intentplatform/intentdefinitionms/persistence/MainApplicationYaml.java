package com.intentplatform.intentdefinitionms.persistence;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;

/**
 * A reader of the application's own {@code application.yml} in {@code src/main/resources}, never of
 * the test classpath: {@code src/test/resources/application.yml} shadows the main file there, so a
 * test that reads the classpath never sees what the deployed application uses. The path is relative
 * to the module directory, which is the working directory of the test run, as for {@link
 * MainFlywayLocations}.
 *
 * <p>The values are bound with Spring Boot's own binder to Spring Boot's own properties classes, so
 * a test that pins a setting also proves that the name of the setting is one Boot reads.
 * Placeholders of other keys are left as they are; only the subtree a test binds is read.
 */
final class MainApplicationYaml {

  static final Path FILE = Path.of("src/main/resources", "application.yml");

  private MainApplicationYaml() {}

  /** A binder over the main {@code application.yml} alone. */
  static Binder binder() {
    try {
      List<ConfigurationPropertySource> sources = new ArrayList<>();
      for (PropertySource<?> source :
          new YamlPropertySourceLoader().load("main", new FileSystemResource(FILE))) {
        ConfigurationPropertySources.from(source).forEach(sources::add);
      }
      return new Binder(sources);
    } catch (IOException exception) {
      throw new IllegalStateException("Could not read " + FILE, exception);
    }
  }
}

package com.intentplatform.intentdefinitionms.persistence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;

/**
 * Reads {@code spring.flyway.locations} from the application's own configuration files in {@code
 * src/main/resources}, never from the test classpath: {@code src/test/resources/application.yml}
 * shadows the main file there and sets no Flyway location, so a test that reads the classpath would
 * never see what the deployed application uses (OpenSpec change {@code id-ms-group-list-cost},
 * design D-H). The path is relative to the module directory, which is the working directory of the
 * test run, as it is for {@code MainApplicationYamlResilience4jInitializer}.
 */
final class MainFlywayLocations {

  static final String MAIN_RESOURCES = "src/main/resources";
  static final String PROPERTY = "spring.flyway.locations";

  private MainFlywayLocations() {}

  /**
   * The locations the main {@code application.yml} sets, in order, or an empty list when it sets
   * none. A comma-separated value and a YAML list give the same result.
   */
  static List<String> ofMainApplicationYaml() {
    return of(Path.of(MAIN_RESOURCES, "application.yml"));
  }

  /** The profile files in {@code src/main/resources} that set the location themselves. */
  static List<String> profileFilesThatSetTheLocation() throws IOException {
    List<String> files = new ArrayList<>();
    try (Stream<Path> children = Files.list(Path.of(MAIN_RESOURCES))) {
      for (Path file : children.sorted().toList()) {
        String name = file.getFileName().toString();
        if (name.startsWith("application-") && name.endsWith(".yml") && !of(file).isEmpty()) {
          files.add(name);
        }
      }
    }
    return files;
  }

  private static List<String> of(Path yaml) {
    TreeMap<Integer, String> indexed = new TreeMap<>();
    List<String> single = new ArrayList<>();
    try {
      List<PropertySource<?>> sources =
          new YamlPropertySourceLoader().load("main", new FileSystemResource(yaml));
      for (PropertySource<?> source : sources) {
        if (!(source instanceof EnumerablePropertySource<?> enumerable)) {
          continue;
        }
        for (String name : enumerable.getPropertyNames()) {
          if (name.equals(PROPERTY)) {
            Arrays.stream(String.valueOf(enumerable.getProperty(name)).split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .forEach(single::add);
          } else if (name.startsWith(PROPERTY + "[")) {
            int index = Integer.parseInt(name.substring(PROPERTY.length() + 1, name.indexOf(']')));
            indexed.put(index, String.valueOf(enumerable.getProperty(name)).trim());
          }
        }
      }
    } catch (IOException exception) {
      throw new IllegalStateException("Could not read " + yaml, exception);
    }
    List<String> locations = new ArrayList<>(single);
    locations.addAll(indexed.values());
    return locations;
  }
}

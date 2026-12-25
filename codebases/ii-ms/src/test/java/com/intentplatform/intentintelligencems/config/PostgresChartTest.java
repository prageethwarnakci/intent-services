package com.intentplatform.intentintelligencems.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * Renders the service chart with {@code helm}; a missing {@code helm} program fails the tests. The
 * tests skip where the chart folder is not published (the CI mirror) and fail where a source tree
 * has lost it.
 */
class PostgresChartTest {

  private static final Map<String, String> SECRET_KEYS =
      Map.of(
          "INTENT_DATASOURCE_URL", "datasource-url",
          "INTENT_DATASOURCE_USERNAME", "datasource-username",
          "INTENT_DATASOURCE_PASSWORD", "datasource-password");

  private record Rendering(int exitValue, String output) {}

  private static String helm(String... arguments) throws IOException, InterruptedException {
    Rendering rendering = run(arguments);
    assertThat(rendering.exitValue()).as(rendering.output()).isZero();
    return rendering.output();
  }

  private static Rendering run(String... arguments) throws IOException, InterruptedException {
    List<String> command = new ArrayList<>(List.of("helm"));
    command.addAll(List.of(arguments));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
    return new Rendering(process.exitValue(), output);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Map<String, Object>> environment(String... settings)
      throws IOException, InterruptedException {
    List<String> arguments = new ArrayList<>(List.of("template", "test", "helm"));
    arguments.addAll(List.of(settings));
    for (Object document : new Yaml().loadAll(helm(arguments.toArray(String[]::new)))) {
      Map<String, Object> resource = (Map<String, Object>) document;
      if (resource != null && "Deployment".equals(resource.get("kind"))) {
        Map<String, Object> spec = (Map<String, Object>) resource.get("spec");
        Map<String, Object> pod =
            (Map<String, Object>) ((Map<String, Object>) spec.get("template")).get("spec");
        Map<String, Object> container = ((List<Map<String, Object>>) pod.get("containers")).get(0);
        Map<String, Map<String, Object>> environment = new LinkedHashMap<>();
        for (Map<String, Object> entry : (List<Map<String, Object>>) container.get("env")) {
          assertThat(environment.put((String) entry.get("name"), entry))
              .as("no environment variable is rendered twice")
              .isNull();
        }
        return environment;
      }
    }
    throw new AssertionError("no Deployment rendered");
  }

  @BeforeEach
  void requireTheChartOrSkip() {
    ChartAvailability.requireChartOrSkip(Path.of("").toAbsolutePath());
  }

  @Test
  void theChartLints() throws Exception {
    helm("lint", "helm");
    helm("lint", "helm", "--set", "intent.external.postgres.enabled=true");
  }

  @Test
  void byDefaultNoDatasourceVariableIsRendered() throws Exception {
    assertThat(environment().keySet())
        .noneMatch(name -> name.startsWith("INTENT_DATASOURCE"))
        .doesNotContain("INTENT_EXTERNAL_POSTGRES_ENABLED");
  }

  @Test
  void withTheSwitchOnTheDatasourceComesOnlyFromTheSecret() throws Exception {
    Map<String, Map<String, Object>> environment =
        environment("--set", "intent.external.postgres.enabled=true");

    assertThat(environment).containsKey("INTENT_EXTERNAL_POSTGRES_ENABLED");
    assertThat(environment.get("INTENT_EXTERNAL_POSTGRES_ENABLED")).containsEntry("value", "true");
    assertThat(environment.keySet())
        .filteredOn(name -> name.startsWith("INTENT_DATASOURCE"))
        .containsExactlyInAnyOrderElementsOf(SECRET_KEYS.keySet());
    SECRET_KEYS.forEach(
        (name, key) ->
            assertThat(environment.get(name))
                .containsOnlyKeys("name", "valueFrom")
                .containsEntry(
                    "valueFrom",
                    Map.of(
                        "secretKeyRef",
                        Map.of("name", "intent-intelligence-ms-secrets", "key", key))));
  }

  @Test
  void theSwitchGivenAsTheStringFalseRendersNoDatasourceVariable() throws Exception {
    assertThat(environment("--set-string", "intent.external.postgres.enabled=false").keySet())
        .noneMatch(name -> name.startsWith("INTENT_DATASOURCE"))
        .doesNotContain("INTENT_EXTERNAL_POSTGRES_ENABLED");
  }

  @Test
  void withTheSwitchOnAnEmptySecretNameFailsTheRender() throws Exception {
    Rendering rendering =
        run(
            "template",
            "test",
            "helm",
            "--set",
            "intent.external.postgres.enabled=true",
            "--set",
            "secrets.name=");

    assertThat(rendering.exitValue()).as(rendering.output()).isNotZero();
    assertThat(rendering.output()).contains("secrets.name");
  }

  @Test
  void theSecretNameCanBeSet() throws Exception {
    Map<String, Map<String, Object>> environment =
        environment(
            "--set", "intent.external.postgres.enabled=true", "--set", "secrets.name=other");

    assertThat(environment).containsKey("INTENT_DATASOURCE_URL");
    assertThat(String.valueOf(environment.get("INTENT_DATASOURCE_URL"))).contains("name=other");
  }
}

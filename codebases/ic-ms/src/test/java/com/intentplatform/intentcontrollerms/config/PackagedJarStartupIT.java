package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Starts the repackaged Spring Boot jar in its own JVM (failsafe, after {@code package}) and
 * asserts the Spring context comes up.
 *
 * <p>A {@code @SpringBootTest} cannot catch a production bean whose auto-configuration lives in a
 * test-scoped dependency, or one whose auto-configuration module is entirely absent from the
 * runtime classpath: the test classpath differs from what the packaged jar ships, and unit/slice
 * tests mock the affected beans (for example {@code InternalEventOutboxRelayServiceTest} mocks
 * {@code KafkaTemplate}). Booting the jar is the only check that sees what the container sees.
 */
class PackagedJarStartupIT {

  private static final String JAR_PROPERTY = "packaged.jar";
  private static final String STARTED_MARKER = "Started IntentControllerApplication in";
  private static final String FAILED_MARKER = "APPLICATION FAILED TO START";

  // IntentProjectionEventListener's @KafkaListener group/topic (application.yml defaults:
  // intent.external.kafka.topic-prefix=t7.intent.management.events (IC-AC-020),
  // spring.kafka.consumer.group-id=
  // intent-controller-ms). This line is only printed once the KafkaListenerEndpointRegistry
  // actually creates and starts a listener container calling Consumer#subscribe -- that requires
  // @EnableKafka (spring-boot-kafka's KafkaAnnotationDrivenConfiguration). A hand-written
  // KafkaTemplate/ProducerFactory bean alone lets the context start without ever producing it.
  private static final String KAFKA_LISTENER_MARKER =
      "groupId=intent-controller-ms] Subscribed to topic(s): t7.intent.management.events";

  private static final long STARTUP_TIMEOUT_SECONDS = 60;
  private static final long KAFKA_LISTENER_TIMEOUT_SECONDS = 15;
  private static final long FAILURE_SETTLE_SECONDS = 5;
  static final int REPORT_LINES = 50;
  static final int REPORT_CHARS = 8_000;

  private static final Pattern TOMCAT_PORT_PATTERN =
      Pattern.compile("Tomcat started on port (\\d+)");

  // The prod profile refuses to start without INTENT_AUTHORIZATION_GROUP_RULES_PATH (a deployed pod
  // always has the group rules file mounted), so the prod boot below is given a readable file of
  // its own: mode off, so nothing about the boot changes beyond the guard being satisfied.
  private static final Path PROD_RULES_FILE = createProdRulesFile();

  private static Path createProdRulesFile() {
    try {
      Path file = Files.createTempFile("packaged-jar-it-group-rules-", ".yaml");
      file.toFile().deleteOnExit();
      return Files.writeString(file, "mode: \"off\"\nunconfiguredDefault: coarse-only\n");
    } catch (IOException e) {
      throw new IllegalStateException("cannot create the group rules file of the prod boot", e);
    }
  }

  // Dummy, obviously-fake values: this profile never talks to a real IdP, ID MS or Kafka broker in
  // this test -- INTENT_ID_MS_BASE_URL and INTENT_EXTERNAL_KAFKA_BOOTSTRAP_SERVERS point at an
  // unbound loopback port so an accidental real call fails fast instead of reaching a network.
  private static final Map<String, String> PROD_DUMMY_ENVIRONMENT =
      Map.ofEntries(
          Map.entry(
              "INTENT_DATASOURCE_URL",
              "jdbc:h2:mem:ic_ms_packaged_prod_it;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1"),
          Map.entry("INTENT_DATASOURCE_USERNAME", "sa"),
          Map.entry("INTENT_DATASOURCE_PASSWORD", ""),
          Map.entry("INTENT_DATASOURCE_DRIVER", "org.h2.Driver"),
          Map.entry(
              "INTENT_SECURITY_JWT_SECRET",
              "packaged-jar-it-dummy-jwt-secret-not-a-real-credential"),
          Map.entry("INTENT_SECURITY_JWT_ISSUER", "packaged-jar-it-dummy-issuer"),
          Map.entry("INTENT_SECURITY_JWT_AUDIENCE", "packaged-jar-it-dummy-audience"),
          Map.entry(
              "INTENT_ID_MS_SERVICE_JWT_SECRET",
              "packaged-jar-it-dummy-service-jwt-secret-not-a-real-credential"),
          Map.entry("INTENT_ID_MS_SERVICE_JWT_ISSUER", "packaged-jar-it-dummy-issuer"),
          Map.entry("INTENT_ID_MS_SERVICE_JWT_AUDIENCE", "packaged-jar-it-dummy-audience"),
          Map.entry("INTENT_ID_MS_BASE_URL", "http://127.0.0.1:1"),
          Map.entry("INTENT_EXTERNAL_KAFKA_BOOTSTRAP_SERVERS", "127.0.0.1:1"),
          // The prod guard requires a TLS cluster with a named user; Lettuce connects lazily, so
          // the unreachable loopback node does not block startup.
          Map.entry("INTENT_EXTERNAL_REDIS_CLUSTER_NODES", "127.0.0.1:1"),
          Map.entry("INTENT_EXTERNAL_REDIS_SSL_ENABLED", "true"),
          Map.entry("INTENT_EXTERNAL_REDIS_USERNAME", "packaged-jar-it-dummy-user"),
          Map.entry("INTENT_EXTERNAL_REDIS_PASSWORD", "packaged-jar-it-dummy-password"),
          Map.entry("INTENT_AUTHORIZATION_GROUP_RULES_PATH", PROD_RULES_FILE.toString()));

  @Test
  void packagedJarStartsWithItsRuntimeClasspath() throws Exception {
    Path jar = packagedJar();
    // The local profile runs on H2 with Kafka, Redis and Secrets Manager disabled, so no external
    // infrastructure is needed; port 0 avoids clashing with anything on the build host. No
    // INTENT_*/SPRING_* dummy values are needed here (local's own application-local.yml supplies
    // everything), but startJar still scrubs the other ambient noise-prone variable families (see
    // its javadoc) so this run doesn't silently depend on whatever the developer/CI shell exports.
    Process process =
        startJar(jar, List.of("--spring.profiles.active=local", "--server.port=0"), Map.of());
    OutputWatcher watcher = new OutputWatcher(process, "started", STARTED_MARKER);

    try {
      boolean contextStarted = awaitStarted(process, watcher);
      assertThat(contextStarted)
          .as(
              "Packaged jar %s did not start; output:%n%s",
              jar.getFileName(), report(watcher.snapshot()))
          .isTrue();
    } finally {
      stop(process);
    }
  }

  @Test
  void packagedJarStartsWithFullProductionBeanGraph() throws Exception {
    Path jar = packagedJar();
    // No ambient developer/CI environment variable leaks in: startJar clears the noise-prone
    // variable families before the dummy prod values below are applied. The explicit
    // --logging.level.org.apache.kafka=INFO argument additionally pins the logger this test
    // asserts on, on top of (not instead of) clearing ambient LOGGING_* -- belt and suspenders
    // against Codex CR-004, where an ambient LOGGING_LEVEL_ORG_APACHE_KAFKA=WARN silently
    // suppressed the INFO-level Kafka subscription log line even though the listener existed.
    Process process =
        startJar(
            jar,
            List.of(
                "--spring.profiles.active=prod",
                "--server.port=0",
                "--logging.level.org.apache.kafka=INFO"),
            PROD_DUMMY_ENVIRONMENT);
    OutputWatcher watcher =
        new OutputWatcher(
            process, "started", STARTED_MARKER, "kafkaListener", KAFKA_LISTENER_MARKER);

    try {
      boolean contextStarted = awaitStarted(process, watcher);
      assertThat(contextStarted)
          .as(
              "Packaged jar %s did not start under --spring.profiles.active=prod; output:%n%s",
              jar.getFileName(), report(watcher.snapshot()))
          .isTrue();

      boolean kafkaListenerStarted = watcher.await("kafkaListener", KAFKA_LISTENER_TIMEOUT_SECONDS);
      assertThat(kafkaListenerStarted)
          .as(
              "IntentProjectionEventListener's Kafka consumer never subscribed to its topic"
                  + " (expected a log line containing '%s'); a hand-written KafkaTemplate bean"
                  + " alone would let the context start without this, since @KafkaListener"
                  + " processing itself needs @EnableKafka; output:%n%s",
              KAFKA_LISTENER_MARKER, report(watcher.snapshot()))
          .isTrue();

      Optional<Integer> port = parseTomcatPort(watcher.snapshot());
      assertThat(port)
          .as("Tomcat 'started on port' log line present; output:%n%s", report(watcher.snapshot()))
          .isPresent();
      HttpResponse<String> readyResponse = getReady(port.orElseThrow());
      assertThat(readyResponse.statusCode())
          .as(
              "GET /ready on packaged jar port %d returned body: %s",
              port.orElseThrow(), readyResponse.body())
          .isEqualTo(200);
    } finally {
      stop(process);
    }
  }

  private static boolean awaitStarted(Process process, OutputWatcher watcher)
      throws InterruptedException {
    boolean contextStarted = watcher.await("started", STARTUP_TIMEOUT_SECONDS);
    if (!contextStarted) {
      watcher.settle(process, FAILURE_SETTLE_SECONDS);
    }
    return contextStarted;
  }

  private static Path packagedJar() {
    String location = System.getProperty(JAR_PROPERTY);
    assertThat(location)
        .as(
            "System property %s is set by maven-failsafe-plugin; run via ./mvnw verify",
            JAR_PROPERTY)
        .isNotBlank();
    Path jar = Paths.get(location);
    assertThat(Files.isRegularFile(jar)).as("Packaged jar %s exists", jar).isTrue();
    return jar;
  }

  // Ambient variable family prefixes cleared from the child before envOverrides is applied (Codex
  // CR-004): beyond the app's own INTENT_*/SPRING_* configuration, a developer or CI shell may
  // export LOGGING_*, MANAGEMENT_*, SERVER_* or KAFKA_* (for example
  // LOGGING_LEVEL_ORG_APACHE_KAFKA=WARN, which silently suppressed the INFO-level Kafka
  // subscription log line this test asserts on even though the listener existed) or OTEL_*, all of
  // which would otherwise make the child's behaviour depend on the machine running the test rather
  // than only on the values this class sets. PATH/JAVA_HOME/HOME/TMPDIR and locale variables are
  // deliberately left alone -- the child JVM needs them to start at all.
  private static final List<String> AMBIENT_PREFIXES_TO_CLEAR =
      List.of("INTENT_", "SPRING_", "LOGGING_", "MANAGEMENT_", "SERVER_", "KAFKA_", "OTEL_");

  // JAVA_TOOL_OPTIONS/JDK_JAVA_OPTIONS can inject a Java agent or a -D system property into any
  // JVM that honours them, which would change the child's behaviour in a way invisible to this
  // test's arguments; cleared for the same determinism reason as the prefixes above.
  private static final List<String> AMBIENT_EXACT_VARS_TO_CLEAR =
      List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS");

  private static Process startJar(Path jar, List<String> args, Map<String, String> envOverrides)
      throws IOException {
    List<String> command = new ArrayList<>();
    command.add(javaBinary());
    command.add("-jar");
    command.add(jar.toString());
    command.addAll(args);
    ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
    Map<String, String> environment = builder.environment();
    for (String prefix : AMBIENT_PREFIXES_TO_CLEAR) {
      environment.keySet().removeIf(key -> key.startsWith(prefix));
    }
    AMBIENT_EXACT_VARS_TO_CLEAR.forEach(environment::remove);
    environment.putAll(envOverrides);
    return builder.start();
  }

  private static String javaBinary() {
    return Paths.get(System.getProperty("java.home"), "bin", "java").toString();
  }

  private static Optional<Integer> parseTomcatPort(List<String> output) {
    for (String line : output) {
      Matcher matcher = TOMCAT_PORT_PATTERN.matcher(line);
      if (matcher.find()) {
        return Optional.of(Integer.parseInt(matcher.group(1)));
      }
    }
    return Optional.empty();
  }

  private static HttpResponse<String> getReady(int port) throws IOException, InterruptedException {
    HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ready"))
            .timeout(Duration.ofSeconds(5))
            .GET()
            .build();
    return client.send(request, HttpResponse.BodyHandlers.ofString());
  }

  /**
   * From the start-up failure header on, else the last lines, bounded to {@link #REPORT_CHARS}. The
   * console logs JSON, so {@code \n} escapes are expanded. Package-private so ReportTruncationTest
   * can exercise the cap directly.
   */
  static String report(List<String> lines) {
    int marker = -1;
    for (int i = 0; i < lines.size() && marker < 0; i++) {
      if (lines.get(i).contains(FAILED_MARKER)) {
        marker = i;
      }
    }
    boolean fromMarker = marker >= 0;
    int from = fromMarker ? marker : Math.max(0, lines.size() - REPORT_LINES);
    int to = Math.min(lines.size(), from + REPORT_LINES);
    String block =
        String.join(System.lineSeparator(), lines.subList(from, to))
            .replace("\\n", System.lineSeparator());
    if (block.length() > REPORT_CHARS) {
      int keep = REPORT_CHARS - "...".length();
      block =
          fromMarker
              ? block.substring(0, keep) + "..."
              : "..." + block.substring(block.length() - keep);
    }
    return block;
  }

  private static void stop(Process process) throws InterruptedException {
    process.destroy();
    if (!process.waitFor(15, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      process.waitFor(5, TimeUnit.SECONDS);
    }
  }

  /**
   * Reads a process's combined stdout/stderr on a daemon thread, tracking one or more named text
   * markers as they appear. Each marker's future completes {@code true} on match, or {@code false}
   * once {@link #FAILED_MARKER} appears or the stream ends -- so a caller can keep awaiting a later
   * marker (for example the Kafka listener line) that may print before or after an earlier one (the
   * start-up line), without racing the two.
   */
  private static final class OutputWatcher {
    private final List<String> output = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, CompletableFuture<Boolean>> markers = new LinkedHashMap<>();
    private final Thread reader;

    private OutputWatcher(Process process, String... nameThenMarkerText) {
      Map<String, String> markerText = new LinkedHashMap<>();
      for (int i = 0; i < nameThenMarkerText.length; i += 2) {
        markerText.put(nameThenMarkerText[i], nameThenMarkerText[i + 1]);
        markers.put(nameThenMarkerText[i], new CompletableFuture<>());
      }
      this.reader =
          new Thread(
              () -> {
                try (BufferedReader lines =
                    new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                  String line;
                  while ((line = lines.readLine()) != null) {
                    output.add(line);
                    if (line.contains(FAILED_MARKER)) {
                      markers.values().forEach(cf -> cf.complete(false));
                    } else {
                      for (Map.Entry<String, String> entry : markerText.entrySet()) {
                        if (line.contains(entry.getValue())) {
                          markers.get(entry.getKey()).complete(true);
                        }
                      }
                    }
                  }
                } catch (IOException e) {
                  output.add("(output stream closed: " + e.getMessage() + ")");
                } finally {
                  markers.values().forEach(cf -> cf.complete(false));
                }
              },
              "packaged-jar-output");
      reader.setDaemon(true);
      reader.start();
    }

    boolean await(String name, long timeoutSeconds) {
      try {
        return markers.get(name).get(timeoutSeconds, TimeUnit.SECONDS);
      } catch (TimeoutException e) {
        output.add("(no result for '" + name + "' within " + timeoutSeconds + "s)");
        return false;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      } catch (ExecutionException e) {
        return false;
      }
    }

    /**
     * Spring prints the failure's Description and Action after the header, so let the JVM exit and
     * the reader drain before reporting; otherwise the report can stop at the header.
     */
    void settle(Process process, long seconds) throws InterruptedException {
      if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
        stop(process);
      }
      reader.join(TimeUnit.SECONDS.toMillis(seconds));
    }

    List<String> snapshot() {
      synchronized (output) {
        return new ArrayList<>(output);
      }
    }
  }
}

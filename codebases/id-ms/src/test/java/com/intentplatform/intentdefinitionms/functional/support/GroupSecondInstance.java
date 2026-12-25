package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.IntentDefinitionApplication;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * A whole ID MS application started by a test, on a port of its own, with the rules file and any
 * extra property the test names, against the same in-memory database as the rest of the suite
 * (OpenSpec change {@code id-ms-group-authorization-phase-2-observe}, tasks 2.11 and 2.16). It is
 * how a test shows what a pod that starts after a rules file change, a rollback, or a mode change
 * does: the earlier instance is closed (or left running) and a new one is started on the same
 * database. Close it in a {@code finally} or with try-with-resources.
 */
public final class GroupSecondInstance implements AutoCloseable {

  private static final String RULES_PATH = "intent.authorization.group.rules-path";

  private final ConfigurableApplicationContext context;
  private final int port;
  private final HttpClient client = HttpClient.newHttpClient();

  private GroupSecondInstance(ConfigurableApplicationContext context, int port) {
    this.context = context;
    this.port = port;
  }

  /** Starts the application with the rules file at {@code rulesFile} and the extra properties. */
  public static GroupSecondInstance start(Path rulesFile, String... extraProperties) {
    int port = freePort();
    SpringApplication application = new SpringApplication(IntentDefinitionApplication.class);
    application.setBannerMode(Banner.Mode.OFF);
    List<String> args = new ArrayList<>();
    args.add("--server.port=" + port);
    args.add("--" + RULES_PATH + "=" + rulesFile);
    for (String property : extraProperties) {
      args.add("--" + property);
    }
    return new GroupSecondInstance(application.run(args.toArray(String[]::new)), port);
  }

  private static int freePort() {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public int port() {
    return port;
  }

  /** A bean of the running application, for a test that reads its state. */
  public <T> T bean(Class<T> type) {
    return context.getBean(type);
  }

  /** The reply of a request sent to this instance: the status, a header reader and the body. */
  public record Answer(int status, HttpResponse<String> response, String correlationId) {

    public String body() {
      return response.body();
    }

    public String header(String name) {
      return response.headers().firstValue(name).orElse(null);
    }
  }

  /** {@code GET path} with the bearer token and one {@code x-group-id}. */
  public Answer get(String path, String token, String group) {
    return send("GET", path, token, group, null, null);
  }

  /** A request with the given method, an optional {@code If-Match} and an optional JSON body. */
  public Answer send(
      String method, String path, String token, String group, String ifMatch, String body) {
    String correlationId = "gt-" + UUID.randomUUID();
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Authorization", "Bearer " + token)
            .header("x-group-id", group)
            .header("X-Correlation-Id", correlationId);
    if (ifMatch != null) {
      builder.header("If-Match", ifMatch);
    }
    if (body != null) {
      builder.header("Content-Type", "application/json");
    }
    builder.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
    try {
      HttpResponse<String> response =
          client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
      return new Answer(response.statusCode(), response, correlationId);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void close() {
    context.close();
  }
}

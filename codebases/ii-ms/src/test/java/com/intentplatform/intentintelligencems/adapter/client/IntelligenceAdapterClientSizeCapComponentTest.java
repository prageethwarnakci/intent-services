package com.intentplatform.intentintelligencems.adapter.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.exactly;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.intentplatform.intentintelligencems.adapter.client.AdapterClientFixtures.inputs;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.core.Options.ChunkedEncodingPolicy;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingRegistry;
import com.intentplatform.intentintelligencems.adapter.client.AdapterClientFixtures.Tokens;
import com.intentplatform.intentintelligencems.adapter.client.AdapterOutcome.FailedClosed;
import com.intentplatform.intentintelligencems.adapter.client.AdapterOutcome.Ok;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Arrays;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The response size cap through one resolve call against a real HTTP server, with the cap II MS has
 * when nothing is configured (II-AC-032, II-AC-056; contract section 8): a decoded body of exactly
 * the cap is read, one byte more fails closed, is not retried and is counted, with and without a
 * stated {@code Content-Length}.
 */
@Timeout(60)
class IntelligenceAdapterClientSizeCapComponentTest {

  private static final int CAP = 4_194_304;
  private static final String ADAPTER_ID = "hospital-adapter";
  private static final String OWNER = "tenant";
  private static final String REJECTED_COUNT = "ii_ms_kp_response_rejected_count";

  /** WireMock sends chunked by default, so this server states no length. */
  @RegisterExtension static WireMockExtension chunked = AdapterClientFixtures.server();

  /** This server states the Content-Length of every body. */
  @RegisterExtension
  static WireMockExtension sized =
      WireMockExtension.newInstance()
          .options(
              wireMockConfig()
                  .dynamicPort()
                  .gzipDisabled(true)
                  .useChunkedTransferEncoding(ChunkedEncodingPolicy.NEVER)
                  .extensions(new AdapterClientFixtures.EchoRequestId()))
          .build();

  @ParameterizedTest(name = "stated length {0}, gzip {1}")
  @CsvSource({"true, false", "false, false", "true, true", "false, true"})
  void decodedBodyOfExactlyTheCap_returnsOk(boolean statedLength, boolean gzip) {
    WireMockExtension server = statedLength ? sized : chunked;
    serve(server, CAP, gzip);
    SimpleMeterRegistry meters = new SimpleMeterRegistry();

    AdapterOutcome outcome = resolve(server, meters);

    assertStatedLength(server, statedLength);
    assertThat(outcome).isInstanceOf(Ok.class);
    assertThat(meters.find(REJECTED_COUNT).counter()).isNull();
  }

  @ParameterizedTest(name = "stated length {0}, gzip {1}")
  @CsvSource({"true, false", "false, false", "true, true", "false, true"})
  void decodedBodyOneByteOverTheCap_failsClosedOnceWithoutRetryAndIsCounted(
      boolean statedLength, boolean gzip) {
    WireMockExtension server = statedLength ? sized : chunked;
    serve(server, CAP + 1, gzip);
    SimpleMeterRegistry meters = new SimpleMeterRegistry();

    AdapterOutcome outcome = resolve(server, meters);

    assertThat(outcome)
        .isInstanceOfSatisfying(
            FailedClosed.class,
            failed -> {
              assertThat(failed.reasonCode()).isEqualTo("KNOWLEDGE_LOOKUP_ERROR");
              assertThat(failed.rule()).isEqualTo(AdapterResponseReader.RESP_SIZE_LIMIT);
            });
    server.verify(exactly(1), postRequestedFor(urlEqualTo(AdapterClientFixtures.KNOWLEDGE_PATH)));
    Counter rejected =
        meters
            .find(REJECTED_COUNT)
            .tags(
                "adapter", ADAPTER_ID,
                "owner", OWNER,
                "check", AdapterResponseReader.RESP_SIZE_LIMIT)
            .counter();
    assertThat(rejected).isNotNull();
    assertThat(rejected.count()).isEqualTo(1.0);
    assertStatedLength(server, statedLength);
  }

  // ---- helpers ----

  /** Resolves with the size seam II MS builds when the setting is not configured. */
  private static AdapterOutcome resolve(WireMockExtension server, SimpleMeterRegistry meters) {
    AdapterOutcome[] outcome = new AdapterOutcome[1];
    new ApplicationContextRunner()
        .withUserConfiguration(ResponseSizeCapConfiguration.class)
        .run(
            context -> {
              IntelligenceAdapterClient client =
                  new IntelligenceAdapterClient(
                      new AdapterBindingRegistry(
                          AdapterClientFixtures.properties(
                              ADAPTER_ID,
                              OWNER,
                              server.baseUrl() + AdapterClientFixtures.ENDPOINT_PATH,
                              Duration.ofSeconds(10))),
                      Tokens.available(),
                      new ResolveRequestBuilder(),
                      new AdapterResponseReader(
                          context.getBean(AdapterResponseReader.SizeSeam.class)),
                      new ResolveResponseValidator(),
                      meters);
              outcome[0] = client.resolve(AdapterClientFixtures.SPEC_KEY, inputs("req-kp-001"));
            });
    return outcome[0];
  }

  /**
   * Serves the hospital response, padded with trailing white space so that the body II MS decodes
   * is exactly {@code decodedSize} bytes. The stub echoes the client's requestId, a UUID, in place
   * of the example's, so the padding allows for the difference in length.
   */
  private static void serve(WireMockExtension server, int decodedSize, boolean gzip) {
    byte[] example = hospitalResponse();
    int echoGrowth = UUID.randomUUID().toString().length() - "req-kp-001".length();
    byte[] body = Arrays.copyOf(example, decodedSize - echoGrowth);
    Arrays.fill(body, example.length, body.length, (byte) ' ');

    ResponseDefinitionBuilder response =
        aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/json")
            .withBody(gzip ? gzip(body) : body)
            .withTransformers(AdapterClientFixtures.ECHO_REQUEST_ID);
    if (gzip) {
      response = response.withHeader("Content-Encoding", "gzip");
    }
    AdapterClientFixtures.serveInOrder(server, response);
  }

  /** Guards the premise of each case: the server does, or does not, state the body's length. */
  private static void assertStatedLength(WireMockExtension server, boolean expected) {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(server.baseUrl() + AdapterClientFixtures.KNOWLEDGE_PATH))
            .POST(BodyPublishers.ofString("{}"))
            .build();
    try (HttpClient http = HttpClient.newHttpClient()) {
      HttpResponse<InputStream> response = http.send(request, BodyHandlers.ofInputStream());
      try (InputStream body = response.body()) {
        body.transferTo(java.io.OutputStream.nullOutputStream());
      }
      assertThat(response.headers().firstValue("Content-Length").isPresent())
          .as("Content-Length stated")
          .isEqualTo(expected);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static byte[] hospitalResponse() {
    try {
      byte[] example =
          Files.readAllBytes(ContractFiles.VALID.resolve("resolve-response-hospital.json"));
      assertThat(new String(example, StandardCharsets.UTF_8)).contains("\"req-kp-001\"");
      return example;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static byte[] gzip(byte[] plain) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream compressed = new GZIPOutputStream(out)) {
      compressed.write(plain);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }
}

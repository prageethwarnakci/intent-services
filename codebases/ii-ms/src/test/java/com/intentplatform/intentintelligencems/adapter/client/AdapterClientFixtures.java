package com.intentplatform.intentintelligencems.adapter.client;

import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.client.ScenarioMappingBuilder;
import com.github.tomakehurst.wiremock.extension.ResponseTransformerV2;
import com.github.tomakehurst.wiremock.http.Response;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingProperties;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingProperties.DomainCapability;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingProperties.IntelligenceAdapter;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingProperties.Timeouts;
import com.intentplatform.intentintelligencems.adapter.client.ResolveRequestBuilder.Freshness;
import com.intentplatform.intentintelligencems.adapter.client.ResolveRequestBuilder.Inputs;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * What the client's component tests share: the contract's hospital request, one binding for it, the
 * inputs that rebuild that request, a fake token port and the one-response-per-attempt stubbing of
 * a WireMock server.
 */
final class AdapterClientFixtures {

  /** The name of the stub transformer that makes a canned answer echo the request's id. */
  static final String ECHO_REQUEST_ID = "echo-request-id";

  static final String ENDPOINT_PATH = "/intelligence-adapter/v1";
  static final String KNOWLEDGE_PATH = ENDPOINT_PATH + "/knowledge";

  static final JsonNode REQUEST_EXAMPLE =
      ContractFiles.read(ContractFiles.VALID.resolve("resolve-request-hospital.json"));
  static final String SPEC_KEY = REQUEST_EXAMPLE.get("specKey").asString();

  private static final String SCENARIO = "attempts";

  private AdapterClientFixtures() {}

  /** One domain capability for the hospital spec key, bound to the adapter at the endpoint. */
  static AdapterBindingProperties properties(
      String adapterId, String owner, String endpoint, Duration requestTimeout) {
    return propertiesWith(
        adapterId, owner, endpoint, new Timeouts(Duration.ofSeconds(2), requestTimeout));
  }

  /** The same capability with no timeouts configured: the 2 s connect and 10 s request defaults. */
  static AdapterBindingProperties propertiesWithDefaultTimeouts(
      String adapterId, String owner, String endpoint) {
    return propertiesWith(adapterId, owner, endpoint, null);
  }

  private static AdapterBindingProperties propertiesWith(
      String adapterId, String owner, String endpoint, Timeouts timeouts) {
    return new AdapterBindingProperties(
        List.of(
            new DomainCapability(
                SPEC_KEY,
                1,
                new IntelligenceAdapter(
                    adapterId,
                    owner,
                    "option-a",
                    endpoint,
                    "1",
                    timeouts,
                    REQUEST_EXAMPLE.at("/limits/maxCandidates").intValue(),
                    strings(REQUEST_EXAMPLE.get("knowledgeRequired")),
                    false))));
  }

  /**
   * The inputs of the contract's hospital request; a null requestId asks the client to create one.
   */
  static Inputs inputs(String requestId) {
    JsonNode r = REQUEST_EXAMPLE;
    Map<String, Integer> ages = new LinkedHashMap<>();
    r.at("/freshness/maxAgeSeconds")
        .properties()
        .forEach(entry -> ages.put(entry.getKey(), entry.getValue().intValue()));
    return new Inputs(
        requestId,
        r.get("correlationId").asString(),
        r.get("specKey").asString(),
        r.at("/intentSpecification/id").asString(),
        r.at("/intentSpecification/version").asString(),
        r.get("intentId").asString(),
        r.get("intentVersion").asString(),
        r.get("purpose").asString(),
        strings(r.get("knowledgeRequired")),
        new Freshness(r.at("/freshness/mode").asString(), ages),
        r.get("scope"),
        r.get("context"));
  }

  /**
   * The adapter stub of the client tests. The client creates a new requestId per resolve (plan B9),
   * so a canned body cannot carry the id the client sent; a real adapter echoes it (contract
   * section 5), and this stub does too, see {@link EchoRequestId}.
   */
  static WireMockExtension server() {
    return WireMockExtension.newInstance()
        .options(wireMockConfig().dynamicPort().gzipDisabled(true).extensions(new EchoRequestId()))
        .build();
  }

  /**
   * Waits until the stub has seen {@code count} requests or {@code maxMillis} has passed, so that a
   * test can act while an attempt is in flight.
   */
  static void awaitRequests(WireMockExtension server, int count, long maxMillis)
      throws InterruptedException {
    long until = System.nanoTime() + maxMillis * 1_000_000;
    while (server.getAllServeEvents().size() < count && System.nanoTime() < until) {
      Thread.sleep(10);
    }
  }

  /**
   * Serves the responses in order, one per attempt; the last one repeats for any further attempt.
   */
  static void serveInOrder(WireMockExtension server, ResponseDefinitionBuilder... responses) {
    for (int i = 0; i < responses.length; i++) {
      ScenarioMappingBuilder stub =
          post(urlEqualTo(KNOWLEDGE_PATH))
              .inScenario(SCENARIO)
              .whenScenarioStateIs(i == 0 ? Scenario.STARTED : "attempt-" + (i + 1))
              .willReturn(responses[i]);
      if (i < responses.length - 1) {
        stub = stub.willSetStateTo("attempt-" + (i + 2));
      }
      server.stubFor(stub);
    }
  }

  static List<String> strings(JsonNode array) {
    List<String> out = new ArrayList<>();
    array.forEach(item -> out.add(item.asString()));
    return out;
  }

  /** The token port: a token per audience, or none; every ask is recorded with its time. */
  static final class Tokens implements ServiceTokenProvider {
    final List<String> audiences = new CopyOnWriteArrayList<>();
    final List<Long> askedAtNanos = new CopyOnWriteArrayList<>();
    private final Function<String, Optional<String>> source;

    private Tokens(Function<String, Optional<String>> source) {
      this.source = source;
    }

    static Tokens available() {
      return new Tokens(audience -> Optional.of("token-for-" + audience));
    }

    static Tokens unavailable() {
      return new Tokens(audience -> Optional.empty());
    }

    /** Always answers this very string, whatever it holds. */
    static Tokens returning(String token) {
      return new Tokens(audience -> Optional.of(token));
    }

    /** Throws this error on every ask, as a token source that fails in an unforeseen way. */
    static Tokens failing(RuntimeException error) {
      return new Tokens(
          audience -> {
            throw error;
          });
    }

    /**
     * Answers the available token only after {@code howLong}; an interrupt ends the wait at once
     * and answers none, with the interrupt flag restored.
     */
    static Tokens blocking(Duration howLong) {
      return new Tokens(
          audience -> {
            try {
              Thread.sleep(howLong);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              return Optional.empty();
            }
            return Optional.of("token-for-" + audience);
          });
    }

    @Override
    public Optional<String> tokenFor(String audience) {
      audiences.add(audience);
      askedAtNanos.add(System.nanoTime());
      return source.apply(audience);
    }

    /** Milliseconds between ask {@code index} and the next one. */
    long gapMillis(int index) {
      return (askedAtNanos.get(index + 1) - askedAtNanos.get(index)) / 1_000_000;
    }
  }

  /**
   * Captures what the client's logger, and any logger at info or above, writes while it is open:
   * formatted messages and the class, message and stack of every throwable.
   */
  static final class LogCapture implements AutoCloseable {
    private final Logger clientLogger =
        (Logger) LoggerFactory.getLogger(IntelligenceAdapterClient.class);
    private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    private final Level clientLevel = clientLogger.getLevel();
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    LogCapture() {
      appender.start();
      clientLogger.setLevel(Level.ALL);
      root.addAppender(appender);
    }

    /** Everything captured so far, as one string. */
    String text() {
      StringBuilder out = new StringBuilder();
      for (ILoggingEvent event : List.copyOf(appender.list)) {
        out.append(event.getFormattedMessage()).append('\n');
        if (event.getThrowableProxy() != null) {
          out.append(ThrowableProxyUtil.asString(event.getThrowableProxy())).append('\n');
        }
      }
      return out.toString();
    }

    @Override
    public void close() {
      root.detachAppender(appender);
      clientLogger.setLevel(clientLevel);
      appender.stop();
    }
  }

  /**
   * Rewrites the contract example's requestId {@code req-kp-001} in a response body, plain or gzip,
   * to the requestId of the request being answered, as an adapter that echoes it would. Any other
   * id stays, so the example whose echo differs still differs. Used only on stubs that answer at
   * once: a stub with a delay or a dribble is cut at the deadline and is left as it is, because the
   * transformer interferes with those timings.
   */
  static final class EchoRequestId implements ResponseTransformerV2 {
    private static final Pattern CANNED = Pattern.compile("(\"requestId\"\\s*:\\s*\")req-kp-001\"");

    @Override
    public String getName() {
      return ECHO_REQUEST_ID;
    }

    /**
     * Opt-in per stub ({@code withTransformers(ECHO_REQUEST_ID)}): a delayed or dribbled stub must
     * stay untouched.
     */
    @Override
    public boolean applyGlobally() {
      return false;
    }

    @Override
    public Response transform(Response response, ServeEvent serveEvent) {
      String sent = sentRequestId(serveEvent);
      if (sent == null || response.getBody() == null) {
        return response;
      }
      boolean gzip =
          response.getHeaders().getHeader("Content-Encoding").isPresent()
              && response.getHeaders().getHeader("Content-Encoding").containsValue("gzip");
      byte[] plain = gzip ? gunzip(response.getBody()) : response.getBody();
      Matcher canned = CANNED.matcher(new String(plain, StandardCharsets.UTF_8));
      if (!canned.find()) {
        return response;
      }
      byte[] echoed =
          canned
              .replaceFirst("$1" + Matcher.quoteReplacement(sent) + "\"")
              .getBytes(StandardCharsets.UTF_8);
      return Response.Builder.like(response).but().body(gzip ? gzip(echoed) : echoed).build();
    }

    private static String sentRequestId(ServeEvent serveEvent) {
      try {
        JsonNode id =
            ContractFiles.MAPPER.readTree(serveEvent.getRequest().getBody()).path("requestId");
        return id.isString() ? id.stringValue() : null;
      } catch (RuntimeException notJson) {
        return null;
      }
    }

    private static byte[] gunzip(byte[] compressed) {
      try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
        return in.readAllBytes();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    private static byte[] gzip(byte[] plain) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
        gz.write(plain);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      return out.toByteArray();
    }
  }
}

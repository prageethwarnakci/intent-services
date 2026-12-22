package com.intentplatform.intentintelligencems.adapter.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.exactly;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.intentplatform.intentintelligencems.adapter.client.AdapterClientFixtures.inputs;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingProperties;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingRegistry;
import com.intentplatform.intentintelligencems.adapter.client.AdapterClientFixtures.LogCapture;
import com.intentplatform.intentintelligencems.adapter.client.AdapterClientFixtures.Tokens;
import com.intentplatform.intentintelligencems.adapter.client.AdapterOutcome.FailedClosed;
import com.intentplatform.intentintelligencems.adapter.client.AdapterOutcome.Ok;
import com.intentplatform.intentintelligencems.adapter.client.AdapterOutcome.Unavailable;
import com.intentplatform.intentintelligencems.adapter.client.AdapterResponseReader.SizeSeam;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * One resolve call against a real HTTP server (WireMock), with the real registry, request builder,
 * response reader and validator and a fake token port: the retry rules of II-AC-028 and II-AC-029,
 * the per-attempt deadline of plan B12 and II-AC-079 (design S1) and the no-retry cases.
 *
 * <p>Timing: the waits are measured between the times the stub logged the requests, with a lower
 * bound at the configured wait and a generous upper bound. The whole class runs in about 75 s: the
 * real 10 s test and the repeated race test are the slow ones.
 */
@Timeout(30)
class IntelligenceAdapterClientComponentTest {

  private static final String ENDPOINT_PATH = AdapterClientFixtures.ENDPOINT_PATH;
  private static final String KNOWLEDGE_PATH = AdapterClientFixtures.KNOWLEDGE_PATH;
  private static final String ADAPTER_ID = "hospital-adapter";
  private static final String AUDIENCE = "adapter." + ADAPTER_ID;
  private static final String REQUEST_ID = "req-kp-001";
  private static final String LOOKUP_ERROR = "KNOWLEDGE_LOOKUP_ERROR";
  private static final String STATUS_COUNT = "ii_ms_kp_status_count";
  private static final String REJECTED_COUNT = "ii_ms_kp_response_rejected_count";

  /**
   * The request timeout used where a test needs the deadline to fall quickly (up to 10 s is ok).
   */
  private static final Duration SHORT_DEADLINE = Duration.ofSeconds(1);

  private static final int RACE_ROUNDS = 30;
  private static final int TRICKLE_CHUNKS = 25;
  private static final int TRICKLE_TOTAL_MILLIS = 6_000;

  private static final JsonNode REQUEST_EXAMPLE = AdapterClientFixtures.REQUEST_EXAMPLE;
  private static final JsonNode RESPONSE_EXAMPLE = example("resolve-response-hospital.json");
  private static final byte[] RESPONSE_BYTES = bytes("resolve-response-hospital.json");
  private static final String SPEC_KEY = AdapterClientFixtures.SPEC_KEY;

  @RegisterExtension static WireMockExtension adapter = AdapterClientFixtures.server();

  // ---- the plain call ----

  @Test
  void happyPath_postsToKnowledgeWithServiceTokenAndGzipAccept_returnsOk() {
    serveInOrder(okResponse());
    Tokens tokens = Tokens.available();

    AdapterOutcome outcome =
        client(tokens, Duration.ofSeconds(10)).resolve(SPEC_KEY, inputs(REQUEST_ID));

    JsonNode sent = sentBody(attempts().get(0));
    // The client creates its own requestId per resolve and ignores the caller's (plan B9).
    assertThat(sent.get("requestId").asString()).isNotBlank().isNotEqualTo(REQUEST_ID);
    // The answer carries the id that was sent; every other member must match the example exactly.
    assertThat(outcome)
        .isInstanceOfSatisfying(
            Ok.class,
            ok ->
                assertThat(ok.response())
                    .isEqualTo(withRequestId(RESPONSE_EXAMPLE, sent.get("requestId").asString())));
    assertThat(tokens.audiences).containsExactly(AUDIENCE);
    adapter.verify(
        exactly(1),
        postRequestedFor(urlEqualTo(KNOWLEDGE_PATH))
            .withHeader("Authorization", equalTo("Bearer token-for-" + AUDIENCE))
            .withHeader("Accept-Encoding", containing("gzip"))
            .withHeader("Content-Type", containing("application/json")));
    assertThat(sent.has("operation")).isFalse();
  }

  @Test
  void gzipBody_decodedByTheClient_returnsOk() {
    serveInOrder(
        aResponse()
            .withStatus(200)
            .withHeader("Content-Type", "application/json")
            .withHeader("Content-Encoding", "gzip")
            .withBody(gzip(RESPONSE_BYTES))
            .withTransformers(AdapterClientFixtures.ECHO_REQUEST_ID));

    AdapterOutcome outcome =
        client(Tokens.available(), Duration.ofSeconds(10)).resolve(SPEC_KEY, inputs(REQUEST_ID));

    String sentId = requestIdOf(attempts().get(0));
    assertThat(sentId).isNotBlank().isNotEqualTo(REQUEST_ID);
    assertThat(outcome)
        .isInstanceOfSatisfying(
            Ok.class,
            ok -> assertThat(ok.response()).isEqualTo(withRequestId(RESPONSE_EXAMPLE, sentId)));
    adapter.verify(exactly(1), postRequestedFor(urlEqualTo(KNOWLEDGE_PATH)));
  }

  // ---- retried: 429, 5xx, connection failure, timeout, unavailable [II-AC-028, II-AC-029] ----

  @Test
  void status429ThenOk_secondAttemptSucceeds_sameRequestIdAndBody() {
    serveInOrder(aResponse().withStatus(429), okResponse());

    AdapterOutcome outcome =
        client(Tokens.available(), Duration.ofSeconds(10)).resolve(SPEC_KEY, inputs(REQUEST_ID));

    assertThat(outcome).isInstanceOf(Ok.class);
    List<LoggedRequest> attempts = attempts();
    assertThat(attempts).hasSize(2);
    assertThat(sentBody(attempts.get(1))).isEqualTo(sentBody(attempts.get(0)));
    assertThat(sentBody(attempts.get(0)).get("requestId").asString())
        .isNotBlank()
        .isNotEqualTo(REQUEST_ID);
    assertThat(gapMillis(attempts, 0)).as("wait before attempt 2").isBetween(450L, 1_000L);
  }

  @Test
  void status503Twice_thenOk_waits500msThen1s_retryAfterHeaderDoesNotLengthenTheWait() {
    ResponseDefinitionBuilder busy = aResponse().withStatus(503).withHeader("Retry-After", "30");
    serveInOrder(busy, busy, okResponse());

    AdapterOutcome outcome =
        client(Tokens.available(), Duration.ofSeconds(10)).resolve(SPEC_KEY, inputs(REQUEST_ID));

    assertThat(outcome).isInstanceOf(Ok.class);
    List<LoggedRequest> attempts = attempts();
    assertThat(attempts).hasSize(3);
    assertThat(gapMillis(attempts, 0)).as("wait before attempt 2").isBetween(450L, 1_000L);
    assertThat(gapMillis(attempts, 1)).as("wait before attempt 3").isBetween(950L, 1_500L);
    assertThat(sentBody(attempts.get(1))).isEqualTo(sentBody(attempts.get(0)));
    assertThat(sentBody(attempts.get(2))).isEqualTo(sentBody(attempts.get(0)));
  }

  @Test
  void connectionResetThenOk_retried() {
    serveInOrder(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER), okResponse());

    AdapterOutcome outcome =
        client(Tokens.available(), Duration.ofSeconds(10)).resolve(SPEC_KEY, inputs(REQUEST_ID));

    assertThat(outcome).isInstanceOf(Ok.class);
    List<LoggedRequest> attempts = attempts();
    assertThat(attempts).hasSize(2);
    assertThat(sentBody(attempts.get(1))).isEqualTo(sentBody(attempts.get(0)));
    assertThat(gapMillis(attempts, 0)).as("wait before attempt 2").isBetween(450L, 1_000L);
  }

  @Test
  void noAnswerWithinTheRequestTimeout_cutAtTheDeadline_countedAsTimeoutAndRetried() {
    // The first answer would come after 3 s; the binding's request timeout is 1 s (allowed: up to
    // 10 s).
    serveInOrder(slowOk().withFixedDelay(3_000), okResponse());

    AdapterOutcome outcome =
        client(Tokens.available(), SHORT_DEADLINE).resolve(SPEC_KEY, inputs(REQUEST_ID));

    assertThat(outcome).isInstanceOf(Ok.class);
    List<LoggedRequest> attempts = attempts();
    assertThat(attempts).hasSize(2);
    // Attempt 1 ends at its 1 s deadline, then the 0.5 s wait: the deadline, not the 3 s delay.
    assertThat(gapMillis(attempts, 0)).as("deadline plus wait").isBetween(1_400L, 2_300L);
    assertThat(sentBody(attempts.get(1))).isEqualTo(sentBody(attempts.get(0)));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "resolve-response-hospital-unavailable-still-resolving.json",
        "resolve-response-hospital-unavailable-kp-failed.json"
      })
  void unavailableAnswerThenOk_retriedWhateverItsCodes(String unavailableExample) {
    serveInOrder(jsonResponse(bytes(unavailableExample)), okResponse());

    AdapterOutcome outcome =
        client(Tokens.available(), Duration.ofSeconds(10)).resolve(SPEC_KEY, inputs(REQUEST_ID));

    assertThat(outcome).isInstanceOf(Ok.class);
    List<LoggedRequest> attempts = attempts();
    assertThat(attempts).hasSize(2);
    assertThat(gapMillis(attempts, 0)).as("wait before attempt 2").isBetween(450L, 1_000L);
  }

  @Test
  void threeAttemptsAllFail_finalOutcomeUnavailable_noFourthAttempt() {
    serveInOrder(aResponse().withStatus(503));

    AdapterOutcome outcome =
        client(Tokens.available(), Duration.ofSeconds(10)).resolve(SPEC_KEY, inputs(REQUEST_ID));

    assertThat(outcome).isInstanceOf(Unavailable.class);
    List<LoggedRequest> attempts = attempts();
    assertThat(attempts).as("three attempts, no more").hasSize(3);
    assertThat(gapMillis(attempts, 0)).isBetween(450L, 1_000L);
    assertThat(gapMillis(attempts, 1)).isBetween(950L, 1_500L);
  }

  // ---- not retried: other 4xx, a rejected body, no token [II-AC-028, II-AC-029] ----

  @ParameterizedTest
  @ValueSource(ints = {400, 401, 403, 404, 422})
  void otherClientErrors_notRetried_failClosed(int status) {
    serveInOrder(aResponse().withStatus(status).withHeader("WWW-Authenticate", "Bearer"));

    AdapterOutcome outcome =
        client(Tokens.available(), Duration.ofSeconds(10)).resolve(SPEC_KEY, inputs(REQUEST_ID));

    assertThat(outcome)
        .as("status %d", status)
        .isInstanceOfSatisfying(
            FailedClosed.class, failed -> assertThat(failed.reasonCode()).isEqualTo(LOOKUP_ERROR));
    adapter.verify(exactly(1), postRequestedFor(urlEqualTo(KNOWLEDGE_PATH)));
  }

  @ParameterizedTest
  @ValueSource(ints = {301, 302, 303, 307, 308})
  void redirects_notFollowed_notRetried_failClosed(int status) {
    String target = ENDPOINT_PATH + "/redirect-target";
    // A followed redirect would be seen here, whatever method it arrived with.
    adapter.stubFor(any(urlEqualTo(target)).willReturn(okResponse()));
    serveInOrder(aResponse().withStatus(status).withHeader("Location", adapter.baseUrl() + target));

    AdapterOutcome outcome =
        client(Tokens.available(), Duration.ofSeconds(10)).resolve(SPEC_KEY, inputs(REQUEST_ID));

    assertThat(outcome)
        .as("status %d", status)
        .isInstanceOfSatisfying(
            FailedClosed.class, failed -> assertThat(failed.reasonCode()).isEqualTo(LOOKUP_ERROR));
    adapter.verify(exactly(1), postRequestedFor(urlEqualTo(KNOWLEDGE_PATH)));
    adapter.verify(0, anyRequestedFor(urlEqualTo(target)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"echo-mismatch", "major-version-mismatch", "content-encoding-br"})
  void rejectedBody_notRetried_failClosed(String kind) {
    ResponseDefinitionBuilder rejected =
        switch (kind) {
          case "echo-mismatch" ->
              jsonResponse(bytesOf(invalid("resolve-response-hospital-echo-mismatch.json")));
          case "major-version-mismatch" ->
              jsonResponse(
                  bytesOf(invalid("resolve-response-hospital-major-version-mismatch.json")));
          default -> okResponse().withHeader("Content-Encoding", "br");
        };
    serveInOrder(rejected);

    AdapterOutcome outcome =
        client(Tokens.available(), Duration.ofSeconds(10)).resolve(SPEC_KEY, inputs(REQUEST_ID));

    assertThat(outcome)
        .as(kind)
        .isInstanceOfSatisfying(
            FailedClosed.class,
            failed -> {
              assertThat(failed.reasonCode()).isEqualTo(LOOKUP_ERROR);
              assertThat(failed.rule()).isNotBlank();
            });
    adapter.verify(exactly(1), postRequestedFor(urlEqualTo(KNOWLEDGE_PATH)));
  }

  @Test
  void noToken_noRequestSent_unavailable_askedOnEveryAttempt() {
    serveInOrder(okResponse());
    Tokens tokens = Tokens.unavailable();

    AdapterOutcome outcome =
        client(tokens, Duration.ofSeconds(10)).resolve(SPEC_KEY, inputs(REQUEST_ID));

    assertThat(outcome).isInstanceOf(Unavailable.class);
    adapter.verify(0, anyRequestedFor(anyUrl()));
    // No valid token is retried like any other unavailable outcome (plan B13): three asks.
    assertThat(tokens.audiences).containsExactly(AUDIENCE, AUDIENCE, AUDIENCE);
  }

  // ---- one requestId per resolve ----

  @Test
  void requestIdCreatedOncePerResolve_nullReplaced_repeatsOnEveryAttempt() {
    IntelligenceAdapterClient client = client(Tokens.available(), Duration.ofSeconds(10));

    // First resolve: no id given, three attempts, all failing so that every attempt is seen.
    serveInOrder(aResponse().withStatus(503));
    client.resolve(SPEC_KEY, inputs(null));
    List<LoggedRequest> first = attempts();
    assertThat(first).hasSize(3);
    String created = sentBody(first.get(0)).get("requestId").asString();
    assertThat(created).isNotBlank();
    assertThat(sentBody(first.get(1)).get("requestId").asString()).isEqualTo(created);
    assertThat(sentBody(first.get(2)).get("requestId").asString()).isEqualTo(created);

    // Second resolve: a new id, again not given.
    adapter.resetAll();
    serveInOrder(aResponse().withStatus(400));
    client.resolve(SPEC_KEY, inputs(null));
    List<LoggedRequest> second = attempts();
    assertThat(second).hasSize(1);
    assertThat(sentBody(second.get(0)).get("requestId").asString())
        .isNotBlank()
        .isNotEqualTo(created);
  }

  @Test
  void callersRequestIdIgnored_newIdPerResolve_identicalOnEveryAttemptOfThatResolve() {
    IntelligenceAdapterClient client = client(Tokens.available(), Duration.ofSeconds(10));

    // Two resolves with the same inputs; each has two attempts (503, then the answer).
    serveInOrder(aResponse().withStatus(503), okResponse());
    AdapterOutcome firstOutcome = client.resolve(SPEC_KEY, inputs(REQUEST_ID));
    List<LoggedRequest> first = attempts();
    adapter.resetAll();
    serveInOrder(aResponse().withStatus(503), okResponse());
    AdapterOutcome secondOutcome = client.resolve(SPEC_KEY, inputs(REQUEST_ID));
    List<LoggedRequest> second = attempts();

    assertThat(firstOutcome).isInstanceOf(Ok.class);
    assertThat(secondOutcome).isInstanceOf(Ok.class);
    assertThat(first).hasSize(2);
    assertThat(second).hasSize(2);
    String firstId = requestIdOf(first.get(0));
    String secondId = requestIdOf(second.get(0));
    assertThat(firstId).as("not the caller's id").isNotBlank().isNotEqualTo(REQUEST_ID);
    assertThat(secondId).as("not the caller's id").isNotBlank().isNotEqualTo(REQUEST_ID);
    assertThat(secondId).as("a new id for the second resolve").isNotEqualTo(firstId);
    assertThat(requestIdOf(first.get(1))).as("same id on the retry").isEqualTo(firstId);
    assertThat(requestIdOf(second.get(1))).as("same id on the retry").isEqualTo(secondId);
  }

  // ---- the endpoint is a base URI: /knowledge joins its path, its query stays [CR-004] ----

  @Test
  void endpointWithAQuery_knowledgeAppendedToThePath_queryKept() {
    adapter.stubFor(post(urlPathEqualTo(KNOWLEDGE_PATH)).willReturn(okResponse()));

    AdapterOutcome outcome =
        client(
                Tokens.available(),
                adapter.baseUrl() + ENDPOINT_PATH + "?trace=on",
                Duration.ofSeconds(10))
            .resolve(SPEC_KEY, inputs(REQUEST_ID));

    // String concatenation would put /knowledge into the query and the stub would not match.
    assertThat(outcome).isInstanceOf(Ok.class);
    List<LoggedRequest> seen = adapter.findAll(anyRequestedFor(anyUrl()));
    assertThat(seen).hasSize(1);
    assertThat(seen.get(0).getUrl()).isEqualTo(KNOWLEDGE_PATH + "?trace=on");
  }

  // ---- a token that is not a plain token never reaches a request, a log or an outcome [CR-007]
  // ----

  private static final String SECRET = "SECRET-7f3a91";

  static Stream<Arguments> illegalTokens() {
    return Stream.of(
        Arguments.of("CR LF", SECRET + "\r\nX-Injected: 1", SECRET),
        Arguments.of("space", SECRET + " tail", SECRET),
        Arguments.of("tab", SECRET + "\ttail", SECRET),
        Arguments.of("DEL", SECRET + "\u007f", SECRET),
        Arguments.of("non-ASCII, one byte", SECRET + "-café", SECRET),
        Arguments.of("non-ASCII, beyond one byte", SECRET + "-€", SECRET),
        Arguments.of("empty", "", null),
        Arguments.of("blank after trim", " \t ", null));
  }

  @ParameterizedTest(name = "[{index}] {0}")
  @MethodSource("illegalTokens")
  void illegalToken_treatedLikeNoToken_noRequest_threeAsks_unavailable_tokenNeverShown(
      String label, String token, String secret) {
    serveInOrder(okResponse());
    Tokens tokens = Tokens.returning(token);
    IntelligenceAdapterClient client = client(tokens, Duration.ofSeconds(10));

    AdapterOutcome outcome = null;
    RuntimeException thrown = null;
    String logged;
    try (LogCapture log = new LogCapture()) {
      try {
        outcome = client.resolve(SPEC_KEY, inputs(REQUEST_ID));
      } catch (RuntimeException e) {
        thrown = e;
      }
      logged = log.text();
    }

    assertThat(thrown)
        .as("no exception escapes resolve() for a token that is a %s", label)
        .isNull();
    assertThat(outcome).isInstanceOf(Unavailable.class);
    adapter.verify(0, anyRequestedFor(anyUrl()));
    assertThat(tokens.audiences).as("asked on every attempt, like a missing token").hasSize(3);
    if (secret != null) {
      assertThat(String.valueOf(outcome)).as("outcome").doesNotContain(secret);
      assertThat(logged).as("log output").doesNotContain(secret);
    }
  }

  @Test
  void unexpectedFailureInAnAttempt_neverEscapes_detailHoldsTheClassNameOnly() {
    serveInOrder(okResponse());
    Tokens tokens = Tokens.failing(new IllegalStateException("token source refused " + SECRET));
    IntelligenceAdapterClient client = client(tokens, Duration.ofSeconds(10));

    AdapterOutcome outcome = null;
    RuntimeException thrown = null;
    String logged;
    try (LogCapture log = new LogCapture()) {
      try {
        outcome = client.resolve(SPEC_KEY, inputs(REQUEST_ID));
      } catch (RuntimeException e) {
        thrown = e;
      }
      logged = log.text();
    }

    assertThat(thrown).as("no exception escapes resolve()").isNull();
    assertThat(outcome)
        .isInstanceOfSatisfying(
            Unavailable.class,
            unavailable ->
                assertThat(unavailable.detail())
                    .contains("IllegalStateException")
                    .doesNotContain(SECRET));
    assertThat(logged).doesNotContain(SECRET);
    adapter.verify(0, anyRequestedFor(anyUrl()));
  }

  // ---- one deadline covers the token ask and the read, parse and validation [CR-001] ----

  @Test
  void tokenProviderBlocks5s_eachAttemptEndsAtTheDeadline_noRequest_unavailableAbout4500ms()
      throws Exception {
    serveInOrder(okResponse());
    Tokens tokens = Tokens.blocking(Duration.ofSeconds(5));
    IntelligenceAdapterClient client = client(tokens, SHORT_DEADLINE);

    long started = System.nanoTime();
    AdapterOutcome outcome = client.resolve(SPEC_KEY, inputs(REQUEST_ID));
    long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

    // Three 1 s deadlines and the waits of 0.5 s and 1 s: about 4.5 s, never the 16.5 s of three
    // 5 s asks.
    assertThat(elapsedMillis).as("resolve() duration").isBetween(4_300L, 7_000L);
    assertThat(outcome).isInstanceOf(Unavailable.class);
    assertThat(tokens.audiences).as("one ask per attempt").hasSize(3);
    assertThat(tokens.gapMillis(0)).as("deadline plus 0.5 s wait").isBetween(1_400L, 2_300L);
    assertThat(tokens.gapMillis(1)).as("deadline plus 1 s wait").isBetween(1_900L, 2_800L);
    adapter.verify(0, anyRequestedFor(anyUrl()));
    // The first ask would have ended at 5 s: no request may leave after the deadline either.
    Thread.sleep(1_200);
    adapter.verify(0, anyRequestedFor(anyUrl()));
  }

  @Test
  void readerBlocks5sAfterAFastFullBody_attemptCutAtTheDeadline_countedAsTimeout_retried() {
    serveInOrder(okResponse(), okResponse());
    AtomicInteger asked = new AtomicInteger();
    SizeSeam blocksOnTheFirstAttempt =
        decoded -> {
          if (asked.getAndIncrement() == 0) {
            pause(5_000, true);
          }
          return decoded;
        };
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    IntelligenceAdapterClient client =
        client(
            Tokens.available(),
            adapter.baseUrl() + ENDPOINT_PATH,
            SHORT_DEADLINE,
            blocksOnTheFirstAttempt,
            meters);

    AdapterOutcome outcome = client.resolve(SPEC_KEY, inputs(REQUEST_ID));

    List<LoggedRequest> attempts = attempts();
    assertThat(attempts).as("the cut attempt was retried as a timeout").hasSize(2);
    // 1 s deadline plus the 0.5 s wait, not the 5 s the reader holds the thread.
    assertThat(gapMillis(attempts, 0)).as("deadline plus wait").isBetween(1_400L, 2_300L);
    assertThat(outcome).isInstanceOf(Ok.class);
    assertThat(total(meters, STATUS_COUNT)).as("only the second attempt was judged").isEqualTo(1.0);
    assertThat(total(meters, REJECTED_COUNT)).isZero();
  }

  @Test
  void bodyArrivingAfterTheDeadline_timeoutOnEveryAttempt_nothingCounted() throws Exception {
    // A valid answer 1.5 s after the request, with a 1 s deadline, on every attempt.
    serveInOrder(slowOk().withFixedDelay(1_500));
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    IntelligenceAdapterClient client =
        client(
            Tokens.available(),
            adapter.baseUrl() + ENDPOINT_PATH,
            SHORT_DEADLINE,
            SizeSeam.PASS_THROUGH,
            meters);

    AdapterOutcome outcome = client.resolve(SPEC_KEY, inputs(REQUEST_ID));
    Thread.sleep(800); // the last late body arrives after resolve() has returned

    assertThat(outcome)
        .isInstanceOfSatisfying(
            Unavailable.class,
            unavailable -> assertThat(unavailable.detail()).containsIgnoringCase("timeout"));
    assertThat(attempts()).hasSize(3);
    assertThat(total(meters, STATUS_COUNT)).isZero();
    assertThat(total(meters, REJECTED_COUNT)).isZero();
  }

  @Test
  void validBodyCompletedAfterTheAttemptWasAbandoned_reachesNeitherOutcomeNorCounters()
      throws Exception {
    serveInOrder(okResponse(), okResponse());
    AtomicInteger asked = new AtomicInteger();
    // The first attempt's read finishes with a valid body 1.5 s in, whatever was done to it at the
    // 1 s deadline: the seam ignores an interrupt.
    SizeSeam completesLate =
        decoded -> {
          if (asked.getAndIncrement() > 0) {
            return decoded;
          }
          try {
            byte[] whole = decoded.readAllBytes();
            pause(1_500, false);
            return new ByteArrayInputStream(whole);
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        };
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    IntelligenceAdapterClient client =
        client(
            Tokens.available(),
            adapter.baseUrl() + ENDPOINT_PATH,
            SHORT_DEADLINE,
            completesLate,
            meters);

    AdapterOutcome outcome = client.resolve(SPEC_KEY, inputs(REQUEST_ID));
    Thread.sleep(600); // the abandoned attempt completes about now, whoever is still waiting

    assertThat(outcome).isInstanceOf(Ok.class);
    assertThat(attempts()).hasSize(2);
    assertThat(total(meters, STATUS_COUNT))
        .as("the second attempt only; the late one counts for nothing")
        .isEqualTo(1.0);
  }

  // ---- an interrupt ends the resolve: Unavailable("interrupted"), flag kept, nothing thrown ----

  @Test
  void interruptDuringTheFirstRetryWait_unavailableInterrupted_flagKept_noFurtherAttempt()
      throws Exception {
    serveInOrder(aResponse().withStatus(503), okResponse());
    ResolveOnItsOwnThread call =
        new ResolveOnItsOwnThread(client(Tokens.available(), Duration.ofSeconds(10)));
    AdapterClientFixtures.awaitRequests(adapter, 1, 5_000);
    Thread.sleep(250); // inside the 0.5 s wait before attempt 2

    call.interruptAndAwait();

    call.assertInterruptedOutcome();
    Thread.sleep(800); // attempt 2 would have come within this time
    assertThat(attempts()).as("one request only").hasSize(1);
  }

  @Test
  void interruptDuringTheFirstAttempt_unavailableInterrupted_flagKept_noFurtherAttempt()
      throws Exception {
    serveInOrder(slowOk().withFixedDelay(1_500), okResponse());
    ResolveOnItsOwnThread call =
        new ResolveOnItsOwnThread(client(Tokens.available(), Duration.ofSeconds(10)));
    Thread.sleep(300); // the request is in flight against the slow stub

    call.interruptAndAwait();

    call.assertInterruptedOutcome();
    Thread.sleep(1_500); // the slow answer and any retry would be seen by now
    assertThat(attempts()).as("one request only").hasSize(1);
  }

  // ---- the deadline: a trickling body is cut at the deadline [plan B12, II-AC-079] ----

  @Test
  void guard_stubTricklesInSmallChunksOverSeveralSeconds() throws Exception {
    // Without this, the trickle tests below could pass against a stub that sends all at once.
    adapter.stubFor(post(urlEqualTo(KNOWLEDGE_PATH)).willReturn(trickle()));
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(adapter.baseUrl() + KNOWLEDGE_PATH))
            .POST(BodyPublishers.ofString("{}"))
            .build();
    HttpResponse<InputStream> response =
        HttpClient.newHttpClient().send(request, BodyHandlers.ofInputStream());

    long started = System.nanoTime();
    int chunks = 0;
    byte[] buffer = new byte[4096];
    try (InputStream body = response.body()) {
      while (chunks < 4) {
        int read = body.read(buffer);
        assertThat(read).as("one chunk").isPositive().isLessThan(1_024);
        chunks++;
      }
    }
    long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
    assertThat(elapsedMillis)
        .as("four chunks of a body spread over 6 s")
        .isGreaterThanOrEqualTo(500L);
  }

  @Test
  void tricklingBodyPast10sCutAtDeadline_countedAsTimeout_retried() {
    // Attempt 1 trickles a chunk every 240 ms for 6 s, each inside any socket read timeout; the
    // binding's request timeout is 1 s. Attempt 2 answers at once.
    serveInOrder(trickle(), okResponse());

    AdapterOutcome outcome =
        client(Tokens.available(), SHORT_DEADLINE).resolve(SPEC_KEY, inputs(REQUEST_ID));

    assertThat(outcome).isInstanceOf(Ok.class);
    List<LoggedRequest> attempts = attempts();
    assertThat(attempts).as("the cut attempt was retried as a timeout").hasSize(2);
    // 1 s deadline plus the 0.5 s wait. A read timeout that restarts on every chunk would let
    // attempt 1 run its full 6 s.
    assertThat(gapMillis(attempts, 0)).as("deadline plus wait").isBetween(1_400L, 2_300L);
  }

  @Test
  void tricklingBody_everyAttemptCutAtTheDeadline_connectionClosedByTheClient_finalUnavailable()
      throws Exception {
    try (BareSocketServer server = BareSocketServer.trickling()) {
      IntelligenceAdapterClient client =
          client(
              Tokens.available(),
              "http://localhost:" + server.port() + ENDPOINT_PATH,
              SHORT_DEADLINE);

      long started = System.nanoTime();
      AdapterOutcome outcome = client.resolve(SPEC_KEY, inputs(REQUEST_ID));
      long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

      assertThat(outcome).isInstanceOf(Unavailable.class);
      server.awaitAllClosed(3_000);
      List<BareSocketServer.Connection> connections = server.connections();
      assertThat(connections).as("three attempts, each on its own connection").hasSize(3);
      for (BareSocketServer.Connection connection : connections) {
        // The client released the connection at its 1 s deadline, long before the 6 s trickle
        // ended.
        assertThat(connection.heldMillis()).as("connection held").isBetween(800L, 2_000L);
        assertThat(connection.closedByServer())
            .as("closed by the client, not the server")
            .isFalse();
      }
      // Three 1 s deadlines and the waits of 0.5 s and 1 s: about 4.5 s, not 3 x 6 s.
      assertThat(elapsedMillis).isBetween(4_300L, 7_000L);
    }
  }

  // ---- round 2 of the review: the late response is closed by the client [CR-011] ----

  @Test
  void headersArriveAfterTheDeadline_attemptEndsAtTheDeadline_theLateConnectionIsClosedByTheClient()
      throws Exception {
    // The stub sends the whole valid answer 2.5 s after the request, long after the 1 s deadline.
    try (BareSocketServer server = BareSocketServer.lateHeaders(2_500, RESPONSE_BYTES)) {
      SimpleMeterRegistry meters = new SimpleMeterRegistry();
      IntelligenceAdapterClient client =
          client(
              Tokens.available(),
              "http://localhost:" + server.port() + ENDPOINT_PATH,
              SHORT_DEADLINE,
              SizeSeam.PASS_THROUGH,
              meters);

      long started = System.nanoTime();
      AdapterOutcome outcome = client.resolve(SPEC_KEY, inputs(REQUEST_ID));
      long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

      assertEveryAttemptCutAtTheDeadlineAndItsConnectionClosedByTheClient(
          server, outcome, elapsedMillis, meters);
    }
  }

  @Test
  void deadlinePassesWhileTheBodyIsRead_connectionClosedByTheClient_lateCompletionChangesNothing()
      throws Exception {
    // The headers and half of the valid body come at once; the other half 2.5 s later, which would
    // complete a valid answer long after the 1 s deadline if the client still held the connection.
    try (BareSocketServer server = BareSocketServer.stallingBody(RESPONSE_BYTES, 2_500)) {
      SimpleMeterRegistry meters = new SimpleMeterRegistry();
      IntelligenceAdapterClient client =
          client(
              Tokens.available(),
              "http://localhost:" + server.port() + ENDPOINT_PATH,
              SHORT_DEADLINE,
              SizeSeam.PASS_THROUGH,
              meters);

      long started = System.nanoTime();
      AdapterOutcome outcome = client.resolve(SPEC_KEY, inputs(REQUEST_ID));
      long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

      assertEveryAttemptCutAtTheDeadlineAndItsConnectionClosedByTheClient(
          server, outcome, elapsedMillis, meters);
    }
  }

  @Test
  void raceAtTheDeadline_manyShortCalls_everyLateConnectionIsClosedByTheClientAtOnce()
      throws Exception {
    // Whether the attempt's worker or the calling thread sees the deadline first is a race that one
    // call settles only now and then. Many short calls settle it. The stub answers 1.5 s after the
    // request; the 0.25 s deadline falls long before, and the client must close the connection by
    // then, not when the late answer comes. Each call is interrupted once its connection is closed.
    try (BareSocketServer server = BareSocketServer.lateHeaders(1_500, RESPONSE_BYTES)) {
      IntelligenceAdapterClient client =
          client(
              Tokens.available(),
              "http://localhost:" + server.port() + ENDPOINT_PATH,
              Duration.ofMillis(250),
              SizeSeam.PASS_THROUGH,
              new SimpleMeterRegistry());

      for (int round = 0; round < RACE_ROUNDS; round++) {
        int index = server.connections().size();
        ResolveOnItsOwnThread call = new ResolveOnItsOwnThread(client);
        server.awaitClosed(index, 1_200);
        call.interruptAndAwait();

        assertThat(server.connections()).as("round %d: a request arrived", round).isNotEmpty();
        BareSocketServer.Connection connection = server.connections().get(index);
        assertThat(connection.isClosed())
            .as("round %d: closed by the client before the late answer", round)
            .isTrue();
        assertThat(connection.closedByServer())
            .as("round %d: closed by the client, not the server", round)
            .isFalse();
      }
    }
  }

  // ---- the endpoint's raw path and query are kept as configured [CR-012] ----

  @Test
  void endpointWithPercentEncodedCharacters_requestTargetKeepsThemEncoded_knowledgeAppended()
      throws Exception {
    // %2F in the path and %26 in the query change routing and meaning if they are decoded.
    try (BareSocketServer server = BareSocketServer.trickling()) {
      IntelligenceAdapterClient client =
          client(
              Tokens.available(),
              "http://localhost:" + server.port() + "/a%2Fb/v1?x=%26y",
              Duration.ofSeconds(10));
      ResolveOnItsOwnThread call = new ResolveOnItsOwnThread(client);
      server.awaitFirstRequest(5_000);

      call.interruptAndAwait();

      assertThat(server.connections()).as("a request reached the server").isNotEmpty();
      assertThat(server.connections().get(0).requestLine())
          .as("the request target as it went over the wire")
          .isEqualTo("POST /a%2Fb/v1/knowledge?x=%26y HTTP/1.1");
    }
  }

  // ---- the real default request timeout of 10 s [CR-010] ----

  /** The one slow test of the class: it holds the real 10 s default for about 11 s. */
  @Test
  void theOneSlowTest_default10sRequestTimeout_tricklingBodyCutAbout10sAfterTheHeaders()
      throws Exception {
    // A chunk every 200 ms for 15 s, each inside any socket read timeout; the binding sets no
    // timeouts, so the request timeout is the default 10 s. The call is interrupted once the first
    // connection is seen closed, so that the test does not run all three attempts (about 31 s).
    try (BareSocketServer server = BareSocketServer.trickling(75)) {
      SimpleMeterRegistry meters = new SimpleMeterRegistry();
      IntelligenceAdapterClient client =
          clientWithDefaultTimeouts(
              Tokens.available(), "http://localhost:" + server.port() + ENDPOINT_PATH, meters);
      ResolveOnItsOwnThread call = new ResolveOnItsOwnThread(client);

      server.awaitClosed(0, 14_000);
      call.interruptAndAwait();

      BareSocketServer.Connection first = server.connections().get(0);
      assertThat(first.isClosed()).as("the first connection was closed").isTrue();
      assertThat(first.closedByServer()).as("closed by the client, not the server").isFalse();
      assertThat(first.heldMillis()).as("held until the 10 s deadline").isBetween(9_000L, 12_500L);
      call.assertInterruptedOutcome();
      assertThat(total(meters, STATUS_COUNT))
          .as("a timed out attempt is counted in neither")
          .isZero();
      assertThat(total(meters, REJECTED_COUNT)).isZero();
    }
  }

  // ---- an interrupt during the second wait [CR-008] ----

  @Test
  void interruptDuringTheSecondRetryWait_unavailableInterrupted_flagKept_exactlyTwoRequests()
      throws Exception {
    serveInOrder(aResponse().withStatus(503), aResponse().withStatus(503), okResponse());
    ResolveOnItsOwnThread call =
        new ResolveOnItsOwnThread(client(Tokens.available(), Duration.ofSeconds(10)));
    AdapterClientFixtures.awaitRequests(adapter, 2, 5_000);
    Thread.sleep(250); // inside the 1 s wait before attempt 3

    call.interruptAndAwait();

    call.assertInterruptedOutcome();
    Thread.sleep(1_200); // attempt 3 would have come within this time
    assertThat(attempts()).as("two requests only").hasSize(2);
  }

  // ---- fixtures ----

  /**
   * Every attempt ended at the 1 s deadline as a timeout, counted in neither counter, and its
   * connection was closed by the client at the deadline: before the late bytes the stub sends 2.5 s
   * after the request, and long before the stub's own hold of 1.5 s after them ends.
   */
  private static void assertEveryAttemptCutAtTheDeadlineAndItsConnectionClosedByTheClient(
      BareSocketServer server, AdapterOutcome outcome, long elapsedMillis, MeterRegistry meters)
      throws InterruptedException {
    assertThat(outcome)
        .isInstanceOfSatisfying(
            Unavailable.class,
            unavailable -> assertThat(unavailable.detail()).containsIgnoringCase("timeout"));
    server.awaitAllClosed(5_000);
    List<BareSocketServer.Connection> connections = server.connections();
    assertThat(connections).as("three attempts, each on its own connection").hasSize(3);
    for (int i = 0; i < connections.size(); i++) {
      BareSocketServer.Connection connection = connections.get(i);
      assertThat(connection.isClosed()).as("connection %d closed", i).isTrue();
      assertThat(connection.heldMillis())
          .as("connection %d held until the deadline, not until the late bytes", i)
          .isBetween(800L, 2_000L);
      assertThat(connection.closedByServer())
          .as("connection %d closed by the client, not the server", i)
          .isFalse();
    }
    // Three 1 s deadlines and the waits of 0.5 s and 1 s: about 4.5 s.
    assertThat(elapsedMillis).as("resolve() duration").isBetween(4_300L, 7_000L);
    assertThat(total(meters, STATUS_COUNT)).isZero();
    assertThat(total(meters, REJECTED_COUNT)).isZero();
  }

  private static IntelligenceAdapterClient client(Tokens tokens, Duration requestTimeout) {
    return client(tokens, adapter.baseUrl() + ENDPOINT_PATH, requestTimeout);
  }

  private static IntelligenceAdapterClient client(
      Tokens tokens, String endpoint, Duration requestTimeout) {
    return client(
        tokens, endpoint, requestTimeout, SizeSeam.PASS_THROUGH, new SimpleMeterRegistry());
  }

  /** The client with a reader seam of the test's choosing and the meters the test will read. */
  private static IntelligenceAdapterClient client(
      Tokens tokens,
      String endpoint,
      Duration requestTimeout,
      SizeSeam seam,
      MeterRegistry meters) {
    return clientFor(
        AdapterClientFixtures.properties(ADAPTER_ID, "t7", endpoint, requestTimeout),
        tokens,
        seam,
        meters);
  }

  /** The client of a binding that sets no timeouts: the real 2 s connect and 10 s request. */
  private static IntelligenceAdapterClient clientWithDefaultTimeouts(
      Tokens tokens, String endpoint, MeterRegistry meters) {
    return clientFor(
        AdapterClientFixtures.propertiesWithDefaultTimeouts(ADAPTER_ID, "t7", endpoint),
        tokens,
        SizeSeam.PASS_THROUGH,
        meters);
  }

  private static IntelligenceAdapterClient clientFor(
      AdapterBindingProperties properties, Tokens tokens, SizeSeam seam, MeterRegistry meters) {
    return new IntelligenceAdapterClient(
        new AdapterBindingRegistry(properties),
        tokens,
        new ResolveRequestBuilder(),
        new AdapterResponseReader(seam),
        new ResolveResponseValidator(),
        meters);
  }

  /** The sum of every counter of that name, over all its tags. */
  private static double total(MeterRegistry meters, String name) {
    return meters.find(name).counters().stream().mapToDouble(Counter::count).sum();
  }

  private static String requestIdOf(LoggedRequest request) {
    return sentBody(request).get("requestId").asString();
  }

  /**
   * Waits {@code millis}. With {@code interruptible} an interrupt ends the wait with an {@link
   * UncheckedIOException}; without it the wait goes on whatever is done to the thread.
   */
  private static void pause(long millis, boolean interruptible) {
    long until = System.nanoTime() + millis * 1_000_000;
    while (System.nanoTime() < until) {
      try {
        Thread.sleep(Math.max(1, (until - System.nanoTime()) / 1_000_000));
      } catch (InterruptedException e) {
        if (interruptible) {
          throw new UncheckedIOException(new InterruptedIOException("interrupted"));
        }
      }
    }
  }

  /** One resolve on a thread of its own, so that the test can interrupt the calling thread. */
  private static final class ResolveOnItsOwnThread {
    private final Thread thread;
    private volatile AdapterOutcome outcome;
    private volatile Throwable thrown;
    private volatile boolean interruptFlagAfterwards;

    ResolveOnItsOwnThread(IntelligenceAdapterClient client) {
      thread =
          new Thread(
              () -> {
                try {
                  outcome = client.resolve(SPEC_KEY, inputs(REQUEST_ID));
                } catch (Throwable error) {
                  thrown = error;
                } finally {
                  interruptFlagAfterwards = Thread.currentThread().isInterrupted();
                }
              },
              "resolve-caller");
      thread.setDaemon(true);
      thread.start();
    }

    void interruptAndAwait() throws InterruptedException {
      thread.interrupt();
      thread.join(5_000);
      assertThat(thread.isAlive()).as("resolve() returned after the interrupt").isFalse();
    }

    void assertInterruptedOutcome() {
      assertThat(thrown).as("nothing is thrown for an interrupt").isNull();
      assertThat(outcome)
          .isInstanceOfSatisfying(
              Unavailable.class,
              unavailable -> assertThat(unavailable.detail()).isEqualTo("interrupted"));
      assertThat(interruptFlagAfterwards).as("the interrupt flag is restored").isTrue();
    }
  }

  private static void serveInOrder(ResponseDefinitionBuilder... responses) {
    AdapterClientFixtures.serveInOrder(adapter, responses);
  }

  private static ResponseDefinitionBuilder okResponse() {
    return jsonResponse(RESPONSE_BYTES);
  }

  /**
   * An answer at once whose requestId echoes the request's (the client sends a new id each time).
   */
  private static ResponseDefinitionBuilder jsonResponse(byte[] body) {
    return plainJson(body).withTransformers(AdapterClientFixtures.ECHO_REQUEST_ID);
  }

  /** The valid answer for a stub that delays or dribbles it: cut at the deadline, never judged. */
  private static ResponseDefinitionBuilder slowOk() {
    return plainJson(RESPONSE_BYTES);
  }

  private static ResponseDefinitionBuilder plainJson(byte[] body) {
    return aResponse()
        .withStatus(200)
        .withHeader("Content-Type", "application/json")
        .withBody(body);
  }

  /** The valid answer, sent in {@value #TRICKLE_CHUNKS} chunks spread over 6 s. */
  private static ResponseDefinitionBuilder trickle() {
    return slowOk().withChunkedDribbleDelay(TRICKLE_CHUNKS, TRICKLE_TOTAL_MILLIS);
  }

  /** The requests the stub received for the knowledge resource, in the order they arrived. */
  private static List<LoggedRequest> attempts() {
    return adapter.findAll(postRequestedFor(urlEqualTo(KNOWLEDGE_PATH))).stream()
        .sorted(Comparator.comparing(LoggedRequest::getLoggedDate))
        .toList();
  }

  private static long gapMillis(List<LoggedRequest> attempts, int index) {
    return attempts.get(index + 1).getLoggedDate().getTime()
        - attempts.get(index).getLoggedDate().getTime();
  }

  private static JsonNode sentBody(LoggedRequest request) {
    return ContractFiles.MAPPER.readTree(request.getBody());
  }

  /** A copy of the body with its top-level requestId replaced; every other member is kept. */
  private static JsonNode withRequestId(JsonNode body, String requestId) {
    return ((ObjectNode) body.deepCopy()).put("requestId", requestId);
  }

  private static JsonNode example(String validExample) {
    return ContractFiles.read(ContractFiles.VALID.resolve(validExample));
  }

  private static byte[] bytes(String validExample) {
    return bytesOf(ContractFiles.VALID.resolve(validExample));
  }

  private static Path invalid(String invalidExample) {
    return ContractFiles.INVALID.resolve(invalidExample);
  }

  private static byte[] bytesOf(Path file) {
    try {
      return Files.readAllBytes(file);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + file, e);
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

  /**
   * A bare socket server that answers every request by a script and watches each connection for the
   * client closing it, which no request journal can show: the time the connection was held is
   * measured from the end of the request headers to the close.
   *
   * <p>Scripts: a chunked 200 that trickles a chunk every 200 ms; a valid body whose headers come
   * only after a delay; a valid body that stalls half way. The scripts that hold a whole body keep
   * the connection open for up to {@value #HOLD_MILLIS} ms after the last byte, waiting for the
   * client to close it, so that a client that never closes shows as closed by the server.
   */
  private static final class BareSocketServer implements AutoCloseable {
    private static final byte[] HEAD =
        ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                + "Transfer-Encoding: chunked\r\n\r\n")
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CHUNK =
        ("14\r\n" + " ".repeat(20) + "\r\n").getBytes(StandardCharsets.US_ASCII);
    private static final byte[] LAST_CHUNK = "0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int TRICKLED_CHUNKS = 30;
    private static final long PAUSE_MILLIS = 200;
    private static final long HOLD_MILLIS = 1_500;

    /** What one connection is sent: after the delay, the head and a body in two parts. */
    private record Script(
        int trickledChunks,
        long headerDelayMillis,
        byte[] body,
        int firstPartLength,
        long pauseMillis) {}

    private final Script script;
    private final ServerSocket server;
    private final List<Connection> connections = new CopyOnWriteArrayList<>();
    private final ExecutorService pool =
        Executors.newCachedThreadPool(
            task -> {
              Thread thread = new Thread(task, "bare-socket-server");
              thread.setDaemon(true);
              return thread;
            });

    /** A chunk of spaces every 200 ms for 6 s. */
    static BareSocketServer trickling() throws IOException {
      return trickling(TRICKLED_CHUNKS);
    }

    /** A chunk of spaces every 200 ms, {@code chunks} times. */
    static BareSocketServer trickling(int chunks) throws IOException {
      return new BareSocketServer(new Script(chunks, 0, null, 0, 0));
    }

    /** Nothing for {@code delayMillis} after the request, then the whole body at once. */
    static BareSocketServer lateHeaders(long delayMillis, byte[] body) throws IOException {
      return new BareSocketServer(new Script(0, delayMillis, body, body.length, 0));
    }

    /** The head and the first half of the body at once, the second half after the pause. */
    static BareSocketServer stallingBody(byte[] body, long pauseMillis) throws IOException {
      return new BareSocketServer(new Script(0, 0, body, body.length / 2, pauseMillis));
    }

    private BareSocketServer(Script script) throws IOException {
      this.script = script;
      server = new ServerSocket(0);
      pool.execute(this::acceptLoop);
    }

    int port() {
      return server.getLocalPort();
    }

    List<Connection> connections() {
      return connections;
    }

    /** Waits until the first request line has arrived, or until {@code maxMillis} has passed. */
    void awaitFirstRequest(long maxMillis) throws InterruptedException {
      long until = System.nanoTime() + maxMillis * 1_000_000;
      while (System.nanoTime() < until
          && (connections.isEmpty() || connections.get(0).requestLine() == null)) {
        Thread.sleep(10);
      }
    }

    /** Waits until connection number {@code index} is closed, or until {@code maxMillis} passed. */
    void awaitClosed(int index, long maxMillis) throws InterruptedException {
      long until = System.nanoTime() + maxMillis * 1_000_000;
      while (System.nanoTime() < until
          && (connections.size() <= index || !connections.get(index).isClosed())) {
        Thread.sleep(10);
      }
    }

    /**
     * Waits until every connection seen so far is closed, or until {@code maxMillis} has passed.
     */
    void awaitAllClosed(long maxMillis) throws InterruptedException {
      long until = System.nanoTime() + maxMillis * 1_000_000;
      while (System.nanoTime() < until && connections.stream().anyMatch(c -> !c.isClosed())) {
        Thread.sleep(10);
      }
    }

    private void acceptLoop() {
      try {
        while (!server.isClosed()) {
          Socket socket = server.accept();
          Connection connection = new Connection();
          connections.add(connection);
          pool.execute(() -> serve(socket, connection));
        }
      } catch (IOException closed) {
        // the server was closed by the test
      }
    }

    private void serve(Socket socket, Connection connection) {
      try (socket) {
        InputStream in = socket.getInputStream();
        connection.requestLine = awaitEndOfHeaders(in);
        connection.requestAtNanos = System.nanoTime();
        pool.execute(() -> watchForClose(in, connection));
        Thread.sleep(script.headerDelayMillis());
        OutputStream out = socket.getOutputStream();
        out.write(HEAD);
        out.flush();
        if (script.body() == null) {
          for (int i = 0; i < script.trickledChunks() && !connection.isClosed(); i++) {
            out.write(CHUNK);
            out.flush();
            Thread.sleep(PAUSE_MILLIS);
          }
        } else {
          writeBody(out, connection);
        }
        connection.closedByServer = !connection.isClosed();
      } catch (IOException e) {
        // the client went away: the watcher records the close
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        connection.closedAtNanos.compareAndSet(0, System.nanoTime());
      }
    }

    /** The body in two parts, then the hold for the client to close the connection. */
    private void writeBody(OutputStream out, Connection connection)
        throws IOException, InterruptedException {
      byte[] body = script.body();
      int split = script.firstPartLength();
      writeChunk(out, body, 0, split);
      Thread.sleep(script.pauseMillis());
      writeChunk(out, body, split, body.length - split);
      out.write(LAST_CHUNK);
      out.flush();
      long until = System.nanoTime() + HOLD_MILLIS * 1_000_000;
      while (!connection.isClosed() && System.nanoTime() < until) {
        Thread.sleep(10);
      }
    }

    private static void writeChunk(OutputStream out, byte[] body, int from, int length)
        throws IOException {
      if (length == 0) {
        return;
      }
      out.write((Integer.toHexString(length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
      out.write(body, from, length);
      out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
      out.flush();
    }

    /** Reads the request head; the first line of it is the request line, as it was sent. */
    private static String awaitEndOfHeaders(InputStream in) throws IOException {
      ByteArrayOutputStream head = new ByteArrayOutputStream();
      String text = "";
      while (!text.endsWith("\r\n\r\n")) {
        int next = in.read();
        if (next < 0) {
          throw new IOException("closed before the end of the headers");
        }
        head.write(next);
        text = head.toString(StandardCharsets.ISO_8859_1);
      }
      return text.substring(0, text.indexOf("\r\n"));
    }

    private static void watchForClose(InputStream in, Connection connection) {
      byte[] sink = new byte[1_024];
      try {
        while (in.read(sink) >= 0) {
          // the request body, then nothing until the client closes
        }
      } catch (IOException reset) {
        // a reset is a close too
      } finally {
        connection.closedAtNanos.compareAndSet(0, System.nanoTime());
      }
    }

    @Override
    public void close() throws IOException {
      server.close();
      pool.shutdownNow();
    }

    /**
     * One accepted connection: its request line, when its request headers ended and when it closed.
     */
    static final class Connection {
      private volatile String requestLine;
      private volatile long requestAtNanos;
      private volatile boolean closedByServer;
      private final AtomicLong closedAtNanos = new AtomicLong();

      /** The first line of the request as it went over the wire, or null before it arrived. */
      String requestLine() {
        return requestLine;
      }

      boolean isClosed() {
        return closedAtNanos.get() != 0;
      }

      long heldMillis() {
        return (closedAtNanos.get() - requestAtNanos) / 1_000_000;
      }

      boolean closedByServer() {
        return closedByServer;
      }
    }
  }
}

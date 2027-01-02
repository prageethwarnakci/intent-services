package com.intentplatform.intentintelligencems.adapter.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.exactly;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.intentplatform.intentintelligencems.adapter.client.AdapterClientFixtures.ENDPOINT_PATH;
import static com.intentplatform.intentintelligencems.adapter.client.AdapterClientFixtures.KNOWLEDGE_PATH;
import static com.intentplatform.intentintelligencems.adapter.client.AdapterClientFixtures.REQUEST_EXAMPLE;
import static com.intentplatform.intentintelligencems.adapter.client.AdapterClientFixtures.SPEC_KEY;
import static com.intentplatform.intentintelligencems.adapter.client.AdapterClientFixtures.inputs;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingRegistry;
import com.intentplatform.intentintelligencems.adapter.client.AdapterClientFixtures.Tokens;
import com.intentplatform.intentintelligencems.adapter.client.AdapterOutcome.FailedClosed;
import com.intentplatform.intentintelligencems.adapter.client.AdapterOutcome.Unavailable;
import com.intentplatform.intentintelligencems.adapter.client.AdapterResponseReader.SizeSeam;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.node.ObjectNode;

/**
 * The two counters of KP Master Config section 6 that the Intelligence adapter contract adds
 * (contract section 11): {@code ii_ms_kp_status_count} and {@code
 * ii_ms_kp_response_rejected_count}. One real HTTP exchange per attempt (WireMock), the real
 * registry, reader and validator, a fake token port and a {@link SimpleMeterRegistry} passed to the
 * client.
 *
 * <p>The rules these tests fix, which the implementation follows:
 *
 * <ul>
 *   <li>{@code ii_ms_kp_status_count{adapter, owner, status}} rises by one for every attempt whose
 *       response passed the reader and the validator, with the envelope {@code status} as the
 *       label: one of the eight contract statuses, or {@code unknown} for any other value (the
 *       adapter's own string is never a label value, which keeps the label bounded).
 *   <li>{@code ii_ms_kp_response_rejected_count{adapter, owner, check}} rises by one for every
 *       response rejected by the reader or the validator, with the rule id of the rejecting check
 *       as the label. A rejected response is not counted in the status counter.
 *   <li>An attempt with no response to judge (a non-200 status, a connection failure, a timeout, no
 *       token, no binding) is counted in neither counter.
 *   <li>A series is registered when it is first incremented, so a counter with no response behind
 *       it has no series at all.
 *   <li>The labels are the binding's {@code adapterId} and {@code owner} plus {@code status} or
 *       {@code check}; never the tenant, the intent, the specification, a request id or any value
 *       the adapter chose.
 * </ul>
 */
@Timeout(30)
class AdapterClientMetricsTest {

  private static final String STATUS_COUNT = "ii_ms_kp_status_count";
  private static final String REJECTED_COUNT = "ii_ms_kp_response_rejected_count";

  private static final String ADAPTER_ID = "metrics-adapter";
  private static final String OWNER = "team-metrics";
  private static final String REQUEST_ID = "req-kp-001";

  private static final Set<String> CONTRACT_STATUSES =
      Set.of(
          "unavailable",
          "stale",
          "not-found",
          "ambiguous",
          "needs-enrichment",
          "partial",
          "pending",
          "ok");
  private static final Set<String> CHECKS =
      Set.of("RESP_SCHEMA", "RESP_ECHO_MISMATCH", "RESP_MAJOR_VERSION", "RESP_DEPTH_LIMIT");

  @RegisterExtension static WireMockExtension adapter = AdapterClientFixtures.server();

  // ---- the status counter ----

  @Test
  void statusCounterCountsEveryReceivedResponseByStatus() {
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    IntelligenceAdapterClient client = client(Tokens.available(), meters);

    resolve(client, okResponse()); // ok
    resolve(
        client,
        jsonResponse(valid("resolve-response-hospital-unavailable-still-resolving.json")),
        okResponse());
    resolve(client, jsonResponse(hospitalWithStatus("ambiguous"))); // one attempt: fails closed

    // One series per status, each the number of attempts that returned it: ok twice (the first
    // resolve and the retry of the second), unavailable once, ambiguous once.
    assertThat(series(meters, STATUS_COUNT))
        .isEqualTo(
            Map.of(
                statusTags("ok"), 2.0,
                statusTags("unavailable"), 1.0,
                statusTags("ambiguous"), 1.0));
    assertThat(series(meters, REJECTED_COUNT)).isEmpty();
  }

  @Test
  void retriesCountEachAttempt_threeUnavailableBodiesCountThree() {
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    IntelligenceAdapterClient client = client(Tokens.available(), meters);

    AdapterOutcome outcome =
        resolve(
            client, jsonResponse(valid("resolve-response-hospital-unavailable-kp-failed.json")));

    assertThat(outcome).isInstanceOf(Unavailable.class);
    adapter.verify(exactly(3), postRequestedFor(urlEqualTo(KNOWLEDGE_PATH)));
    assertThat(series(meters, STATUS_COUNT)).isEqualTo(Map.of(statusTags("unavailable"), 3.0));
    assertThat(series(meters, REJECTED_COUNT)).isEmpty();
  }

  @Test
  void unknownStatus_countedUnderTheBoundedLabelUnknown_neverUnderTheAdaptersOwnString() {
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    IntelligenceAdapterClient client = client(Tokens.available(), meters);

    // A status the contract does not define is unavailable (so retried), but the label does not
    // carry the adapter's string: it is bounded to the eight contract statuses and "unknown".
    resolve(client, jsonResponse(hospitalWithStatus("weird-status-from-adapter")), okResponse());

    assertThat(series(meters, STATUS_COUNT))
        .isEqualTo(Map.of(statusTags("unknown"), 1.0, statusTags("ok"), 1.0));
    assertThat(allTagValues(meters)).doesNotContain("weird-status-from-adapter");
  }

  // ---- the rejected counter ----

  @Test
  void rejectedCounterCountsEveryRejectedResponseByCheck() {
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    IntelligenceAdapterClient client = client(Tokens.available(), meters);

    // Each rejected body is not retried: one attempt, one rejection. The schema check twice.
    resolve(client, jsonResponse(invalid("resolve-response-ok-without-kp-version.json")));
    resolve(client, jsonResponse(invalid("resolve-response-ok-without-kp-version.json")));
    resolve(client, jsonResponse(invalid("resolve-response-hospital-echo-mismatch.json")));
    resolve(client, jsonResponse(invalid("resolve-response-hospital-major-version-mismatch.json")));
    resolve(client, jsonResponse(tooDeep()));

    assertThat(series(meters, REJECTED_COUNT))
        .isEqualTo(
            Map.of(
                rejectedTags("RESP_SCHEMA"), 2.0,
                rejectedTags("RESP_ECHO_MISMATCH"), 1.0,
                rejectedTags("RESP_MAJOR_VERSION"), 1.0,
                rejectedTags("RESP_DEPTH_LIMIT"), 1.0));
    // A rejected response is not a received status.
    assertThat(series(meters, STATUS_COUNT)).isEmpty();
  }

  // ---- bounded labels ----

  @Test
  void countersCarryOnlyBoundedLabels() {
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    IntelligenceAdapterClient client = client(Tokens.available(), meters);

    resolve(client, okResponse());
    resolve(client, jsonResponse(hospitalWithStatus("ambiguous")));
    resolve(client, jsonResponse(hospitalWithStatus("weird-status-from-adapter")), okResponse());
    resolve(client, jsonResponse(invalid("resolve-response-hospital-echo-mismatch.json")));
    resolve(client, jsonResponse(tooDeep()));

    List<Counter> statusCounters = List.copyOf(meters.find(STATUS_COUNT).counters());
    List<Counter> rejectedCounters = List.copyOf(meters.find(REJECTED_COUNT).counters());
    assertThat(statusCounters).as("status series were counted").isNotEmpty();
    assertThat(rejectedCounters).as("rejected series were counted").isNotEmpty();

    for (Counter counter : statusCounters) {
      Map<String, String> tags = tagMap(counter);
      assertThat(tags.keySet()).containsExactlyInAnyOrder("adapter", "owner", "status");
      assertThat(tags.get("adapter")).isEqualTo(ADAPTER_ID);
      assertThat(tags.get("owner")).isEqualTo(OWNER);
      assertThat(tags.get("status")).isIn(withUnknown(CONTRACT_STATUSES));
    }
    for (Counter counter : rejectedCounters) {
      Map<String, String> tags = tagMap(counter);
      assertThat(tags.keySet()).containsExactlyInAnyOrder("adapter", "owner", "check");
      assertThat(tags.get("adapter")).isEqualTo(ADAPTER_ID);
      assertThat(tags.get("owner")).isEqualTo(OWNER);
      assertThat(tags.get("check")).isIn(CHECKS);
    }

    // Nothing the request or the intent carries is a label, on any meter of the registry.
    Set<String> unbounded =
        Set.of(
            REQUEST_EXAMPLE.get("requestId").asString(),
            REQUEST_EXAMPLE.get("correlationId").asString(),
            REQUEST_EXAMPLE.get("intentId").asString(),
            REQUEST_EXAMPLE.get("intentVersion").asString(),
            REQUEST_EXAMPLE.at("/intentSpecification/id").asString(),
            REQUEST_EXAMPLE.at("/intentSpecification/version").asString(),
            SPEC_KEY);
    assertThat(allTagValues(meters)).doesNotContainAnyElementsOf(unbounded);
    for (Meter meter : meters.getMeters()) {
      for (Tag tag : meter.getId().getTags()) {
        assertThat(tag.getKey()).doesNotContainIgnoringCase("tenant");
        assertThat(tag.getValue()).doesNotContainIgnoringCase("tenant");
      }
    }
  }

  // ---- no response, no count ----

  @Test
  void noMetricWhenNoCallIsMade_noBinding_noToken() {
    // No binding for the spec key: fails closed with no call.
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    AdapterOutcome unbound =
        client(Tokens.available(), meters).resolve("no-such-spec-key", inputs(REQUEST_ID));
    assertThat(unbound).isInstanceOf(FailedClosed.class);

    // No token: no request is sent, and the unavailable outcome has no response behind it.
    adapter.resetAll();
    AdapterOutcome noToken =
        client(Tokens.unavailable(), meters).resolve(SPEC_KEY, inputs(REQUEST_ID));
    assertThat(noToken).isInstanceOf(Unavailable.class);

    adapter.verify(0, anyRequestedFor(anyUrl()));
    assertThat(series(meters, STATUS_COUNT)).isEmpty();
    assertThat(series(meters, REJECTED_COUNT)).isEmpty();
  }

  @Test
  void httpFailureWithoutAContractResponse_countedInNeitherCounter() {
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    IntelligenceAdapterClient client = client(Tokens.available(), meters);

    // 5xx has no contract status: three attempts, no status count. Other 4xx: one attempt.
    AdapterOutcome busy = resolve(client, aResponse().withStatus(503));
    AdapterOutcome unauthorised = resolve(client, aResponse().withStatus(401));

    assertThat(busy).isInstanceOf(Unavailable.class);
    assertThat(unauthorised).isInstanceOf(FailedClosed.class);
    assertThat(series(meters, STATUS_COUNT)).isEmpty();
    assertThat(series(meters, REJECTED_COUNT)).isEmpty();
  }

  // ---- fixtures ----

  private static IntelligenceAdapterClient client(Tokens tokens, MeterRegistry meters) {
    return new IntelligenceAdapterClient(
        new AdapterBindingRegistry(
            AdapterClientFixtures.properties(
                ADAPTER_ID, OWNER, adapter.baseUrl() + ENDPOINT_PATH, Duration.ofSeconds(10))),
        tokens,
        new ResolveRequestBuilder(),
        new AdapterResponseReader(SizeSeam.PASS_THROUGH),
        new ResolveResponseValidator(),
        meters);
  }

  /**
   * One resolve of the hospital request; the stub serves the responses in order, one per attempt.
   */
  private static AdapterOutcome resolve(
      IntelligenceAdapterClient client, ResponseDefinitionBuilder... responses) {
    adapter.resetAll();
    AdapterClientFixtures.serveInOrder(adapter, responses);
    return client.resolve(SPEC_KEY, inputs(REQUEST_ID));
  }

  private static ResponseDefinitionBuilder okResponse() {
    return jsonResponse(valid("resolve-response-hospital.json"));
  }

  /**
   * An answer at once whose requestId echoes the request's (the client sends a new id each time).
   */
  private static ResponseDefinitionBuilder jsonResponse(byte[] body) {
    return aResponse()
        .withStatus(200)
        .withHeader("Content-Type", "application/json")
        .withBody(body)
        .withTransformers(AdapterClientFixtures.ECHO_REQUEST_ID);
  }

  /** The contract's hospital answer with only its envelope status changed. */
  private static byte[] hospitalWithStatus(String status) {
    ObjectNode body =
        (ObjectNode)
            ContractFiles.read(ContractFiles.VALID.resolve("resolve-response-hospital.json"));
    body.put("status", status);
    return ContractFiles.MAPPER.writeValueAsBytes(body);
  }

  /** A body 65 levels deep, one more than the contract allows (section 8). */
  private static byte[] tooDeep() {
    return ("[".repeat(65) + "]".repeat(65)).getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] valid(String example) {
    return bytesOf(ContractFiles.VALID.resolve(example));
  }

  private static byte[] invalid(String example) {
    return bytesOf(ContractFiles.INVALID.resolve(example));
  }

  private static byte[] bytesOf(Path file) {
    try {
      return Files.readAllBytes(file);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + file, e);
    }
  }

  private static Map<String, String> statusTags(String status) {
    return Map.of("adapter", ADAPTER_ID, "owner", OWNER, "status", status);
  }

  private static Map<String, String> rejectedTags(String check) {
    return Map.of("adapter", ADAPTER_ID, "owner", OWNER, "check", check);
  }

  /** Every series of the named counter: its tags and its count. */
  private static Map<Map<String, String>, Double> series(MeterRegistry meters, String name) {
    Map<Map<String, String>, Double> out = new HashMap<>();
    for (Counter counter : meters.find(name).counters()) {
      out.put(tagMap(counter), counter.count());
    }
    return out;
  }

  private static Map<String, String> tagMap(Counter counter) {
    Map<String, String> tags = new HashMap<>();
    counter.getId().getTags().forEach(tag -> tags.put(tag.getKey(), tag.getValue()));
    return tags;
  }

  private static Set<String> allTagValues(MeterRegistry meters) {
    Set<String> values = new HashSet<>();
    for (Meter meter : meters.getMeters()) {
      meter.getId().getTags().forEach(tag -> values.add(tag.getValue()));
    }
    return values;
  }

  private static Set<String> withUnknown(Set<String> statuses) {
    Set<String> all = new HashSet<>(statuses);
    all.add("unknown");
    return all;
  }
}

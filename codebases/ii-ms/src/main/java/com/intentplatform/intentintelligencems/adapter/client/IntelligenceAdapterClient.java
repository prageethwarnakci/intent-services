package com.intentplatform.intentintelligencems.adapter.client;

import com.intentplatform.intentintelligencems.adapter.binding.AdapterBinding;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingRegistry;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingRegistry.Selection;
import com.intentplatform.intentintelligencems.adapter.client.AdapterResponseReader.ResponseRejectedException;
import com.intentplatform.intentintelligencems.adapter.client.ResolveRequestBuilder.Inputs;
import com.intentplatform.intentintelligencems.adapter.client.ResolveResponseValidator.Verdict;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * One resolve call to the intelligence adapter bound to the spec key's major track (contract
 * section 4), with the retry policy of plan B13 and one deadline per attempt (plan B12, design S1).
 *
 * <p>Transport: the JDK HTTP client over HTTP/1.1 with the body as a stream, because closing that
 * stream at the deadline ends the read and closes the connection at once, which a read timeout that
 * restarts on every chunk cannot do. Redirects are not followed. The call goes to the binding's
 * endpoint with {@code /knowledge} appended to its raw path; the raw query is kept, so percent
 * encoded characters reach the adapter exactly as configured.
 *
 * <p>Deadline: each attempt starts one monotonic deadline, the binding's request timeout, that
 * covers the service token ask, building the request, the connection, the headers, the full decoded
 * read, the depth check, parsing and validation. The attempt's work runs on a virtual thread of its
 * own while the calling thread waits for it for the time left. When the deadline falls first, the
 * calling thread abandons the exchange, interrupts the worker and stops waiting, so a slow token
 * provider, reader or validator never holds it past the deadline. Such an attempt, and any attempt
 * that ends past the deadline, is a timeout whatever it had read: it is retried and counted in
 * neither counter.
 *
 * <p>Abandonment: every attempt that does not finish normally, whether at the deadline seen by
 * either thread, on an interrupt, a connection failure or an unexpected failure, abandons its
 * exchange once: the exchange in flight is cancelled, a response that arrives later is closed and
 * an open body stream is closed, so the client itself closes the connection at once. The worker and
 * the calling thread share the exchange without a lock, so the calling thread never waits for a
 * worker that is building or sending a request.
 *
 * <p>Late results: the worker only reports what it found. The calling thread alone acts on that
 * finding, raising the counters and choosing the outcome, and only for the attempt it is still
 * waiting for, so an abandoned attempt that completes later changes nothing.
 *
 * <p>Retry (Resilience4j, design S5): three attempts, waiting 0.5 s then 1 s, on a timeout, a
 * connection failure, an unexpected failure inside the attempt, {@code 429}, {@code 5xx}, an {@code
 * unavailable} or unknown status, and no usable service token; {@code Retry-After} is not read. Any
 * other HTTP status and any rejected response fail closed at once. Exhausted attempts give {@link
 * AdapterOutcome.Unavailable}.
 *
 * <p>Service token: a token is used only when it is a plain token of visible ASCII with no space,
 * so it is safe in a header as it is; anything else is treated as no token. An unexpected failure
 * inside an attempt is reported by its exception class name only: no exception message, token or
 * body is returned, logged or used as a label.
 *
 * <p>Request id: every resolve creates a new random {@code requestId}, whatever the inputs carry
 * (plan B9), and sends it, with the same body, unchanged on every attempt of that resolve.
 *
 * <p>Interrupt: an interrupt of the calling thread during an attempt or a wait between attempts
 * cancels the exchange, stops further attempts and gives {@link AdapterOutcome.Unavailable} with
 * the detail {@code interrupted}; the interrupt flag stays set and nothing is thrown.
 *
 * <p>Counters: {@code ii_ms_kp_status_count} (adapter, owner, status) rises for every attempt whose
 * response passed the reader and the validator, with the envelope status when the contract defines
 * it and {@code unknown} otherwise; {@code ii_ms_kp_response_rejected_count} (adapter, owner,
 * check) rises for every response the reader or the validator rejected, with the rule as the check.
 * The labels are bounded: nothing of the request, the intent or the tenant becomes a label.
 *
 * <p>One instance serves concurrent resolves: nothing of a call is kept between calls.
 */
public final class IntelligenceAdapterClient {

  static final String STATUS_COUNT = "ii_ms_kp_status_count";
  static final String REJECTED_COUNT = "ii_ms_kp_response_rejected_count";

  private static final Set<String> CONTRACT_STATUSES =
      Set.of(
          "ok",
          "unavailable",
          "stale",
          "not-found",
          "ambiguous",
          "needs-enrichment",
          "partial",
          "pending");
  private static final String UNKNOWN_STATUS = "unknown";

  private static final int ATTEMPTS = 3;
  private static final Duration FIRST_WAIT = Duration.ofMillis(500);
  private static final double WAIT_MULTIPLIER = 2.0;

  private static final String KNOWLEDGE_RESOURCE = "/knowledge";
  private static final String AUDIENCE_PREFIX = "adapter.";
  private static final String LOCATION_KIND = "location";
  private static final char FIRST_TOKEN_CHAR = 0x21;
  private static final char LAST_TOKEN_CHAR = 0x7E;

  private static final String INTERRUPTED = "interrupted";
  private static final Again TIMEOUT = new Again("timeout");
  private static final Again CONNECTION_FAILURE = new Again("connection failure");
  private static final Again NO_TOKEN = new Again("no service token");
  private static final Done INTERRUPTED_ATTEMPT =
      new Done(new AdapterOutcome.Unavailable(INTERRUPTED));

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  /**
   * One virtual thread per attempt, so that the calling thread can stop waiting at the deadline.
   */
  private static final ThreadFactory WORKERS =
      Thread.ofVirtual().name("adapter-attempt-", 0).factory();

  private final AdapterBindingRegistry registry;
  private final ServiceTokenProvider tokens;
  private final ResolveRequestBuilder requestBuilder;
  private final AdapterResponseReader responseReader;
  private final ResolveResponseValidator validator;
  private final MeterRegistry meters;
  private final Retry retry;

  /** One HTTP client per connect timeout: the connect timeout is a property of the client. */
  private final Map<Duration, HttpClient> httpClients = new ConcurrentHashMap<>();

  public IntelligenceAdapterClient(
      AdapterBindingRegistry registry,
      ServiceTokenProvider tokens,
      ResolveRequestBuilder requestBuilder,
      AdapterResponseReader responseReader,
      ResolveResponseValidator validator,
      MeterRegistry meters) {
    this.registry = Objects.requireNonNull(registry, "registry");
    this.tokens = Objects.requireNonNull(tokens, "tokens");
    this.requestBuilder = Objects.requireNonNull(requestBuilder, "requestBuilder");
    this.responseReader = Objects.requireNonNull(responseReader, "responseReader");
    this.validator = Objects.requireNonNull(validator, "validator");
    this.meters = Objects.requireNonNull(meters, "meters");
    this.retry = Retry.of("intelligence-adapter", retryConfig());
  }

  /**
   * Selects the binding, builds the request, calls, reads, validates and maps the outcome. Every
   * resolve creates its own new requestId, ignoring the one in the inputs, and repeats it on
   * retries. No binding, or a binding that fails closed, gives its reason with no call. An
   * interrupt gives {@code Unavailable("interrupted")} with the interrupt flag kept.
   */
  public AdapterOutcome resolve(String specKey, Inputs inputs) {
    return switch (registry.select(specKey, inputs.specificationVersion())) {
      case Selection.FailedClosed failed ->
          new AdapterOutcome.FailedClosed(failed.reasonCode(), failed.rule());
      case Selection.Bound bound -> resolveWith(bound.binding(), withNewRequestId(inputs));
    };
  }

  private AdapterOutcome resolveWith(AdapterBinding binding, Inputs inputs) {
    ObjectNode request = requestBuilder.build(binding, inputs);
    byte[] body = MAPPER.writeValueAsBytes(request);
    boolean locationRequest = asksForLocation(request);
    Attempt last;
    try {
      last = retry.executeSupplier(() -> attempt(binding, request, body, locationRequest));
    } catch (CancellationException e) {
      // The retry library ends a wait between attempts this way when the thread is interrupted.
      Thread.currentThread().interrupt();
      return new AdapterOutcome.Unavailable(INTERRUPTED);
    }
    return switch (last) {
      case Done done -> done.outcome();
      case Again again -> new AdapterOutcome.Unavailable(again.reason());
    };
  }

  /**
   * One attempt under its own deadline: the work runs on a worker, the calling thread waits for it
   * for the time left and alone acts on what it found.
   */
  private Attempt attempt(
      AdapterBinding binding, JsonNode request, byte[] body, boolean locationRequest) {
    if (Thread.currentThread().isInterrupted()) {
      return INTERRUPTED_ATTEMPT;
    }
    long deadline = System.nanoTime() + binding.requestTimeout().toNanos();
    Exchange exchange = new Exchange();
    CompletableFuture<Finding> found = new CompletableFuture<>();
    Thread worker =
        WORKERS.newThread(
            () -> {
              try {
                found.complete(work(binding, request, body, locationRequest, deadline, exchange));
              } catch (Error error) {
                found.completeExceptionally(error);
              }
            });
    worker.start();

    Finding finding;
    try {
      finding = found.get(remaining(deadline), TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      exchange.abandon();
      worker.interrupt();
      return TIMEOUT;
    } catch (InterruptedException e) {
      exchange.abandon();
      worker.interrupt();
      Thread.currentThread().interrupt();
      return INTERRUPTED_ATTEMPT;
    } catch (ExecutionException e) {
      // Only an Error reaches here: every other failure of the work is already a finding.
      exchange.abandon();
      Throwable cause = e.getCause();
      if (cause instanceof Error error) {
        throw error;
      }
      return failed(cause);
    }
    if (pastDeadline(deadline)) {
      exchange.abandon();
      return TIMEOUT;
    }
    return settle(binding, finding);
  }

  /** The attempt's work, on its worker: what it found, for the calling thread to act on. */
  private Finding work(
      AdapterBinding binding,
      JsonNode request,
      byte[] body,
      boolean locationRequest,
      long deadline,
      Exchange exchange) {
    try {
      Optional<String> token =
          tokens
              .tokenFor(AUDIENCE_PREFIX + binding.adapterId())
              .filter(IntelligenceAdapterClient::isPlainToken);
      if (token.isEmpty()) {
        return new Finished(NO_TOKEN);
      }
      if (exchange.isAbandoned()) {
        return new Finished(TIMEOUT);
      }
      HttpRequest httpRequest =
          HttpRequest.newBuilder(knowledgeUri(binding.endpoint()))
              .header("Authorization", "Bearer " + token.get())
              .header("Accept-Encoding", "gzip")
              .header("Content-Type", "application/json")
              .POST(BodyPublishers.ofByteArray(body))
              .build();

      CompletableFuture<HttpResponse<InputStream>> sent =
          httpClient(binding).sendAsync(httpRequest, BodyHandlers.ofInputStream());
      if (!exchange.sending(sent)) {
        return new Finished(TIMEOUT);
      }
      HttpResponse<InputStream> response;
      try {
        response = sent.get(remaining(deadline), TimeUnit.NANOSECONDS);
      } catch (TimeoutException | CancellationException e) {
        exchange.abandon();
        return new Finished(TIMEOUT);
      } catch (InterruptedException e) {
        exchange.abandon();
        Thread.currentThread().interrupt();
        return new Finished(TIMEOUT);
      } catch (ExecutionException e) {
        exchange.abandon();
        return new Finished(pastDeadline(deadline) ? TIMEOUT : CONNECTION_FAILURE);
      }

      InputStream stream = response.body();
      if (!exchange.open(stream)) {
        return new Finished(TIMEOUT);
      }
      try {
        return judge(request, response, stream, locationRequest);
      } catch (UncheckedIOException e) {
        exchange.abandon();
        return new Finished(pastDeadline(deadline) ? TIMEOUT : CONNECTION_FAILURE);
      } finally {
        closeQuietly(stream);
      }
    } catch (RuntimeException e) {
      exchange.abandon();
      return new Finished(failed(e));
    }
  }

  /**
   * Judges a response whose headers arrived: reads, checks and validates it, counting nothing. A
   * read that fails is left to the caller, which abandons the exchange.
   */
  private Finding judge(
      JsonNode request,
      HttpResponse<InputStream> response,
      InputStream stream,
      boolean locationRequest) {
    int status = response.statusCode();
    if (status == 429 || status >= 500) {
      return new Finished(new Again("HTTP status " + status));
    }
    if (status != 200) {
      return new Finished(
          new Done(
              new AdapterOutcome.FailedClosed(
                  AdapterBindingRegistry.KNOWLEDGE_LOOKUP_ERROR, "HTTP_STATUS_" + status)));
    }
    try {
      JsonNode answer = responseReader.read(stream, contentEncoding(response));
      Verdict verdict = validator.validate(request, answer);
      return verdict.accepted()
          ? new Accepted(statusLabel(answer), AdapterOutcome.from(answer, locationRequest))
          : new Rejected(verdict.rule());
    } catch (ResponseRejectedException e) {
      return new Rejected(e.rule());
    }
  }

  /**
   * Acts on the finding of the attempt the calling thread still waits for: the only place where a
   * counter rises.
   */
  private Attempt settle(AdapterBinding binding, Finding finding) {
    return switch (finding) {
      case Finished finished -> finished.attempt();
      case Rejected rejected -> {
        count(REJECTED_COUNT, binding, "check", rejected.rule());
        yield new Done(
            new AdapterOutcome.FailedClosed(
                AdapterBindingRegistry.KNOWLEDGE_LOOKUP_ERROR, rejected.rule()));
      }
      case Accepted accepted -> {
        count(STATUS_COUNT, binding, "status", accepted.status());
        yield accepted.outcome() instanceof AdapterOutcome.Unavailable unavailable
            ? new Again(unavailable.detail())
            : new Done(accepted.outcome());
      }
    };
  }

  private HttpClient httpClient(AdapterBinding binding) {
    return httpClients.computeIfAbsent(
        binding.connectTimeout(),
        connectTimeout ->
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
  }

  private void count(String name, AdapterBinding binding, String key, String value) {
    Counter.builder(name)
        .tag("adapter", binding.adapterId())
        .tag("owner", binding.owner())
        .tag(key, value)
        .register(meters)
        .increment();
  }

  /** A failed attempt that names only the exception's class: its message may carry a secret. */
  private static Again failed(Throwable error) {
    return new Again(error.getClass().getName());
  }

  /** A token is usable only as visible ASCII with no space, so that it is safe in a header. */
  private static boolean isPlainToken(String token) {
    return !token.isEmpty()
        && token.chars().allMatch(c -> c >= FIRST_TOKEN_CHAR && c <= LAST_TOKEN_CHAR);
  }

  /**
   * The endpoint with {@code /knowledge} appended to its raw path and its raw query kept. The raw
   * components are joined as they are, because the URI constructors that take components decode
   * nothing but quote every {@code %}: a percent-encoded character stays encoded exactly once.
   */
  private static URI knowledgeUri(URI endpoint) {
    StringBuilder target =
        new StringBuilder()
            .append(endpoint.getScheme())
            .append("://")
            .append(endpoint.getRawAuthority())
            .append(endpoint.getRawPath())
            .append(KNOWLEDGE_RESOURCE);
    String rawQuery = endpoint.getRawQuery();
    if (rawQuery != null) {
      target.append('?').append(rawQuery);
    }
    return URI.create(target.toString());
  }

  /** The envelope status when the contract defines it, else {@code unknown}: a bounded label. */
  private static String statusLabel(JsonNode answer) {
    JsonNode status = answer.path("status");
    return status.isString() && CONTRACT_STATUSES.contains(status.stringValue())
        ? status.stringValue()
        : UNKNOWN_STATUS;
  }

  /** True when the request's scope names a location entity (contract section 5, not-found). */
  private static boolean asksForLocation(JsonNode request) {
    for (JsonNode entity : request.path("scope").path("entities")) {
      JsonNode kind = entity.path("kind");
      if (kind.isString() && LOCATION_KIND.equals(kind.stringValue())) {
        return true;
      }
    }
    return false;
  }

  /** Every Content-Encoding value, so that a list across several headers is seen whole. */
  private static String contentEncoding(HttpResponse<?> response) {
    List<String> values = response.headers().allValues("Content-Encoding");
    return values.isEmpty() ? null : String.join(", ", values);
  }

  /** The inputs with a new random requestId: one per resolve, whatever the caller gave. */
  private static Inputs withNewRequestId(Inputs inputs) {
    return new Inputs(
        UUID.randomUUID().toString(),
        inputs.correlationId(),
        inputs.specKey(),
        inputs.specificationId(),
        inputs.specificationVersion(),
        inputs.intentId(),
        inputs.intentVersion(),
        inputs.purpose(),
        inputs.knowledgeRequired(),
        inputs.freshness(),
        inputs.scope(),
        inputs.context());
  }

  private static long remaining(long deadline) {
    return deadline - System.nanoTime();
  }

  private static boolean pastDeadline(long deadline) {
    return remaining(deadline) <= 0;
  }

  private static void closeQuietly(InputStream stream) {
    try {
      stream.close();
    } catch (IOException ignored) {
      // The attempt is already decided; a failed close changes nothing.
    }
  }

  private static RetryConfig retryConfig() {
    return RetryConfig.<Attempt>custom()
        .maxAttempts(ATTEMPTS)
        .intervalFunction(IntervalFunction.ofExponentialBackoff(FIRST_WAIT, WAIT_MULTIPLIER))
        .retryOnResult(attempt -> attempt instanceof Again)
        .retryOnException(error -> false)
        .failAfterMaxAttempts(false)
        .build();
  }

  /**
   * The exchange of one attempt, shared by its worker and the calling thread without a lock, so
   * neither ever waits for the other.
   *
   * <p>Guarantees: {@link #abandon()} does its work once, whichever thread calls it first, and
   * every later call returns at once. It cancels the exchange in flight, closes a response that
   * arrives later and closes an open body stream, which closes the connection. The worker registers
   * the exchange and the body stream before it reads the abandoned flag, and {@code abandon()} sets
   * the flag before it reads what is registered; so an exchange or a stream registered at the
   * moment of abandonment is closed by one side or by both, never by neither. Cancelling and
   * closing twice is harmless. The worker sends no request once it has seen the flag; a request
   * sent in the instant the flag is set is cancelled as soon as it is registered.
   */
  private static final class Exchange {
    private final AtomicBoolean abandoned = new AtomicBoolean();
    private final AtomicReference<CompletableFuture<HttpResponse<InputStream>>> sent =
        new AtomicReference<>();
    private final AtomicReference<InputStream> body = new AtomicReference<>();

    boolean isAbandoned() {
      return abandoned.get();
    }

    /** Registers the exchange in flight; false, with the exchange cancelled, when abandoned. */
    boolean sending(CompletableFuture<HttpResponse<InputStream>> inFlight) {
      sent.set(inFlight);
      if (abandoned.get()) {
        cancel(inFlight);
        return false;
      }
      return true;
    }

    /** Registers the body stream; false, with the stream closed, when abandoned. */
    boolean open(InputStream stream) {
      body.set(stream);
      if (abandoned.get()) {
        closeQuietly(stream);
        return false;
      }
      return true;
    }

    void abandon() {
      if (!abandoned.compareAndSet(false, true)) {
        return;
      }
      CompletableFuture<HttpResponse<InputStream>> inFlight = sent.get();
      if (inFlight != null) {
        cancel(inFlight);
      }
      InputStream stream = body.get();
      if (stream != null) {
        closeQuietly(stream);
      }
    }

    /** Cancels the exchange; a response that has arrived, or still arrives, is closed. */
    private static void cancel(CompletableFuture<HttpResponse<InputStream>> inFlight) {
      inFlight.cancel(true);
      inFlight.thenAccept(late -> closeQuietly(late.body()));
    }
  }

  /** What one attempt ended with: an outcome to return, or a reason to try again. */
  private sealed interface Attempt permits Done, Again {}

  private record Done(AdapterOutcome outcome) implements Attempt {}

  private record Again(String reason) implements Attempt {}

  /** What an attempt's worker found; only the calling thread acts on it. */
  private sealed interface Finding permits Finished, Accepted, Rejected {}

  /** The attempt is decided without a response to count. */
  private record Finished(Attempt attempt) implements Finding {}

  /** A response the reader and the validator passed, with its status label and its outcome. */
  private record Accepted(String status, AdapterOutcome outcome) implements Finding {}

  /** A response the reader or the validator rejected, with the rule. */
  private record Rejected(String rule) implements Finding {}
}

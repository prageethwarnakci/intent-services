package com.intentplatform.intentcontrollerms.functional.support;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentcontrollerms.persistence.IntentLifecycleStatus;
import com.intentplatform.intentcontrollerms.persistence.IntentRecord;
import com.intentplatform.intentcontrollerms.persistence.IntentRecordRepository;
import com.intentplatform.intentcontrollerms.persistence.IntentReportRecord;
import com.intentplatform.intentcontrollerms.persistence.IntentReportRecordRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;

/**
 * Shared scaffolding for the IC MS Redis read-cache functional tests (OpenSpec {@code
 * cache-refresh-at-lifecycle}, ic-ms task 2.2).
 *
 * <p>Each concrete subclass boots the real application with the read cache pointed at its own
 * {@link FakeRedisServer}, so the real Lettuce and Spring Data Redis stack talks to a Redis the
 * test can inspect and break. Nothing here names a class that the cache move creates: the cache is
 * observed only through HTTP responses, the fake Redis command log and stored keys, and the {@link
 * CircuitBreakerRegistry} entry named {@value #BREAKER_NAME}. That keeps every test compiling
 * against today's code, so the tests fail on an assertion until the behaviour exists.
 *
 * <p>Rows are seeded through the repositories (as the existing functional tests do) and changed
 * behind the service's back with {@link JdbcTemplate}, so a read that is served from the cache is
 * distinguishable from one served from the database.
 */
@ContextConfiguration(initializers = MainApplicationYamlResilience4jInitializer.class)
public abstract class RedisCacheFunctionalTestBase extends FunctionalWireMockSupport {

  /** The governed ADR-001 instance name for the Redis cache dependency. */
  public static final String BREAKER_NAME = "ic-ms-redis-cache";

  public static final String SINGLE_CACHE = "ic-ms-single-resource";
  public static final String LIST_CACHE = "ic-ms-list";

  /** Key fragments for the two cache names under the default namespace {@code intent}. */
  public static final String SINGLE_KEYS = "intent:" + SINGLE_CACHE + "::";

  public static final String LIST_KEYS = "intent:" + LIST_CACHE + "::";

  protected static final String INTENT_BASE = "/intentManagement/v5/intent";

  /** Properties every Redis functional test needs to put the read cache on the fake Redis. */
  protected static final String[] REDIS_ENABLED_PROPERTIES = {
    "intent.external.redis.enabled=true",
    "intent.external.redis.host=127.0.0.1",
    "intent.external.redis.namespace=intent",
    "intent.external.redis.connect-timeout=500ms",
    "intent.external.redis.command-timeout=200ms"
  };

  @Autowired protected TestRestTemplate restTemplate;
  @Autowired protected CircuitBreakerRegistry breakerRegistry;
  @Autowired protected IntentRecordRepository intentRepository;
  @Autowired protected IntentReportRecordRepository reportRepository;
  @Autowired protected JdbcTemplate jdbcTemplate;
  @Autowired protected MeterRegistry meterRegistry;

  protected static final ObjectMapper JSON = new ObjectMapper();

  /** Cache key fragments of the entries the tests look for. */
  protected static final String INTENT_LIST_KEYS = LIST_KEYS + "intent-list:";

  protected static final String REPORT_LIST_KEYS = LIST_KEYS + "intent-report-list:";

  private CapturingAppender logAppender;

  /** The fake Redis this subclass's application context is configured to use. */
  protected abstract FakeRedisServer redis();

  @BeforeEach
  void resetBreakerRedisAndLogCapture() {
    // Breaker first: whatever a state change might do to the cache, the Redis history is wiped
    // afterwards so every test measures from a clean slate.
    breakerRegistry.find(BREAKER_NAME).ifPresent(CircuitBreaker::reset);
    redis().reset();
    logAppender = new CapturingAppender();
    logAppender.start();
    rootLogger().addAppender(logAppender);
  }

  @AfterEach
  void detachLogCapture() {
    if (logAppender != null) {
      rootLogger().detachAppender(logAppender);
      logAppender = null;
    }
    redis().setMode(FakeRedisServer.Mode.HEALTHY);
  }

  // ---- breaker access -------------------------------------------------------------------------

  protected Optional<CircuitBreaker> redisBreaker() {
    return breakerRegistry.find(BREAKER_NAME);
  }

  protected boolean redisBreakerIs(CircuitBreaker.State state) {
    return redisBreaker().map(breaker -> breaker.getState() == state).orElse(false);
  }

  // ---- seeding and changing rows --------------------------------------------------------------

  protected String uniqueId(String prefix) {
    return prefix + "-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
  }

  /** Seeds an intent whose body holds {@code name} and a {@code description} no test projects. */
  protected String seedIntent(String prefix, String name) {
    String id = uniqueId(prefix);
    intentRepository.save(
        new IntentRecord(
            id, IntentLifecycleStatus.ACTIVE, false, "seed", "ispec-1", intentBody(id, name)));
    return id;
  }

  protected String seedReport(String intentId) {
    String reportId = "IR-" + intentId + "-001";
    reportRepository.save(new IntentReportRecord(reportId, intentId, "{\"summary\":\"first\"}"));
    return reportId;
  }

  /** Changes the persisted intent without going through the service (so no cache work runs). */
  protected void changeIntentNameInDatabase(String intentId, String newName) {
    jdbcTemplate.update(
        "update intent set resource_body = ? where id = ?",
        intentBody(intentId, newName),
        intentId);
  }

  private static String intentBody(String id, String name) {
    return "{\"id\":\""
        + id
        + "\",\"name\":\""
        + name
        + "\",\"description\":\"description-not-in-any-projection\"}";
  }

  // ---- HTTP helpers ---------------------------------------------------------------------------

  protected ResponseEntity<String> get(String path, String token) {
    return get(path, token, false);
  }

  protected ResponseEntity<String> get(String path, String token, boolean noCache) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    headers.setAccept(java.util.List.of(MediaType.APPLICATION_JSON));
    if (noCache) {
      headers.set(HttpHeaders.CACHE_CONTROL, "no-cache");
    }
    return restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
  }

  protected ResponseEntity<String> get(String path) {
    return get(path, FunctionalTestJwtSupport.devopsToken());
  }

  /** Creates a draft over HTTP and returns its id. */
  protected String createDraftOverHttp() throws Exception {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    ResponseEntity<String> response =
        restTemplate.exchange(
            INTENT_BASE,
            HttpMethod.POST,
            new HttpEntity<>(
                "{\"name\":\"Cache move intent\",\"humanExpression\":\"A cache move intent.\","
                    + "\"submit\":false,\"@type\":\"Intent\","
                    + "\"@baseType\":\"Entity\"}",
                headers),
            String.class);
    return new com.fasterxml.jackson.databind.ObjectMapper()
        .readTree(response.getBody())
        .path("id")
        .asText();
  }

  /** Terminates the intent over HTTP (DELETE with the current ETag) and returns the response. */
  protected ResponseEntity<String> terminateOverHttp(String intentId) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, intentRepository.findById(intentId).orElseThrow().getEtag());
    return restTemplate.exchange(
        INTENT_BASE + "/" + intentId, HttpMethod.DELETE, new HttpEntity<>(headers), String.class);
  }

  // ---- fake Redis observation -----------------------------------------------------------------

  /** Waits (briefly) for a key containing the fragment, for writes that complete asynchronously. */
  protected boolean awaitKeyContaining(String fragment) {
    try {
      Awaitility.await()
          .atMost(Duration.ofSeconds(2))
          .pollInterval(Duration.ofMillis(10))
          .until(() -> !redis().keysContaining(fragment).isEmpty());
      return true;
    } catch (org.awaitility.core.ConditionTimeoutException timeout) {
      return false;
    }
  }

  protected long writeCommandCount() {
    return redis().dataCommandNames().stream()
        .filter(name -> name.equals("SET") || name.equals("PSETEX") || name.equals("SETEX"))
        .count();
  }

  // ---- cache keys and stored entries ----------------------------------------------------------

  protected static String intentKey(String intentId) {
    return SINGLE_KEYS + "intent:" + intentId;
  }

  protected static String reportKey(String intentId, String reportId) {
    return SINGLE_KEYS + "intent-report:" + intentId + "/" + reportId;
  }

  /** Whether the fake Redis holds exactly this key. */
  protected boolean hasKey(String key) {
    return redis().keysContaining(key).contains(key);
  }

  /** The {@code body} of the entry stored under exactly this key, or null when there is none. */
  protected JsonNode entryBody(String key) {
    if (!hasKey(key)) {
      return null;
    }
    try {
      return JSON.readTree(storedValue(key)).path("body");
    } catch (java.io.IOException exception) {
      throw new IllegalStateException("Entry " + key + " is not JSON", exception);
    }
  }

  protected static JsonNode json(ResponseEntity<String> response) {
    try {
      return JSON.readTree(response.getBody());
    } catch (java.io.IOException exception) {
      throw new IllegalStateException(
          "Response body is not JSON: " + response.getBody(), exception);
    }
  }

  // ---- lifecycle writes over HTTP -------------------------------------------------------------

  protected static final String SPEC_ID = "ispec-hss-001";
  protected static final String SPEC_KEY = "hospital-surgical-slice-spec";
  protected static final String EXPRESSION_IRI =
      "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0";

  private static final String SUBMISSION_FIELDS =
      "\"intentSpecification\":{\"id\":\""
          + SPEC_ID
          + "\",\"specKey\":\""
          + SPEC_KEY
          + "\"},\"expression\":{\"@type\":\"JsonLdExpression\",\"iri\":\""
          + EXPRESSION_IRI
          + "\",\"expressionValue\":{\"context\":{}}}";

  /** Stubs the ID MS specification lookup that every submission makes. */
  protected void stubSpecification() {
    WIRE_MOCK.stubFor(
        com.github.tomakehurst.wiremock.client.WireMock.get(
                urlPathEqualTo("/intentManagement/v5/intentSpecification/" + SPEC_ID))
            .willReturn(
                okJson(
                    "{\"id\":\""
                        + SPEC_ID
                        + "\",\"version\":\"1.20\",\"lifecycleStatus\":\"ACTIVE\","
                        + "\"expressionSpecification\":{\"iri\":\""
                        + EXPRESSION_IRI
                        + "\"}}")));
  }

  /** Creates an intent with {@code submit: true} (the specification lookup is stubbed). */
  protected ResponseEntity<String> createSubmittedOverHttp() {
    stubSpecification();
    return send(
        INTENT_BASE,
        HttpMethod.POST,
        MediaType.APPLICATION_JSON,
        null,
        "{\"name\":\"Submitted intent\",\"submit\":true," + SUBMISSION_FIELDS + "}");
  }

  /** PUT of the draft with {@code submit: true}. */
  protected ResponseEntity<String> submitByPutOverHttp(String intentId) {
    stubSpecification();
    return send(
        INTENT_BASE + "/" + intentId,
        HttpMethod.PUT,
        MediaType.APPLICATION_JSON,
        currentEtag(intentId),
        "{\"name\":\"Submitted by PUT\",\"submit\":true," + SUBMISSION_FIELDS + "}");
  }

  /** PATCH of the draft with {@code submit: true}. */
  protected ResponseEntity<String> submitByPatchOverHttp(String intentId) {
    stubSpecification();
    return send(
        INTENT_BASE + "/" + intentId,
        HttpMethod.PATCH,
        MediaType.valueOf("application/merge-patch+json"),
        currentEtag(intentId),
        "{\"submit\":true," + SUBMISSION_FIELDS + "}");
  }

  /** PUT of the draft that keeps it a draft and renames it. */
  protected ResponseEntity<String> updateDraftByPutOverHttp(String intentId, String newName) {
    return send(
        INTENT_BASE + "/" + intentId,
        HttpMethod.PUT,
        MediaType.APPLICATION_JSON,
        currentEtag(intentId),
        "{\"name\":\""
            + newName
            + "\",\"humanExpression\":\"A renamed draft.\",\"submit\":false,"
            + "\"@type\":\"Intent\",\"@baseType\":\"Entity\"}");
  }

  /** PATCH of the draft that keeps it a draft and renames it. */
  protected ResponseEntity<String> updateDraftByPatchOverHttp(String intentId, String newName) {
    return send(
        INTENT_BASE + "/" + intentId,
        HttpMethod.PATCH,
        MediaType.valueOf("application/merge-patch+json"),
        currentEtag(intentId),
        "{\"name\":\"" + newName + "\"}");
  }

  private String currentEtag(String intentId) {
    return intentRepository.findById(intentId).orElseThrow().getEtag();
  }

  private ResponseEntity<String> send(
      String path, HttpMethod method, MediaType contentType, String ifMatch, String body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(contentType);
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    if (ifMatch != null) {
      headers.set(HttpHeaders.IF_MATCH, ifMatch);
    }
    return restTemplate.exchange(path, method, new HttpEntity<>(body, headers), String.class);
  }

  /**
   * Breaks the fake Redis in the given way and reads the intent until the {@code ic-ms-redis-cache}
   * breaker reports OPEN, or the attempt budget runs out. It does not assert that the breaker
   * opened, so a test that needs it fails on its own assertion.
   */
  protected void breakRedisUntilBreakerOpens(FakeRedisServer.Mode failureMode, String intentId) {
    redis().setMode(failureMode);
    for (int attempt = 0; attempt < 40 && !redisBreakerIs(CircuitBreaker.State.OPEN); attempt++) {
      get(INTENT_BASE + "/" + intentId);
    }
  }

  // ---- metrics --------------------------------------------------------------------------------

  /** The counter's value, or 0 when it is not registered yet (a baseline before the change). */
  protected double countOrZero(String name) {
    return meterRegistry.find(name).counter() == null
        ? 0
        : meterRegistry.find(name).counter().count();
  }

  /** The counter's value; fails with a plain assertion message when it is not registered. */
  protected double count(String name) {
    io.micrometer.core.instrument.Counter counter = meterRegistry.find(name).counter();
    if (counter == null) {
      throw new AssertionError("counter " + name + " is not registered");
    }
    return counter.count();
  }

  // ---- logging --------------------------------------------------------------------------------

  /** Opaque position in the captured log, for "logged since here" assertions. */
  protected int logMark() {
    return logAppender.events.size();
  }

  /** WARN-and-above events logged since the mark that are about the cache or its breaker. */
  protected List<ILoggingEvent> cacheWarningsSince(int mark) {
    List<ILoggingEvent> snapshot = List.copyOf(logAppender.events);
    return snapshot.subList(mark, snapshot.size()).stream()
        .filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
        .filter(
            event -> {
              String haystack =
                  (event.getLoggerName() + " " + event.getFormattedMessage())
                      .toLowerCase(Locale.ROOT);
              return haystack.contains("cache") || haystack.contains("circuit");
            })
        .toList();
  }

  /** Thread-safe: the service logs from server and scheduler threads while the test reads. */
  private static final class CapturingAppender extends AppenderBase<ILoggingEvent> {
    private final CopyOnWriteArrayList<ILoggingEvent> events = new CopyOnWriteArrayList<>();

    @Override
    protected void append(ILoggingEvent event) {
      events.add(event);
    }
  }

  private static Logger rootLogger() {
    return (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
  }

  // ---- raw client (plants and reads keys without going through the application) ---------------

  protected void plantKey(String key, String value) {
    withRawConnection(
        connection ->
            connection
                .stringCommands()
                .set(key.getBytes(StandardCharsets.UTF_8), value.getBytes(StandardCharsets.UTF_8)));
  }

  protected String storedValue(String key) {
    String[] holder = new String[1];
    withRawConnection(
        connection -> {
          byte[] bytes = connection.stringCommands().get(key.getBytes(StandardCharsets.UTF_8));
          holder[0] = bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
        });
    return holder[0];
  }

  private void withRawConnection(java.util.function.Consumer<RedisConnection> action) {
    LettuceConnectionFactory factory =
        new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", redis().port()));
    factory.afterPropertiesSet();
    try (RedisConnection connection = factory.getConnection()) {
      action.accept(connection);
    } finally {
      factory.destroy();
    }
  }
}

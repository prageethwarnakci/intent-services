package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.intentplatform.intentdefinitionms.functional.support.HeldServicePublicKeySource;
import com.intentplatform.intentdefinitionms.functional.support.ServiceEs256Tokens;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KmsException;
import software.amazon.awssdk.services.kms.model.NotFoundException;

/**
 * The bounds on the public key lookups of a deployed tier (issue 1773; ID-AC-111; ID MS
 * Specification section 3.15, Service JWT): merged concurrent misses, a short and bounded memory of
 * rejected key ids, a timeout on every lookup, the aggregate limits under a flood, and the metrics.
 * The lookup gate sits between the key cache and the key source; the tests drive it through the
 * cache, as the decoder does, over a source they can hold open or over the KMS source with a
 * stubbed SDK client. Time is a clock the test moves, so no test sleeps; the timeout tests wait for
 * a real timeout, set to 100 ms.
 */
class ServiceKeyLookupBoundsTest {

  private static final String CACHE_MISSES = "id_ms_service_jwt_key_cache_miss_count";
  private static final String REJECTED = "id_ms_service_jwt_key_rejected_kid_count";
  private static final String THROTTLED = "id_ms_service_jwt_key_lookup_throttled_count";
  private static final String FAILURES = "id_ms_service_jwt_key_lookup_failure_count";

  private static final Duration SHORT_TIMEOUT = Duration.ofMillis(100);

  private final AtomicLong nanos = new AtomicLong(TimeUnit.HOURS.toNanos(7));
  private final KeyPair pair = ServiceEs256Tokens.newKeyPair();
  private final List<ServiceKeyLookupGate> gates = new ArrayList<>();
  private final ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor();
  private SimpleMeterRegistry registry;
  private ServiceKeyMetrics metrics;
  private HeldServicePublicKeySource held;
  private int kidSequence;

  @BeforeEach
  void setUp() {
    registry = new SimpleMeterRegistry();
    metrics = new ServiceKeyMetrics(registry);
    held = new HeldServicePublicKeySource(nanos::get);
  }

  @AfterEach
  void tearDown() {
    held.release();
    callers.shutdownNow();
    gates.forEach(ServiceKeyLookupGate::close);
  }

  // ---- helpers --------------------------------------------------------------------------------

  private static ServiceJwtProperties settings(
      Duration timeout, int maxConcurrent, int maxPerSecond, Duration ttl, int maxEntries) {
    return new ServiceJwtProperties(
        null, null, timeout, maxConcurrent, maxPerSecond, ttl, maxEntries);
  }

  /** The defaults, with the timeout of {@code timeout}. */
  private static ServiceJwtProperties defaultsWithTimeout(Duration timeout) {
    return settings(timeout, 4, 10, Duration.ofMinutes(5), 1024);
  }

  private ServiceKeyCache cacheOver(ServicePublicKeySource source, ServiceJwtProperties settings) {
    return new ServiceKeyCache(gateOver(source, settings));
  }

  private ServiceKeyLookupGate gateOver(
      ServicePublicKeySource source, ServiceJwtProperties settings) {
    ServiceKeyLookupGate gate = new ServiceKeyLookupGate(source, settings, metrics, nanos::get);
    gates.add(gate);
    return gate;
  }

  private String nextKid() {
    return String.format("mrk-%032x", ++kidSequence);
  }

  private void advance(Duration duration) {
    nanos.addAndGet(duration.toNanos());
  }

  private double count(String name) {
    return registry.get(name).counter().count();
  }

  private static KmsException kms(int status, String code) {
    return (KmsException)
        KmsException.builder()
            .statusCode(status)
            .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).build())
            .message(code)
            .build();
  }

  /** A KMS source over an SDK client whose GetPublicKey always throws {@code failure}. */
  @SuppressWarnings("unchecked")
  private static KmsClient clientThatThrows(RuntimeException failure) {
    KmsClient client = mock(KmsClient.class);
    when(client.getPublicKey(any(Consumer.class))).thenThrow(failure);
    return client;
  }

  @SuppressWarnings("unchecked")
  private static void verifyLookups(KmsClient client, int expected) {
    verify(client, times(expected)).getPublicKey(any(Consumer.class));
  }

  /** Starts {@code count} callers at once, each asking the cache for the key of its kid. */
  private List<Future<Optional<PublicKey>>> askAtOnce(ServiceKeyCache cache, List<String> kids)
      throws InterruptedException {
    CountDownLatch go = new CountDownLatch(1);
    List<Future<Optional<PublicKey>>> answers = new ArrayList<>();
    for (String kid : kids) {
      Callable<Optional<PublicKey>> ask =
          () -> {
            go.await();
            return cache.keyFor(kid);
          };
      answers.add(callers.submit(ask));
    }
    go.countDown();
    return answers;
  }

  /** Waits, without sleeping, until {@code expected} of the answers are in. */
  private static void awaitDone(List<? extends Future<?>> answers, int expected) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (answers.stream().filter(Future::isDone).count() < expected) {
      assertThat(System.nanoTime()).as("answers in time").isLessThan(deadline);
      Thread.yield();
    }
  }

  private static <T> T get(Future<T> answer) throws Exception {
    return answer.get(10, TimeUnit.SECONDS);
  }

  // ---- merged misses --------------------------------------------------------------------------

  @Test
  @DisplayName("Lookup bounds: concurrent misses for one kid make one lookup with one answer")
  void concurrentMissesForOneKidMakeOneLookup() throws Exception {
    String kid = nextKid();
    held.key(kid, pair.getPublic()).holdLookups();
    ServiceKeyCache cache = cacheOver(held, defaultsWithTimeout(Duration.ofSeconds(10)));

    List<Future<Optional<PublicKey>>> answers = askAtOnce(cache, List.of(kid, kid, kid, kid, kid));
    for (int i = 0; i < 15; i++) {
      answers.addAll(askAtOnce(cache, List.of(kid)));
    }
    assertThat(held.awaitStarted(1)).isTrue();
    // Every caller has counted its miss before it joins the lookup; hold until all have, and then
    // until each is waiting on the one lookup, not on a lookup of its own.
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (count(CACHE_MISSES) < 20 && System.nanoTime() < deadline) {
      Thread.yield();
    }
    assertThat(count(CACHE_MISSES)).isEqualTo(20.0);
    assertThat(held.totalCalls()).as("the twenty misses wait on one lookup").isEqualTo(1);
    held.release();

    for (Future<Optional<PublicKey>> answer : answers) {
      assertThat(get(answer)).as("every caller gets the one answer").contains(pair.getPublic());
    }
    assertThat(held.callsFor(kid)).isEqualTo(1);
  }

  @Test
  @DisplayName("Lookup bounds: callers merged into one lookup share its refusal too")
  void mergedCallersShareARefusal() throws Exception {
    String kid = nextKid();
    held.answer(kid, PublicKeyLookup.notRememberable()).holdLookups();
    ServiceKeyLookupGate gate = gateOver(held, defaultsWithTimeout(Duration.ofSeconds(10)));

    CountDownLatch go = new CountDownLatch(1);
    List<Future<PublicKeyLookup>> answers = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      answers.add(
          callers.submit(
              () -> {
                go.await();
                return gate.publicKeyFor(kid);
              }));
    }
    go.countDown();
    assertThat(held.awaitStarted(1)).isTrue();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (count(CACHE_MISSES) < 10 && System.nanoTime() < deadline) {
      Thread.yield();
    }
    held.release();

    for (Future<PublicKeyLookup> answer : answers) {
      assertThat(get(answer).outcome()).isEqualTo(PublicKeyLookup.Outcome.NOT_REMEMBERABLE);
    }
    assertThat(held.callsFor(kid)).isEqualTo(1);
    assertThat(count(FAILURES)).as("one failed lookup, however many waited").isEqualTo(1.0);
  }

  // ---- the memory of rejected kids ------------------------------------------------------------

  @Test
  @DisplayName("Lookup bounds: a kid KMS answers does not exist is remembered briefly")
  void aKidThatKmsAnswersMissingIsRememberedBriefly() {
    KmsClient client = clientThatThrows(NotFoundException.builder().message("no such key").build());
    ServiceKeyCache cache =
        cacheOver(new KmsServicePublicKeySource(client), new ServiceJwtProperties(null));
    String kid = nextKid();

    assertThat(cache.keyFor(kid)).isEmpty();
    advance(Duration.ofMinutes(5).minusNanos(1));
    assertThat(cache.keyFor(kid)).isEmpty();

    verifyLookups(client, 1);
  }

  @Test
  @DisplayName("Lookup bounds: a kid KMS answers may not be read is remembered briefly")
  void aKidThatKmsAnswersUnreadableIsRememberedBriefly() {
    KmsClient client = clientThatThrows(kms(400, "AccessDeniedException"));
    ServiceKeyCache cache =
        cacheOver(new KmsServicePublicKeySource(client), new ServiceJwtProperties(null));
    String kid = nextKid();

    assertThat(cache.keyFor(kid)).isEmpty();
    advance(Duration.ofMinutes(4));
    assertThat(cache.keyFor(kid)).isEmpty();

    verifyLookups(client, 1);
  }

  @Test
  @DisplayName("Lookup bounds: a remembered kid causes no lookup, however often it comes")
  void aRememberedKidCausesNoLookup() {
    ServiceKeyCache cache = cacheOver(held, new ServiceJwtProperties(null));
    String kid = nextKid();

    assertThat(cache.keyFor(kid)).isEmpty();
    for (int i = 0; i < 50; i++) {
      assertThat(cache.keyFor(kid)).isEmpty();
    }

    assertThat(held.callsFor(kid)).isEqualTo(1);
    assertThat(count(THROTTLED)).as("a remembered kid is not a throttled lookup").isZero();
  }

  @Test
  @DisplayName("Lookup bounds: a remembered kid is forgotten after the time to live")
  void aRememberedKidIsForgottenAfterTheTimeToLive() {
    ServiceKeyCache cache = cacheOver(held, new ServiceJwtProperties(null));
    String kid = nextKid();
    assertThat(cache.keyFor(kid)).isEmpty();

    advance(Duration.ofMinutes(5));
    held.key(kid, pair.getPublic());

    assertThat(cache.keyFor(kid)).as("looked up again and now found").contains(pair.getPublic());
    assertThat(held.callsFor(kid)).isEqualTo(2);
  }

  @Test
  @DisplayName("Lookup bounds: the memory of rejected kids holds at most its size, oldest out")
  void theRememberedKidsMemoryIsBounded() {
    ServiceKeyCache cache =
        cacheOver(held, settings(Duration.ofSeconds(2), 4, 1000, Duration.ofMinutes(5), 3));
    String first = nextKid();
    String second = nextKid();
    String third = nextKid();
    String fourth = nextKid();
    for (String kid : List.of(first, second, third, fourth)) {
      assertThat(cache.keyFor(kid)).isEmpty();
    }

    for (String kid : List.of(second, third, fourth)) {
      assertThat(cache.keyFor(kid)).isEmpty();
      assertThat(held.callsFor(kid)).as("still remembered").isEqualTo(1);
    }
    assertThat(cache.keyFor(first)).isEmpty();
    assertThat(held.callsFor(first))
        .as("the oldest was forgotten when the memory was full")
        .isEqualTo(2);
  }

  // ---- refused and not remembered -------------------------------------------------------------

  @Test
  @DisplayName("Lookup bounds: a lookup that times out is refused and not remembered")
  void aTimeoutIsRefusedAndNotRemembered() throws Exception {
    String kid = nextKid();
    held.key(kid, pair.getPublic()).holdLookups();
    ServiceKeyCache cache = cacheOver(held, defaultsWithTimeout(SHORT_TIMEOUT));

    assertThat(cache.keyFor(kid)).isEmpty();
    assertThat(held.awaitFinished(1)).as("the timed-out lookup is given up").isTrue();
    held.release();

    assertThat(cache.keyFor(kid)).as("looked up again").contains(pair.getPublic());
    assertThat(held.callsFor(kid)).isEqualTo(2);
  }

  @Test
  @DisplayName("Lookup bounds: a throttled lookup is refused and not remembered")
  void aThrottleIsRefusedAndNotRemembered() {
    // KMS throttles the lookup.
    KmsClient client = clientThatThrows(kms(400, "ThrottlingException"));
    ServiceKeyCache kms =
        cacheOver(new KmsServicePublicKeySource(client), new ServiceJwtProperties(null));
    String throttledByKms = nextKid();
    assertThat(kms.keyFor(throttledByKms)).isEmpty();
    assertThat(kms.keyFor(throttledByKms)).isEmpty();
    verifyLookups(client, 2);

    // ID MS's own limit refuses the lookup: ten start in this second, the eleventh is refused.
    ServiceKeyCache cache = cacheOver(held, new ServiceJwtProperties(null));
    for (int i = 0; i < 10; i++) {
      assertThat(cache.keyFor(nextKid())).isEmpty();
    }
    String throttled = nextKid();
    held.key(throttled, pair.getPublic());
    assertThat(cache.keyFor(throttled)).isEmpty();
    assertThat(held.callsFor(throttled)).as("refused before any lookup").isZero();

    advance(Duration.ofSeconds(1));
    assertThat(cache.keyFor(throttled)).as("not remembered").contains(pair.getPublic());
    assertThat(held.callsFor(throttled)).isEqualTo(1);
  }

  @Test
  @DisplayName("Lookup bounds: a KMS server error is refused and not remembered")
  void aKmsServerErrorIsRefusedAndNotRemembered() {
    KmsClient client = clientThatThrows(kms(500, "KMSInternalException"));
    ServiceKeyCache cache =
        cacheOver(new KmsServicePublicKeySource(client), new ServiceJwtProperties(null));
    String kid = nextKid();

    assertThat(cache.keyFor(kid)).isEmpty();
    assertThat(cache.keyFor(kid)).isEmpty();
    assertThat(cache.keyFor(kid)).isEmpty();

    verifyLookups(client, 3);
  }

  @Test
  @DisplayName("Lookup bounds: a source that throws is refused and not remembered")
  void aSourceThatThrowsIsRefusedAndNotRemembered() {
    ServicePublicKeySource throwing =
        kid -> {
          throw new IllegalStateException("broken");
        };
    ServiceKeyLookupGate gate = gateOver(throwing, new ServiceJwtProperties(null));
    String kid = nextKid();

    assertThat(gate.publicKeyFor(kid).outcome())
        .isEqualTo(PublicKeyLookup.Outcome.NOT_REMEMBERABLE);
    assertThat(gate.publicKeyFor(kid).outcome())
        .isEqualTo(PublicKeyLookup.Outcome.NOT_REMEMBERABLE);
    assertThat(count(FAILURES)).isEqualTo(2.0);
  }

  // ---- the timeout ------------------------------------------------------------------------------

  @Test
  @DisplayName("Lookup bounds: every lookup has a bounded timeout, for the caller and the waiters")
  void everyLookupHasABoundedTimeout() throws Exception {
    String kid = nextKid();
    held.key(kid, pair.getPublic()).holdLookups();
    ServiceKeyLookupGate gate = gateOver(held, defaultsWithTimeout(SHORT_TIMEOUT));

    CountDownLatch go = new CountDownLatch(1);
    List<Future<Long>> waits = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      waits.add(
          callers.submit(
              () -> {
                go.await();
                long start = System.nanoTime();
                assertThat(gate.publicKeyFor(kid).outcome())
                    .isEqualTo(PublicKeyLookup.Outcome.NOT_REMEMBERABLE);
                return System.nanoTime() - start;
              }));
    }
    go.countDown();

    for (Future<Long> wait : waits) {
      assertThat(Duration.ofNanos(get(wait)))
          .as("answered at the timeout, not later")
          .isLessThan(SHORT_TIMEOUT.plusMillis(900));
    }
    assertThat(held.awaitFinished(1)).isTrue();
    assertThat(held.interruptedLookups()).as("the lookup itself is given up").isEqualTo(1);
    assertThat(held.callsFor(kid)).isEqualTo(1);
    assertThat(count(FAILURES)).as("a timeout is a failed lookup").isEqualTo(1.0);
  }

  // ---- the aggregate limits -------------------------------------------------------------------

  @Test
  @DisplayName("Lookup bounds: a flood of unknown kids stays under the concurrent and rate limits")
  void aFloodOfUnknownKidsStaysUnderTheAggregateLimit() throws Exception {
    ServiceJwtProperties defaults = new ServiceJwtProperties(null);
    ServiceKeyCache cache =
        cacheOver(held, defaultsWithTimeout(Duration.ofSeconds(10))); // no timeout while held
    int flood = 300;

    // 1. The lookups are held: four run at once, every other kid is refused at once.
    held.holdLookups();
    List<Future<Optional<PublicKey>>> first = askAtOnce(cache, kids(flood));
    awaitDone(first, flood - defaults.keyLookupMaxConcurrent());
    assertThat(held.totalCalls()).isEqualTo(defaults.keyLookupMaxConcurrent());
    held.release();
    awaitDone(first, flood);

    // 2. Same second, lookups answer at once: only the rest of the ten of this second start.
    List<Future<Optional<PublicKey>>> second = askAtOnce(cache, kids(flood));
    awaitDone(second, flood);
    assertThat(held.totalCalls()).isLessThanOrEqualTo(defaults.keyLookupMaxPerSecond());

    // 3. The next second: at most ten more.
    advance(Duration.ofSeconds(1));
    int before = held.totalCalls();
    List<Future<Optional<PublicKey>>> third = askAtOnce(cache, kids(flood));
    awaitDone(third, flood);
    assertThat(held.totalCalls() - before)
        .isPositive()
        .isLessThanOrEqualTo(defaults.keyLookupMaxPerSecond());

    assertThat(held.mostInFlight()).isLessThanOrEqualTo(defaults.keyLookupMaxConcurrent());
    assertThat(held.mostStartedInOneSecond()).isLessThanOrEqualTo(defaults.keyLookupMaxPerSecond());
    List<Future<Optional<PublicKey>>> all = new ArrayList<>(first);
    all.addAll(second);
    all.addAll(third);
    for (Future<Optional<PublicKey>> answer : all) {
      assertThat(get(answer)).as("every token of the flood is refused").isEmpty();
    }
    int refusedByALimit = 3 * flood - held.totalCalls();
    assertThat(count(THROTTLED)).isEqualTo(refusedByALimit);
    assertThat(count(CACHE_MISSES)).isEqualTo(3.0 * flood);
  }

  private List<String> kids(int count) {
    List<String> kids = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      kids.add(nextKid());
    }
    return kids;
  }

  @Test
  @DisplayName("Lookup bounds: a cached key verifies while a flood has used up every lookup")
  void aCachedKeyIsServedWhileTheLookupsAreUsedUp() throws Exception {
    String cachedKid = nextKid();
    held.key(cachedKid, pair.getPublic());
    ServiceKeyCache cache = cacheOver(held, defaultsWithTimeout(Duration.ofSeconds(10)));
    assertThat(cache.keyFor(cachedKid)).contains(pair.getPublic());

    held.holdLookups();
    List<Future<Optional<PublicKey>>> flood = askAtOnce(cache, kids(100));
    assertThat(held.awaitStarted(1 + 4)).isTrue();
    awaitDone(flood, 100 - 4);
    double missesDuringFlood = count(CACHE_MISSES);

    for (int i = 0; i < 20; i++) {
      assertThat(cache.keyFor(cachedKid)).contains(pair.getPublic());
    }
    assertThat(count(CACHE_MISSES))
        .as("a cached key never reaches the gate")
        .isEqualTo(missesDuringFlood);
    assertThat(held.callsFor(cachedKid)).isEqualTo(1);
    held.release();
  }

  // ---- the shape check stays first ------------------------------------------------------------

  @Test
  @DisplayName("Lookup bounds: a kid of the wrong shape causes no lookup and no miss count")
  void aKidOfTheWrongShapeCausesNoLookupAndNoMissCount() {
    ServiceKeyLookupGate gate = gateOver(held, new ServiceJwtProperties(null));
    ServiceTokenKeySelector selector =
        new ServiceTokenKeySelector(new ServiceKeyCache(gate::publicKeyFor));

    for (String kid :
        List.of("mrk-0123456789ABCDEF0123456789ABCDEF", "mrk-123", "alias/ime-kms-green-key")) {
      JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(kid).build();
      assertThat(selector.selectJWSKeys(header, null)).isEmpty();
      assertThat(gate.publicKeyFor(kid).foundKey()).as("the gate checks the shape too").isEmpty();
    }

    assertThat(held.totalCalls()).isZero();
    assertThat(count(CACHE_MISSES)).isZero();
  }

  // ---- metrics --------------------------------------------------------------------------------

  @Test
  @DisplayName("Lookup bounds: cache misses, rejected kids, throttles and failures each count")
  void eachOutcomeRaisesItsMetric() throws Exception {
    ServiceKeyCache cache = cacheOver(held, defaultsWithTimeout(SHORT_TIMEOUT));
    Map<String, Double> expected = new HashMap<>();
    expected.put(CACHE_MISSES, 0.0);
    expected.put(REJECTED, 0.0);
    expected.put(THROTTLED, 0.0);
    expected.put(FAILURES, 0.0);

    // A found key: one miss, then cached.
    String found = nextKid();
    held.key(found, pair.getPublic());
    cache.keyFor(found);
    cache.keyFor(found);
    expected.merge(CACHE_MISSES, 1.0, Double::sum);
    assertCounts(expected);

    // KMS rejects a kid, then it is refused from the memory.
    String rejected = nextKid();
    cache.keyFor(rejected);
    cache.keyFor(rejected);
    expected.merge(CACHE_MISSES, 2.0, Double::sum);
    expected.merge(REJECTED, 2.0, Double::sum);
    assertCounts(expected);

    // A server error or a throttle by KMS: a failed lookup.
    String failing = nextKid();
    held.answer(failing, PublicKeyLookup.notRememberable());
    cache.keyFor(failing);
    expected.merge(CACHE_MISSES, 1.0, Double::sum);
    expected.merge(FAILURES, 1.0, Double::sum);
    assertCounts(expected);

    // A timeout: a failed lookup.
    held.holdLookups();
    cache.keyFor(nextKid());
    assertThat(held.awaitFinished(4)).isTrue();
    held.release();
    expected.merge(CACHE_MISSES, 1.0, Double::sum);
    expected.merge(FAILURES, 1.0, Double::sum);
    assertCounts(expected);

    // Four lookups started this second, so six more may; the seventh is throttled by ID MS, which
    // the design brief's failure metric counts too (lookups that failed or were throttled).
    for (int i = 0; i < 7; i++) {
      cache.keyFor(nextKid());
    }
    expected.merge(CACHE_MISSES, 7.0, Double::sum);
    expected.merge(REJECTED, 6.0, Double::sum);
    expected.merge(THROTTLED, 1.0, Double::sum);
    expected.merge(FAILURES, 1.0, Double::sum);
    assertCounts(expected);
  }

  private void assertCounts(Map<String, Double> expected) {
    expected.forEach((name, value) -> assertThat(count(name)).as(name).isEqualTo(value));
  }

  // ---- settings -------------------------------------------------------------------------------

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(ServiceJwtProperties.class)
  static class PropertiesOnly {}

  private static ApplicationContextRunner mainResources(Map<String, Object> environment) {
    return new ApplicationContextRunner()
        .withInitializer(
            context ->
                context
                    .getEnvironment()
                    .getPropertySources()
                    .addFirst(new SystemEnvironmentPropertySource("testEnvironment", environment)))
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withPropertyValues("spring.config.location=file:src/main/resources/")
        .withUserConfiguration(PropertiesOnly.class);
  }

  @Test
  @DisplayName("Lookup settings: the defaults are 2 s, 4 at once, 10 a second, 5 min and 1024")
  void theLookupSettingsHaveTheirDefaults() {
    assertDefaults(new ServiceJwtProperties(null));
    mainResources(Map.of())
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertDefaults(context.getBean(ServiceJwtProperties.class));
            });
  }

  private static void assertDefaults(ServiceJwtProperties properties) {
    assertThat(properties.keyLookupTimeout()).isEqualTo(Duration.ofSeconds(2));
    assertThat(properties.keyLookupMaxConcurrent()).isEqualTo(4);
    assertThat(properties.keyLookupMaxPerSecond()).isEqualTo(10);
    assertThat(properties.keyRejectedTtl()).isEqualTo(Duration.ofMinutes(5));
    assertThat(properties.keyRejectedMaxEntries()).isEqualTo(1024);
  }

  @Test
  @DisplayName("Lookup settings: each is read from its environment variable")
  void theLookupSettingsAreReadFromTheEnvironment() {
    mainResources(
            Map.of(
                "INTENT_SERVICE_JWT_KEY_LOOKUP_TIMEOUT", "750ms",
                "INTENT_SERVICE_JWT_KEY_LOOKUP_MAX_CONCURRENT", "7",
                "INTENT_SERVICE_JWT_KEY_LOOKUP_MAX_PER_SECOND", "25",
                "INTENT_SERVICE_JWT_KEY_REJECTED_TTL", "90s",
                "INTENT_SERVICE_JWT_KEY_REJECTED_MAX_ENTRIES", "64"))
        .run(
            context -> {
              ServiceJwtProperties properties = context.getBean(ServiceJwtProperties.class);
              assertThat(properties.keyLookupTimeout()).isEqualTo(Duration.ofMillis(750));
              assertThat(properties.keyLookupMaxConcurrent()).isEqualTo(7);
              assertThat(properties.keyLookupMaxPerSecond()).isEqualTo(25);
              assertThat(properties.keyRejectedTtl()).isEqualTo(Duration.ofSeconds(90));
              assertThat(properties.keyRejectedMaxEntries()).isEqualTo(64);
            });
  }

  @ParameterizedTest(name = "{0}={1} stops start-up")
  @CsvSource({
    "key-lookup-timeout, 0s",
    "key-lookup-timeout, -2s",
    "key-lookup-timeout, soon",
    "key-lookup-max-concurrent, 0",
    "key-lookup-max-concurrent, -4",
    "key-lookup-max-concurrent, many",
    "key-lookup-max-per-second, 0",
    "key-lookup-max-per-second, -10",
    "key-lookup-max-per-second, many",
    "key-rejected-ttl, 0s",
    "key-rejected-ttl, -5m",
    "key-rejected-ttl, soon",
    "key-rejected-max-entries, 0",
    "key-rejected-max-entries, -1",
    "key-rejected-max-entries, many"
  })
  @DisplayName("Lookup settings: a non-positive or unparsable value stops start-up by name")
  void aNonPositiveLookupSettingFailsStartUp(String setting, String value) {
    new ApplicationContextRunner()
        .withPropertyValues("intent.security.service-jwt." + setting + "=" + value)
        .withUserConfiguration(PropertiesOnly.class)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure()).hasStackTraceContaining(setting);
            });
  }
}

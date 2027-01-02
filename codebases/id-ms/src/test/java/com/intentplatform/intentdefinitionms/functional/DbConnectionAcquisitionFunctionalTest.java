package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.WebhookDeliveryOutboxRepository;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;

/**
 * OpenSpec change {@code id-ms-db-connection-acquisition-503}, acceptance criterion ID-AC-058 and
 * specification section 15: a request that cannot get a connection from the database pool within
 * the connection wait is answered {@code 503 SERVICE_UNAVAILABLE} with reason {@code
 * ID_MS_DATABASE_UNAVAILABLE} and {@code Retry-After: 30}, and moves both outage counters once. It
 * is not a {@code 500 UNEXPECTED_ERROR}. A {@code GET} that the read cache answers needs no
 * connection, and a {@code POST}, {@code PUT} or {@code PATCH} whose change has committed is never
 * answered with that {@code 503}: its response is built from the data of the write.
 *
 * <p>For the committed writes, {@link CommitHook} runs right after the request's write transaction
 * commits and starts a second holder. It returns only once that holder has the connection or is
 * waiting for it, so the connection the commit releases goes to the holder and not to any later
 * read of the same request. No sleep decides the order.
 *
 * <p>The class gives its own in-memory database a pool of one connection and a connection wait of
 * 300 ms. A holder thread takes the only connection and keeps its transaction open, so every
 * request that needs a connection waits 300 ms and fails, as observed in the archived design of the
 * change {@code id-ms-lock-timeout-and-pool-limits}. Three details of that observation shape the
 * setup:
 *
 * <ul>
 *   <li>The application does not start with a pool of one when Flyway uses the pool, so Flyway gets
 *       its own connection to the same database ({@code spring.flyway.url}).
 *   <li>The requests are sent with the JDK {@link HttpClient}. The Apache client behind {@code
 *       TestRestTemplate} repeats a {@code 503} that carries {@code Retry-After} after 30 s, which
 *       would hide the first answer. {@code TestRestTemplate} only creates the fixtures, before the
 *       holder starts.
 *   <li>The fixtures are created and one draft is read twice before the holder starts, because the
 *       pool has one connection and the second read must come from the read cache.
 * </ul>
 *
 * <p>The failure audit record is written on a connection too, so while the pool is exhausted its
 * write fails as well. The specification does not require that record to exist, so these tests
 * assert the response and the stored state, and never that an audit record exists. The cached and
 * uncached list tests each ask for a list shape no other request of this class asks for.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=" + DbConnectionAcquisitionFunctionalTest.DATABASE_URL,
      "spring.datasource.hikari.maximum-pool-size=1",
      "spring.datasource.hikari.connection-timeout=300",
      "spring.flyway.url=" + DbConnectionAcquisitionFunctionalTest.DATABASE_URL,
      "spring.flyway.user=sa",
      "spring.flyway.password=",
      // The scheduled webhook relay also takes a connection; keep it out of the one-connection
      // pool.
      "webhook.delivery.relay-delay-ms=3600000"
    })
class DbConnectionAcquisitionFunctionalTest extends FunctionalTestBase {

  static final String DATABASE_URL =
      "jdbc:h2:mem:intent-db-connection-acquisition;MODE=PostgreSQL;DATABASE_TO_UPPER=false;"
          + "DB_CLOSE_DELAY=-1";

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final String FIXTURE_NAME = "Functional Test Spec";
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
  private static final AtomicInteger SPEC_KEY_SEQUENCE = new AtomicInteger();

  // HTTP/1.1 and no redirects: the answer under test is the first one the server gives.
  private static final HttpClient HTTP =
      HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

  @Autowired private DataSource dataSource;
  @Autowired private CommitHook commitHook;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private IdMsAuditRepository auditRepository;
  @Autowired private IntentSpecificationRecordRepository specificationRepository;
  @Autowired private WebhookDeliveryOutboxRepository outboxRepository;

  private CreatedDraft cachedDraft;
  private String cachedDraftBody;
  private CreatedDraft targetDraft;
  private String targetSpecKey;
  private long specificationRowsBefore;
  private long outboxRowsBefore;
  private ConnectionHolder holder;

  @BeforeEach
  void createTheFixturesAndFillTheReadCacheWhileTheOnlyConnectionIsFree() {
    String token = FunctionalTestJwtSupport.devopsToken();
    cachedDraft = createDraft(token, nextSpecKey("cached"));
    targetSpecKey = nextSpecKey("target");
    targetDraft = createDraft(token, targetSpecKey);
    double cacheHitsBefore = counterValue("id_ms_cache_hit_count");
    assertThat(get(draftPath(cachedDraft), "corr-db-conn-acq-warm-1", null).status())
        .isEqualTo(200);
    Answer secondRead = get(draftPath(cachedDraft), "corr-db-conn-acq-warm-2", null);
    assertThat(secondRead.status()).isEqualTo(200);
    cachedDraftBody = secondRead.body();
    assertThat(counterValue("id_ms_cache_hit_count"))
        .as("the second read of the draft is answered from the read cache")
        .isGreaterThan(cacheHitsBefore);
    specificationRowsBefore = specificationRepository.count();
    outboxRowsBefore = outboxRepository.count();
  }

  @AfterEach
  void releaseTheOnlyConnection() {
    commitHook.disarm();
    if (holder != null) {
      holder.release();
    }
  }

  @Test
  void thePoolHasOneConnectionAndAShortConnectionWaitForThisContextOnly() {
    HikariDataSource pool = hikari();
    assertThat(pool.getMaximumPoolSize()).isEqualTo(1);
    assertThat(pool.getConnectionTimeout()).isEqualTo(300);
  }

  // ---- a read the read cache answers needs no connection
  // -------------------------------------------

  @Test
  void aCachedReadOfADraftIsAnswered200FromTheCacheWhileThePoolIsExhausted() {
    exhaustThePool();
    Counters before = outageCounters();
    double cacheHitsBefore = counterValue("id_ms_cache_hit_count");

    Answer answer = get(draftPath(cachedDraft), "corr-db-conn-acq-cached-get", null);

    assertThat(answer.status()).as("body: %s", answer.body()).isEqualTo(200);
    assertThat(readTree(answer.body())).isEqualTo(readTree(cachedDraftBody));
    assertThat(answer.header("ETag")).isEqualTo(cachedDraft.etag());
    assertThat(counterValue("id_ms_cache_hit_count")).isEqualTo(cacheHitsBefore + 1);
    assertOutageCountersUnchanged(before);
  }

  @Test
  void aCachedReadOfAnActiveSpecificationByIdIsAnswered200WhileThePoolIsExhausted() {
    String specKey = nextSpecKey("active");
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    activateDraft(FunctionalTestJwtSupport.devopsToken(), draft.draftId(), draft.etag(), specKey);
    String path = SPEC_BASE + "/" + draft.specId();
    Answer warm = get(path, "corr-db-conn-acq-active-warm", null);
    assertThat(warm.status()).as("body: %s", warm.body()).isEqualTo(200);
    exhaustThePool();
    Counters before = outageCounters();
    double cacheHitsBefore = counterValue("id_ms_cache_hit_count");

    Answer answer = get(path, "corr-db-conn-acq-active-cached-get", null);

    assertThat(answer.status()).as("body: %s", answer.body()).isEqualTo(200);
    assertThat(readTree(answer.body())).isEqualTo(readTree(warm.body()));
    assertThat(answer.header("ETag")).isEqualTo(warm.header("ETag"));
    assertThat(counterValue("id_ms_cache_hit_count")).isEqualTo(cacheHitsBefore + 1);
    assertOutageCountersUnchanged(before);
  }

  @Test
  void aCachedReadOfAListIsAnswered200WhileThePoolIsExhausted() {
    // limit=4 is asked for by no other request of this class.
    String path = SPEC_BASE + "?offset=0&limit=4";
    Answer warm = get(path, "corr-db-conn-acq-cached-list-warm", null);
    assertThat(warm.status()).as("body: %s", warm.body()).isEqualTo(200);
    exhaustThePool();
    Counters before = outageCounters();
    double cacheHitsBefore = counterValue("id_ms_cache_hit_count");

    Answer answer = get(path, "corr-db-conn-acq-cached-list", null);

    assertThat(answer.status()).as("body: %s", answer.body()).isEqualTo(200);
    assertThat(readTree(answer.body())).isEqualTo(readTree(warm.body()));
    assertThat(answer.header("ETag")).isEqualTo(warm.header("ETag"));
    assertThat(counterValue("id_ms_cache_hit_count")).isEqualTo(cacheHitsBefore + 1);
    assertOutageCountersUnchanged(before);
  }

  // ---- a committed draft write is not the 503
  // ------------------------------------------------------

  @Test
  void aCommittedPostIsAnswered201WhenAnotherRequestTakesTheConnectionAtItsCommit() {
    String specKey = nextSpecKey("committed-post");
    Counters before = outageCounters();
    takeTheConnectionAtTheNextCommit();

    Answer answer = post("corr-db-conn-acq-committed-post", specKey, "Committed Post");

    assertTheConnectionWasTakenAtTheCommit();
    assertThat(answer.status()).as("body: %s", answer.body()).isEqualTo(201);
    assertOutageCountersUnchanged(before);

    releaseThePool();
    assertThat(specificationRepository.findBySpecKeyOrderByCreatedAtAsc(specKey))
        .as("the draft was stored once")
        .singleElement()
        .satisfies(
            record ->
                assertThat(answer.header("ETag"))
                    .as("the ETag is the stored one")
                    .isEqualTo("\"" + record.getEtag().replace("\"", "") + "\""));
    assertThat(readTree(answer.body()).path("specKey").asText()).isEqualTo(specKey);
  }

  @Test
  void aCommittedPutIsAnswered200WhenAnotherRequestTakesTheConnectionAtItsCommit() {
    Counters before = outageCounters();
    takeTheConnectionAtTheNextCommit();

    Answer answer =
        send(
            "PUT",
            draftPath(targetDraft),
            "corr-db-conn-acq-committed-put",
            Map.of("Content-Type", "application/json", "If-Match", targetDraft.etag()),
            "{\"specKey\": \"" + targetSpecKey + "\", \"name\": \"Committed Put\"}");

    assertTheCommittedUpdate(answer, "Committed Put", before);
  }

  @Test
  void aCommittedPatchIsAnswered200WhenAnotherRequestTakesTheConnectionAtItsCommit() {
    Counters before = outageCounters();
    takeTheConnectionAtTheNextCommit();

    Answer answer =
        send(
            "PATCH",
            draftPath(targetDraft),
            "corr-db-conn-acq-committed-patch",
            Map.of("Content-Type", "application/merge-patch+json", "If-Match", targetDraft.etag()),
            "{\"name\": \"Committed Patch\"}");

    assertTheCommittedUpdate(answer, "Committed Patch", before);
  }

  // ---- what needs a connection is the 503 when none is free
  // ----------------------------------------

  @Test
  void aReadOfADraftThatBypassesTheReadCacheIsAnswered503() {
    exhaustThePool();
    Counters before = outageCounters();

    Answer answer = get(draftPath(targetDraft), "corr-db-conn-acq-no-cache-get", "no-cache");

    assertPoolTimeoutAnswer(answer);
    assertOutageCountersRoseByOne(before);

    releaseThePool();
    assertTheDraftIsServedNormally(targetDraft);
  }

  @Test
  void aReadOfAListTheReadCacheDoesNotHoldIsAnswered503() {
    exhaustThePool();
    Counters before = outageCounters();

    // limit=3 is asked for by no other request of this class, so the list cache has no entry.
    Answer answer = get(SPEC_BASE + "?offset=0&limit=3", "corr-db-conn-acq-list", null);

    assertPoolTimeoutAnswer(answer);
    assertOutageCountersRoseByOne(before);

    releaseThePool();
    assertThat(get(SPEC_BASE + "?offset=0&limit=3", "corr-db-conn-acq-list-after", null).status())
        .as("the same list once a connection is free")
        .isEqualTo(200);
  }

  @Test
  void aPostRefusedBeforeItsTransactionStoresNothingAndTheRepeatStoresExactlyOne() {
    exhaustThePool();
    Counters before = outageCounters();
    String correlationId = "corr-db-conn-acq-post";
    String specKey = nextSpecKey("post");

    Answer answer = post(correlationId, specKey, "Created During The Outage");

    assertPoolTimeoutAnswer(answer);
    assertOutageCountersRoseByOne(before);

    releaseThePool();
    assertThat(specificationRepository.findBySpecKeyOrderByCreatedAtAsc(specKey))
        .as("the failed POST created no draft")
        .isEmpty();
    assertNothingWasStored(correlationId);

    Answer repeat = post("corr-db-conn-acq-post-repeat", specKey, "Created During The Outage");

    assertThat(repeat.status()).as("body: %s", repeat.body()).isEqualTo(201);
    assertThat(specificationRepository.findBySpecKeyOrderByCreatedAtAsc(specKey))
        .as("the repeat stored exactly one draft")
        .hasSize(1);
  }

  @Test
  void aPutIsAnswered503AndLeavesTheDraftUnchanged() {
    exhaustThePool();
    Counters before = outageCounters();
    String correlationId = "corr-db-conn-acq-put";

    Answer answer =
        send(
            "PUT",
            draftPath(targetDraft),
            correlationId,
            Map.of("Content-Type", "application/json", "If-Match", targetDraft.etag()),
            "{\"specKey\": \"" + targetSpecKey + "\", \"name\": \"Replaced In Outage\"}");

    assertPoolTimeoutAnswer(answer);
    assertOutageCountersRoseByOne(before);

    releaseThePool();
    assertTheDraftIsUnchanged(targetDraft);
    assertNothingWasStored(correlationId);
  }

  @Test
  void aPatchIsAnswered503AndLeavesTheDraftUnchanged() {
    exhaustThePool();
    Counters before = outageCounters();
    String correlationId = "corr-db-conn-acq-patch";

    Answer answer =
        send(
            "PATCH",
            draftPath(targetDraft),
            correlationId,
            Map.of("Content-Type", "application/merge-patch+json", "If-Match", targetDraft.etag()),
            "{\"name\": \"Patched In Outage\"}");

    assertPoolTimeoutAnswer(answer);
    assertOutageCountersRoseByOne(before);

    releaseThePool();
    assertTheDraftIsUnchanged(targetDraft);
    assertNothingWasStored(correlationId);
  }

  @Test
  void aDeleteIsAnswered503AndDeletesNothing() {
    exhaustThePool();
    Counters before = outageCounters();
    String correlationId = "corr-db-conn-acq-delete";

    Answer answer =
        send(
            "DELETE",
            draftPath(targetDraft),
            correlationId,
            Map.of("If-Match", targetDraft.etag()),
            null);

    assertPoolTimeoutAnswer(answer);
    assertOutageCountersRoseByOne(before);

    releaseThePool();
    assertTheDraftIsServedNormally(targetDraft);
    assertNothingWasStored(correlationId);
  }

  // ---- what the 503 does not touch, and what happens once a connection is free
  // -------------------

  @Test
  void theLivenessProbeIsStillAnswered200WhileThePoolIsExhausted() {
    exhaustThePool();
    Counters before = outageCounters();

    Answer answer = get("/health", "corr-db-conn-acq-health", null);

    assertThat(answer.status()).as("body: %s", answer.body()).isEqualTo(200);
    assertThat(answer.body()).contains("\"status\":\"UP\"");
    assertOutageCountersUnchanged(before);
  }

  @Test
  void aRequestThatArrivesWhileAConnectionIsFreeIsAnsweredNormallyAndMovesNoOutageCounter() {
    Counters before = outageCounters();

    Answer read = get(draftPath(cachedDraft), "corr-db-conn-acq-free-get", null);
    Answer created =
        send(
            "POST",
            SPEC_BASE,
            "corr-db-conn-acq-free-post",
            Map.of("Content-Type", "application/json"),
            NaasFixtures.createBody(nextSpecKey("free"), FIXTURE_NAME));

    assertThat(read.status()).as("body: %s", read.body()).isEqualTo(200);
    assertThat(readTree(read.body()).path("draftId").asText()).isEqualTo(cachedDraft.draftId());
    assertThat(created.status()).as("body: %s", created.body()).isEqualTo(201);
    assertThat(created.header("ETag")).isNotBlank();
    assertOutageCountersUnchanged(before);
  }

  @Test
  void theRequestsAfterTheOnlyConnectionIsFreeAreAnsweredAsTheyWouldHaveBeenWithoutTheWait() {
    exhaustThePool();
    // What the request that waited is answered is asserted by the tests above; this one pins
    // that the pool recovers.
    Answer whileExhausted = get(draftPath(targetDraft), "corr-db-conn-acq-recover-1", "no-cache");
    assertThat(whileExhausted.status())
        .as("a request while the pool is exhausted")
        .isGreaterThan(499);

    releaseThePool();
    Counters before = outageCounters();

    Answer read = get(draftPath(targetDraft), "corr-db-conn-acq-recover-2", "no-cache");
    Answer replaced =
        send(
            "PUT",
            draftPath(targetDraft),
            "corr-db-conn-acq-recover-3",
            Map.of("Content-Type", "application/json", "If-Match", targetDraft.etag()),
            "{\"specKey\": \"" + targetSpecKey + "\", \"name\": \"Replaced After\"}");

    assertThat(read.status()).as("body: %s", read.body()).isEqualTo(200);
    assertThat(replaced.status()).as("body: %s", replaced.body()).isEqualTo(200);
    assertThat(readTree(replaced.body()).path("name").asText()).isEqualTo("Replaced After");
    assertOutageCountersUnchanged(before);
  }

  // ---- assertions
  // ---------------------------------------------------------------------------------

  /** The platform error response of the database-unavailable answer, with its governed headers. */
  private void assertPoolTimeoutAnswer(Answer answer) {
    assertThat(answer.status())
        .as("status of a request that cannot get a pooled connection, body: %s", answer.body())
        .isEqualTo(503);
    assertThat(answer.header("Retry-After")).isEqualTo("30");
    assertThat(answer.header("Content-Language")).isEqualTo("en-AU");
    assertThat(answer.header("X-Platform-Extension")).isEqualTo("true");
    assertThat(answer.header("Cache-Control")).isEqualTo("no-store");
    assertThat(answer.header("Content-Type")).startsWith("application/json");
    JsonNode body = readTree(answer.body());
    assertThat(body.path("code").asText()).isEqualTo("SERVICE_UNAVAILABLE");
    assertThat(body.path("reason").asText()).isEqualTo("ID_MS_DATABASE_UNAVAILABLE");
    assertThat(body.path("status").asInt()).isEqualTo(503);
    assertThat(body.path("@type").asText()).isEqualTo("Error");
  }

  private void assertOutageCountersRoseByOne(Counters before) {
    Counters after = outageCounters();
    assertThat(after.errors())
        .as("id_ms_db_error_count rose once for the request")
        .isEqualTo(before.errors() + 1);
    assertThat(after.breakerOpens())
        .as("id_ms_db_circuit_breaker_open_count rose once for the request")
        .isEqualTo(before.breakerOpens() + 1);
  }

  private void assertOutageCountersUnchanged(Counters before) {
    assertThat(outageCounters()).isEqualTo(before);
  }

  private void assertTheDraftIsServedNormally(CreatedDraft draft) {
    Answer answer = get(draftPath(draft), "corr-db-conn-acq-after-" + draft.draftId(), "no-cache");
    assertThat(answer.status()).as("body: %s", answer.body()).isEqualTo(200);
    assertThat(readTree(answer.body()).path("draftId").asText()).isEqualTo(draft.draftId());
  }

  private void assertTheDraftIsUnchanged(CreatedDraft draft) {
    Answer answer = get(draftPath(draft), "corr-db-conn-acq-after-" + draft.draftId(), "no-cache");
    assertThat(answer.status()).as("body: %s", answer.body()).isEqualTo(200);
    assertThat(readTree(answer.body()).path("name").asText())
        .as("the failed request did not change the draft")
        .isEqualTo(FIXTURE_NAME);
    assertThat(answer.header("ETag")).isEqualTo(draft.etag());
  }

  /** No specification row, no webhook outbox row and no success audit record came from it. */
  private void assertNothingWasStored(String correlationId) {
    assertThat(specificationRepository.count()).isEqualTo(specificationRowsBefore);
    assertThat(outboxRepository.count()).isEqualTo(outboxRowsBefore);
    assertThat(auditRepository.findAll())
        .filteredOn(record -> correlationId.equals(record.getCorrelationId()))
        .noneMatch(record -> "SUCCESS".equals(record.getResult()));
  }

  private void assertTheCommittedUpdate(Answer answer, String name, Counters before) {
    assertTheConnectionWasTakenAtTheCommit();
    assertThat(answer.status()).as("body: %s", answer.body()).isEqualTo(200);
    assertThat(readTree(answer.body()).path("name").asText()).isEqualTo(name);
    assertOutageCountersUnchanged(before);

    releaseThePool();
    Answer stored = get(draftPath(targetDraft), "corr-db-conn-acq-committed-read", "no-cache");
    assertThat(stored.status()).as("body: %s", stored.body()).isEqualTo(200);
    assertThat(readTree(stored.body()).path("name").asText()).isEqualTo(name);
    assertThat(answer.header("ETag"))
        .as("the ETag is the stored one, not the one before the write")
        .isEqualTo(stored.header("ETag"))
        .isNotEqualTo(targetDraft.etag());
    assertThat(specificationRepository.count())
        .as("the update added no draft")
        .isEqualTo(specificationRowsBefore);
  }

  // ---- the one pooled connection
  // ------------------------------------------------------------------

  private void exhaustThePool() {
    holder = new ConnectionHolder(dataSource);
    holder.awaitAcquired();
    HikariPoolMXBean pool = hikari().getHikariPoolMXBean();
    assertThat(pool.getActiveConnections()).as("the holder has the only connection").isEqualTo(1);
    assertThat(pool.getIdleConnections()).as("no connection is left in the pool").isZero();
  }

  /**
   * Arms the commit hook: right after the next read-write transaction commits, a holder asks for
   * the only connection, and the commit does not continue until it has it or is queued for it.
   */
  private void takeTheConnectionAtTheNextCommit() {
    commitHook.arm(
        () -> {
          holder = new ConnectionHolder(dataSource);
          HikariPoolMXBean pool = hikari().getHikariPoolMXBean();
          ConnectionHolder waiter = holder;
          await()
              .pollInSameThread()
              .pollDelay(Duration.ZERO)
              .pollInterval(Duration.ofMillis(1))
              .atMost(Duration.ofSeconds(5))
              .until(
                  () -> waiter.hasFinishedAcquiring() || pool.getThreadsAwaitingConnection() > 0);
        });
  }

  private void assertTheConnectionWasTakenAtTheCommit() {
    assertThat(holder).as("a read-write transaction committed during the request").isNotNull();
    holder.awaitAcquired();
  }

  private void releaseThePool() {
    holder.release();
    HikariPoolMXBean pool = hikari().getHikariPoolMXBean();
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              assertThat(pool.getActiveConnections()).as("connections in use").isZero();
              assertThat(pool.getThreadsAwaitingConnection()).as("threads waiting").isZero();
            });
  }

  private HikariDataSource hikari() {
    try {
      return dataSource.unwrap(HikariDataSource.class);
    } catch (SQLException exception) {
      throw new IllegalStateException("The data source is not a Hikari pool", exception);
    }
  }

  /** Takes the only pooled connection on a thread of its own and keeps its transaction open. */
  private static final class ConnectionHolder {

    private final CountDownLatch acquired = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final AtomicReference<Exception> failure = new AtomicReference<>();
    private final Thread thread;

    ConnectionHolder(DataSource dataSource) {
      thread = new Thread(() -> hold(dataSource), "db-connection-acquisition-holder");
      thread.setDaemon(true);
      thread.start();
    }

    private void hold(DataSource dataSource) {
      try (Connection connection = dataSource.getConnection()) {
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
          statement.execute("select 1");
        }
        acquired.countDown();
        released.await();
        connection.rollback();
      } catch (SQLException exception) {
        failure.set(exception);
      } catch (InterruptedException exception) {
        Thread.currentThread().interrupt();
        failure.set(exception);
      } finally {
        acquired.countDown();
      }
    }

    boolean hasFinishedAcquiring() {
      return acquired.getCount() == 0;
    }

    void awaitAcquired() {
      try {
        assertThat(acquired.await(5, TimeUnit.SECONDS))
            .as("the holder took the only pooled connection")
            .isTrue();
      } catch (InterruptedException exception) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(exception);
      }
      assertThat(failure.get()).as("the holder could not take the connection").isNull();
    }

    void release() {
      released.countDown();
      try {
        thread.join(TimeUnit.SECONDS.toMillis(5));
      } catch (InterruptedException exception) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Runs an armed action once, right after the next read-write transaction commits. */
  @TestConfiguration(proxyBeanMethods = false)
  static class CommitHookConfiguration {

    @Bean
    CommitHook commitHook() {
      return new CommitHook();
    }
  }

  static final class CommitHook implements TransactionExecutionListener {

    private final AtomicReference<Runnable> action = new AtomicReference<>();

    void arm(Runnable onCommit) {
      action.set(onCommit);
    }

    void disarm() {
      action.set(null);
    }

    @Override
    public void afterCommit(TransactionExecution transaction, Throwable commitFailure) {
      if (commitFailure != null || transaction.isReadOnly()) {
        return;
      }
      Runnable armed = action.getAndSet(null);
      if (armed != null) {
        armed.run();
      }
    }
  }

  // ---- requests
  // -------------------------------------------------------------------------------------

  private record Counters(double errors, double breakerOpens) {}

  private Counters outageCounters() {
    return new Counters(
        counterValue("id_ms_db_error_count"), counterValue("id_ms_db_circuit_breaker_open_count"));
  }

  private double counterValue(String meterName) {
    Counter counter = meterRegistry.find(meterName).counter();
    return counter == null ? 0d : counter.count();
  }

  private record Answer(HttpResponse<String> response) {

    int status() {
      return response.statusCode();
    }

    String body() {
      return response.body();
    }

    String header(String name) {
      return response.headers().firstValue(name).orElse(null);
    }
  }

  private Answer post(String correlationId, String specKey, String name) {
    return NaasFixtures.createWithRetry(
        specKey,
        name,
        body ->
            send(
                "POST", SPEC_BASE, correlationId, Map.of("Content-Type", "application/json"), body),
        Answer::status,
        Answer::body);
  }

  private Answer get(String path, String correlationId, String cacheControl) {
    return send(
        "GET",
        path,
        correlationId,
        cacheControl == null ? Map.of() : Map.of("Cache-Control", cacheControl),
        null);
  }

  private Answer send(
      String method, String path, String correlationId, Map<String, String> headers, String body) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create(url(path)))
            .timeout(REQUEST_TIMEOUT)
            .header("Authorization", "Bearer " + FunctionalTestJwtSupport.devopsToken())
            .header("X-Correlation-Id", correlationId)
            .header("Accept", "application/json");
    headers.forEach(builder::header);
    builder.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
    try {
      return new Answer(HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString()));
    } catch (IOException exception) {
      throw new UncheckedIOException(exception);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(exception);
    }
  }

  private static String draftPath(CreatedDraft draft) {
    return SPEC_BASE + "/draft/" + draft.draftId();
  }

  private static String nextSpecKey(String purpose) {
    return "db-conn-acq-" + purpose + "-" + SPEC_KEY_SEQUENCE.incrementAndGet();
  }
}

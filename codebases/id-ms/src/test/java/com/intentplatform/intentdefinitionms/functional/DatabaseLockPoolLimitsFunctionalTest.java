package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.intentplatform.intentdefinitionms.functional.support.ActivationLockPauseSupport;
import com.intentplatform.intentdefinitionms.functional.support.ActivationLockPauseSupport.Coordinator;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * OpenSpec change {@code id-ms-lock-timeout-and-pool-limits}, design D-E: what a bounded lock wait
 * does to the connection pool, shown on H2 with two sessions. {@link ActivationLockPauseSupport}
 * holds the row locks of a specification's draft rows in an open activation; a draft {@code PUT} on
 * one of those rows then waits for the database lock, as it would on PostgreSQL.
 *
 * <p>That a draft {@code PUT} which waits past the lock timeout is answered {@code 409
 * CONCURRENT_MODIFICATION}, leaves the draft unchanged, writes one {@code FAILURE} audit record and
 * leaves the outage counters alone is already proved by {@link
 * ConcurrentModificationFunctionalTest} (ID-AC-024) and is not repeated here. This class adds what
 * that class does not look at: the connection of the request that lost the wait goes back to the
 * pool, a request that waits does not stop an unrelated one while the pool has a connection left,
 * and a wait that ends before the timeout is not an error. The mapping and the rollback exist
 * today, so these tests are guards and pass today.
 *
 * <p>The class gives its own in-memory database {@code LOCK_TIMEOUT=300} (the setting the existing
 * lost-lock tests use) and its own pool of three connections, so a leaked connection or an
 * exhausted pool shows at once. {@link #theLockTimeoutAndThePoolAreSmallForThisContextOnly} reads
 * both back. A request that waits is seen at the database, through a second plain JDBC connection
 * that is not part of the pool, as an {@code INFORMATION_SCHEMA.SESSIONS} row with a blocker.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:intent-lock-pool-limits;MODE=PostgreSQL;"
          + "DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=300",
      "spring.datasource.hikari.maximum-pool-size=3"
    })
@Import(ActivationLockPauseSupport.Config.class)
class DatabaseLockPoolLimitsFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final int LOCK_TIMEOUT_MS = 300;
  private static final int POOL_SIZE = 3;

  @Value("${spring.datasource.url}")
  private String datasourceUrl;

  @Autowired private Coordinator activationLockPause;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private IdMsAuditRepository auditRepository;
  @Autowired private MeterRegistry meterRegistry;

  private ExecutorService threads;

  @BeforeEach
  void startThreads() {
    threads = Executors.newFixedThreadPool(3);
  }

  @AfterEach
  void stopThreads() {
    activationLockPause.release();
    activationLockPause.disarm();
    threads.shutdownNow();
  }

  /** A specification with an ACTIVE version, a draft to activate, and a second draft to contest. */
  private record Scenario(String specKey, CreatedDraft toActivate, CreatedDraft contested) {}

  @Test
  void theLockTimeoutAndThePoolAreSmallForThisContextOnly() {
    assertThat(jdbcTemplate.queryForObject("select LOCK_TIMEOUT()", Integer.class))
        .isEqualTo(LOCK_TIMEOUT_MS);
    assertThat(hikari().getMaximumPoolSize()).isEqualTo(POOL_SIZE);
  }

  // ---- a request that loses the wait gives its connection back ---------------------------------

  @Test
  void aDraftPutThatLosesTheLockWaitReturnsItsConnectionAndTheNextRequestIsServed()
      throws Exception {
    Scenario s = scenario("lock-pool-limits-return-connection");
    HikariPoolMXBean pool = hikari().getHikariPoolMXBean();
    activationLockPause.arm();
    Future<ResponseEntity<String>> activation = activate(s);
    Future<ResponseEntity<String>> loser;
    try {
      activationLockPause.awaitLockAcquired();
      loser = submitPut(s, "Replaced By The Loser");
      awaitARequestBlockedOnALock();
      assertThat(pool.getActiveConnections())
          .as("the paused activation and the waiting PUT each hold a connection")
          .isGreaterThanOrEqualTo(2);
      ResponseEntity<String> lost = loser.get(30, TimeUnit.SECONDS);
      assertThat(lost.getStatusCode().value()).as("body: %s", lost.getBody()).isEqualTo(409);
      assertThat(readTree(lost.getBody()).path("code").asText())
          .isEqualTo("CONCURRENT_MODIFICATION");
    } finally {
      activationLockPause.release();
    }
    assertThat(activation.get(30, TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(200);

    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              assertThat(pool.getActiveConnections())
                  .as("connections still in use after the lost wait and the activation ended")
                  .isZero();
              assertThat(pool.getThreadsAwaitingConnection()).isZero();
            });
    ResponseEntity<String> next = getDraft(s.contested().draftId());
    assertThat(next.getStatusCode().value()).as("body: %s", next.getBody()).isEqualTo(200);
  }

  // ---- other requests are served while one request waits ---------------------------------------

  @Test
  void anUnrelatedGetIsAnsweredWhileAnotherRequestWaitsOnALockAndThePoolHasAConnectionLeft()
      throws Exception {
    Scenario s = scenario("lock-pool-limits-unrelated-get");
    CreatedDraft warmUp = createDraft(FunctionalTestJwtSupport.devopsToken(), "lock-pool-limits-a");
    CreatedDraft unrelated =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "lock-pool-limits-b");
    assertThat(getDraft(warmUp.draftId()).getStatusCode().value())
        .as("the read path is warm before the window of the lock timeout starts")
        .isEqualTo(200);
    HikariPoolMXBean pool = hikari().getHikariPoolMXBean();
    activationLockPause.arm();
    Future<ResponseEntity<String>> activation = activate(s);
    Future<ResponseEntity<String>> waiting;
    ResponseEntity<String> unrelatedResponse;
    int activeWhileWaiting;
    boolean stillWaitingAfterTheGet;
    long getMillis;
    try {
      activationLockPause.awaitLockAcquired();
      waiting = submitPut(s, "Replaced While Another Request Reads");
      awaitARequestBlockedOnALock();
      activeWhileWaiting = pool.getActiveConnections();
      long started = System.nanoTime();
      unrelatedResponse = getDraft(unrelated.draftId());
      getMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      stillWaitingAfterTheGet = aSessionIsBlockedOnALock();
    } finally {
      activationLockPause.release();
    }
    waiting.get(30, TimeUnit.SECONDS);
    activation.get(30, TimeUnit.SECONDS);

    assertThat(activeWhileWaiting)
        .as("the pool of %d had a connection left while the request waited", POOL_SIZE)
        .isLessThan(POOL_SIZE);
    assertThat(unrelatedResponse.getStatusCode().value())
        .as("the unrelated GET, body: %s", unrelatedResponse.getBody())
        .isEqualTo(200);
    assertThat(stillWaitingAfterTheGet)
        .as(
            "the GET (%d ms) was answered inside the %d ms lock wait of the PUT, not after it",
            getMillis, LOCK_TIMEOUT_MS)
        .isTrue();
  }

  // ---- a wait shorter than the timeout is not an error -----------------------------------------

  @Test
  void aDraftPutWhoseLockIsReleasedBeforeTheTimeoutEndsInTheNormalAnswer() throws Exception {
    Scenario s = scenario("lock-pool-limits-short-wait");
    String correlationId = "corr-lock-pool-limits-short-wait";
    double dbErrorsBefore = counterValue("id_ms_db_error_count");
    double breakerOpensBefore = counterValue("id_ms_db_circuit_breaker_open_count");
    activationLockPause.arm();
    Future<ResponseEntity<String>> activation = activate(s);
    Future<ResponseEntity<String>> waiting;
    try {
      activationLockPause.awaitLockAcquired();
      waiting =
          threads.submit(
              () ->
                  exchange(
                      HttpMethod.PUT,
                      SPEC_BASE + "/draft/" + s.contested().draftId(),
                      s.contested().etag(),
                      correlationId,
                      putBody(s.specKey(), "Replaced After A Short Wait")));
      awaitARequestBlockedOnALock();
    } finally {
      activationLockPause.release();
    }
    ResponseEntity<String> answer = waiting.get(30, TimeUnit.SECONDS);
    assertThat(activation.get(30, TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(200);

    assertThat(answer.getStatusCode().value())
        .as("the PUT that waited for the lock, body: %s", answer.getBody())
        .isEqualTo(200);
    assertThat(readTree(answer.getBody()).path("name").asText())
        .isEqualTo("Replaced After A Short Wait");
    assertThat(getDraft(s.contested().draftId()).getBody())
        .as("the draft as a later read finds it")
        .contains("Replaced After A Short Wait");
    List<IdMsAuditRecord> audit =
        auditRepository.findAll().stream()
            .filter(record -> correlationId.equals(record.getCorrelationId()))
            .toList();
    assertThat(audit)
        .as("every audit row of the request that waited: one SUCCESS, no FAILURE")
        .singleElement()
        .satisfies(record -> assertThat(record.getResult()).isEqualTo("SUCCESS"));
    assertThat(counterValue("id_ms_db_error_count")).isEqualTo(dbErrorsBefore);
    assertThat(counterValue("id_ms_db_circuit_breaker_open_count")).isEqualTo(breakerOpensBefore);
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private Scenario scenario(String specKey) {
    String devops = FunctionalTestJwtSupport.devopsToken();
    CreatedDraft activeDraft = createDraft(devops, specKey);
    activateDraft(devops, activeDraft.draftId(), activeDraft.etag(), specKey);
    return new Scenario(specKey, createDraft(devops, specKey), createDraft(devops, specKey));
  }

  /** Starts the activation of the scenario's draft; it pauses once it holds the scope's locks. */
  private Future<ResponseEntity<String>> activate(Scenario s) {
    return threads.submit(
        () ->
            exchange(
                HttpMethod.PUT,
                SPEC_BASE + "/draft/" + s.toActivate().draftId(),
                s.toActivate().etag(),
                null,
                activationBody(s.specKey())));
  }

  /** Starts a PUT of the contested draft, which waits for a row lock the activation holds. */
  private Future<ResponseEntity<String>> submitPut(Scenario s, String name) {
    return threads.submit(
        () ->
            exchange(
                HttpMethod.PUT,
                SPEC_BASE + "/draft/" + s.contested().draftId(),
                s.contested().etag(),
                null,
                putBody(s.specKey(), name)));
  }

  private HikariDataSource hikari() {
    try {
      return dataSource.unwrap(HikariDataSource.class);
    } catch (SQLException exception) {
      throw new IllegalStateException("The data source is not a Hikari pool", exception);
    }
  }

  /** Waits until the database reports a session that waits for a lock another session holds. */
  private void awaitARequestBlockedOnALock() {
    await()
        .atMost(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(5))
        .until(this::aSessionIsBlockedOnALock);
  }

  /** Asks the database on a connection of its own, outside the pool under test. */
  private boolean aSessionIsBlockedOnALock() {
    try (Connection connection = DriverManager.getConnection(datasourceUrl, "sa", "");
        Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery(
                "select count(*) from INFORMATION_SCHEMA.SESSIONS where BLOCKER_ID is not null")) {
      result.next();
      return result.getInt(1) > 0;
    } catch (SQLException exception) {
      throw new IllegalStateException("Could not read the sessions of the database", exception);
    }
  }

  private double counterValue(String meterName) {
    Counter counter = meterRegistry.find(meterName).counter();
    return counter == null ? 0d : counter.count();
  }

  /** A read that is not served from the read cache, so it takes a connection. */
  private ResponseEntity<String> getDraft(String draftId) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.CACHE_CONTROL, "no-cache");
    return restTemplate.exchange(
        url(SPEC_BASE + "/draft/" + draftId),
        HttpMethod.GET,
        new HttpEntity<>(headers),
        String.class);
  }

  private ResponseEntity<String> exchange(
      HttpMethod method, String path, String ifMatch, String correlationId, String body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.setContentType(MediaType.APPLICATION_JSON);
    if (ifMatch != null) {
      headers.set(HttpHeaders.IF_MATCH, ifMatch);
    }
    if (correlationId != null) {
      headers.set("X-Correlation-Id", correlationId);
    }
    return restTemplate.exchange(url(path), method, new HttpEntity<>(body, headers), String.class);
  }

  private static String putBody(String specKey, String name) {
    return "{\"specKey\": \"" + specKey + "\", \"name\": \"" + name + "\"}";
  }

  private static String activationBody(String specKey) {
    return """
        {
          "specKey": "%s",
          "name": "Functional Test Spec",
          "lifecycleStatus": "ACTIVE",
          "specCharacteristic": [
            {"id": "context", "name": "context"}
          ],
          "expressionSpecification": {
            "expressionLanguage": "JSON-LD",
            "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
          },
          "targetEntitySchema": {
            "@schemaLocation": "https://ime.example.com/schema.json",
            "schemaHash": "sha256:abcdef"
          }
        }
        """
        .formatted(specKey);
  }
}

package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.functional.support.ActivationLockPauseSupport;
import com.intentplatform.intentdefinitionms.functional.support.ActivationLockPauseSupport.Coordinator;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.WebhookDeliveryOutboxRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ID-AC-024 / specification section 4.7: a request that loses a row lock, by lock-wait timeout,
 * gets {@code 409 CONCURRENT_MODIFICATION}, leaves everything unchanged, and writes one FAILURE
 * audit record; it is neither the {@code 500 UNEXPECTED_ERROR} of C1 nor the {@code 503} outage
 * response. These tests are expected to FAIL (RED) until the error handler maps a {@code
 * PessimisticLockingFailureException} to that response; {@link
 * #aDeadlockVictimIsAPessimisticLockingFailure} pins the premise the handler relies on and passes
 * today.
 *
 * <p>The lock loss is real and deterministic, not simulated: {@link ActivationLockPauseSupport}
 * pauses an activation of a new draft right after {@code findActivationScopeForUpdate}, with the
 * locks of every row sharing the specification's id or key held in the open transaction. The
 * competing request is then sent from the test thread on a row in that scope; it genuinely waits
 * for the database lock and fails when H2's lock timeout expires. The activation is released in a
 * {@code finally} block and must complete normally.
 *
 * <p>This class shortens H2's lock timeout from its 2000 ms default with {@code ;LOCK_TIMEOUT=300}
 * on its own in-memory database name, so the shorter wait applies to this class's context only;
 * {@link #lockTimeoutIsShortenedForThisContextOnly} reads the setting back to prove it took effect.
 * A deadlock cannot be forced through HTTP, so it is pinned at repository level instead.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties =
        "spring.datasource.url=jdbc:h2:mem:intent-concurrent-modification;MODE=PostgreSQL;"
            + "DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=300")
@Import(ActivationLockPauseSupport.Config.class)
class ConcurrentModificationFunctionalTest extends FunctionalTestBase {

  private static final Logger LOG =
      LoggerFactory.getLogger(ConcurrentModificationFunctionalTest.class);
  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final String MESSAGE =
      "The request conflicted with a concurrent change to the same IntentSpecification and was not"
          + " applied. Re-read the resource and retry with its current ETag.";

  @Autowired private IntentSpecificationRecordRepository repository;
  @Autowired private IdMsAuditRepository auditRepository;
  @Autowired private WebhookDeliveryOutboxRepository outboxRepository;
  @Autowired private Coordinator activationLockPause;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private PlatformTransactionManager transactionManager;

  private ExecutorService pool;

  @BeforeEach
  void startPool() {
    pool = Executors.newFixedThreadPool(2);
  }

  @AfterEach
  void stopPool() {
    activationLockPause.release();
    activationLockPause.disarm();
    pool.shutdownNow();
  }

  /** A specification with an ACTIVE version, a draft to activate, and a second draft to contest. */
  private record Scenario(
      String specKey,
      CreatedDraft activeDraft,
      ActivatedSpecification active,
      CreatedDraft toActivate,
      CreatedDraft contested) {}

  /** What the contest observed: both responses and how long the loser waited. */
  private record Contest(
      ResponseEntity<String> loser,
      ResponseEntity<String> activation,
      long loserMillis,
      Map<String, String> recordsBefore,
      Map<String, String> recordsWhileLockHeld,
      long outboxBefore,
      long outboxWhileLockHeld,
      double dbErrorsBefore,
      double dbErrorsAfter,
      double breakerOpensBefore,
      double breakerOpensAfter) {}

  @Test
  void lockTimeoutIsShortenedForThisContextOnly() {
    Integer milliseconds = jdbcTemplate.queryForObject("select LOCK_TIMEOUT()", Integer.class);

    assertThat(milliseconds).isEqualTo(300);
  }

  @Test
  void retireOfTheActiveVersionThatLosesTheLockIs409ConcurrentModification() throws Exception {
    Scenario s = scenario("concurrent-modification-retire");
    String correlationId = "corr-lost-lock-retire";

    Contest contest =
        contest(
            s,
            () ->
                exchange(
                    HttpMethod.DELETE,
                    SPEC_BASE + "/" + s.active().specId(),
                    s.active().etag(),
                    correlationId,
                    null));

    assertLostLock(contest, correlationId);
    assertOneFailureAudit(correlationId, "RETIRE_ACTIVE_SPECIFICATION", s.active().specId());
    assertThat(contest.recordsBefore().get(s.activeDraft().draftId()))
        .as("the ACTIVE row the retire targeted, as it was before the request")
        .startsWith("ACTIVE|" + bare(s.active().etag()) + "|");
    assertThat(auditRowsWith("RETIRE_ACTIVE_SPECIFICATION", "SUCCESS", s.active().specId()))
        .isEmpty();
  }

  @Test
  void draftDeleteThatLosesTheLockIs409ConcurrentModification() throws Exception {
    Scenario s = scenario("concurrent-modification-delete");
    String correlationId = "corr-lost-lock-delete";

    Contest contest =
        contest(
            s,
            () ->
                exchange(
                    HttpMethod.DELETE,
                    SPEC_BASE + "/draft/" + s.contested().draftId(),
                    s.contested().etag(),
                    correlationId,
                    null));

    assertLostLock(contest, correlationId);
    assertOneFailureAudit(correlationId, "DELETE_DRAFT_SPECIFICATION", s.contested().draftId());
    assertThat(row(s.specKey(), s.contested().draftId()).getEtag())
        .as("the draft the delete targeted still exists with its ETag")
        .isEqualTo(bare(s.contested().etag()));
    assertThat(auditRowsWith("DELETE_DRAFT_SPECIFICATION", "SUCCESS", s.contested().draftId()))
        .isEmpty();
  }

  @Test
  void draftPutThatLosesTheLockIs409ConcurrentModification() throws Exception {
    Scenario s = scenario("concurrent-modification-put");
    String correlationId = "corr-lost-lock-put";

    Contest contest =
        contest(
            s,
            () ->
                exchange(
                    HttpMethod.PUT,
                    SPEC_BASE + "/draft/" + s.contested().draftId(),
                    s.contested().etag(),
                    correlationId,
                    putBody(s.specKey(), "Replaced By Loser")));

    assertLostLock(contest, correlationId);
    assertOneFailureAudit(correlationId, "REPLACE_DRAFT_SPECIFICATION", s.contested().draftId());
    assertThat(row(s.specKey(), s.contested().draftId()).getEtag())
        .isEqualTo(bare(s.contested().etag()));
    assertThat(auditRowsWith("REPLACE_DRAFT_SPECIFICATION", "SUCCESS", s.contested().draftId()))
        .isEmpty();
  }

  @Test
  void draftPatchThatLosesTheLockIs409ConcurrentModification() throws Exception {
    Scenario s = scenario("concurrent-modification-patch");
    String correlationId = "corr-lost-lock-patch";

    Contest contest =
        contest(
            s,
            () ->
                exchange(
                    HttpMethod.PATCH,
                    SPEC_BASE + "/draft/" + s.contested().draftId(),
                    s.contested().etag(),
                    correlationId,
                    "{\"name\":\"Patched By Loser\"}"));

    assertLostLock(contest, correlationId);
    assertOneFailureAudit(correlationId, "PATCH_DRAFT_SPECIFICATION", s.contested().draftId());
    assertThat(row(s.specKey(), s.contested().draftId()).getEtag())
        .isEqualTo(bare(s.contested().etag()));
    assertThat(auditRowsWith("PATCH_DRAFT_SPECIFICATION", "SUCCESS", s.contested().draftId()))
        .isEmpty();
  }

  /**
   * Section 4.7, order of checks: an activation takes the activation-scope lock before it checks
   * that If-Match is present, so one that loses the lock is 409, not 428.
   */
  @Test
  void activationWithoutIfMatchThatLosesTheActivationScopeLockIs409Not428() throws Exception {
    Scenario s = scenario("concurrent-modification-no-if-match");
    String correlationId = "corr-lost-lock-no-if-match";

    Contest contest =
        contest(
            s,
            () ->
                exchange(
                    HttpMethod.PATCH,
                    SPEC_BASE + "/draft/" + s.contested().draftId(),
                    null,
                    correlationId,
                    "{\"lifecycleStatus\":\"ACTIVE\"}"));

    assertLostLock(contest, correlationId);
    assertOneFailureAudit(correlationId, "PATCH_DRAFT_SPECIFICATION", s.contested().draftId());
    assertThat(row(s.specKey(), s.contested().draftId()).getEtag())
        .isEqualTo(bare(s.contested().etag()));
  }

  /**
   * Section 4.7, order of checks: the ETag comparison is made after the lock is taken, so a request
   * with a stale If-Match that loses the lock is 409, not 412.
   */
  @Test
  void requestWithAStaleIfMatchThatLosesTheLockIs409Not412() throws Exception {
    Scenario s = scenario("concurrent-modification-stale-if-match");
    String correlationId = "corr-lost-lock-stale-if-match";
    ResponseEntity<String> rename =
        exchange(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + s.contested().draftId(),
            s.contested().etag(),
            null,
            "{\"name\":\"Renamed Before The Race\"}");
    assertThat(rename.getStatusCode().value()).isEqualTo(200);
    String staleEtag = s.contested().etag();
    assertThat(rename.getHeaders().getETag()).isNotEqualTo(staleEtag);

    Contest contest =
        contest(
            s,
            () ->
                exchange(
                    HttpMethod.PUT,
                    SPEC_BASE + "/draft/" + s.contested().draftId(),
                    staleEtag,
                    correlationId,
                    putBody(s.specKey(), "Replaced With A Stale ETag")));

    assertLostLock(contest, correlationId);
    assertOneFailureAudit(correlationId, "REPLACE_DRAFT_SPECIFICATION", s.contested().draftId());
    assertThat(row(s.specKey(), s.contested().draftId()).getEtag())
        .isEqualTo(bare(rename.getHeaders().getETag()));
  }

  /**
   * Premise of the handler mapping, not a behaviour change: two transactions that take two rows in
   * opposite order make H2 elect one a deadlock victim (error 40001), and the victim's exception is
   * a {@code PessimisticLockingFailureException}, so it reaches the same handler as a lock-wait
   * timeout. Passes today.
   */
  @Test
  void aDeadlockVictimIsAPessimisticLockingFailure() throws Exception {
    CreatedDraft first =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "concurrent-modification-deadlock-1");
    CreatedDraft second =
        createDraft(FunctionalTestJwtSupport.devopsToken(), "concurrent-modification-deadlock-2");
    CyclicBarrier bothHoldTheirFirstRow = new CyclicBarrier(2);
    TransactionTemplate tx = new TransactionTemplate(transactionManager);

    Future<Throwable> firstThread =
        pool.submit(
            () -> lockInOrder(tx, bothHoldTheirFirstRow, first.draftId(), second.draftId()));
    Future<Throwable> secondThread =
        pool.submit(
            () -> lockInOrder(tx, bothHoldTheirFirstRow, second.draftId(), first.draftId()));
    List<Throwable> failures = new ArrayList<>();
    for (Future<Throwable> thread : List.of(firstThread, secondThread)) {
      Throwable failure = thread.get(30, TimeUnit.SECONDS);
      if (failure != null) {
        failures.add(failure);
      }
    }

    assertThat(failures).as("exactly one transaction is the deadlock victim").hasSize(1);
    Throwable victim = failures.get(0);
    assertThat(victim).isInstanceOf(PessimisticLockingFailureException.class);
    assertThat(sqlErrorCodes(victim)).as("H2 deadlock victim error").contains(40001);
  }

  /**
   * Locks {@code firstRow}, waits for the other thread to hold its own, then locks {@code next}.
   */
  private Throwable lockInOrder(
      TransactionTemplate tx, CyclicBarrier barrier, String firstRow, String next) {
    try {
      tx.executeWithoutResult(
          status -> {
            repository.findByDraftIdForUpdate(firstRow);
            try {
              barrier.await(10, TimeUnit.SECONDS);
            } catch (Exception e) {
              throw new IllegalStateException("The other transaction never took its first row", e);
            }
            repository.findByDraftIdForUpdate(next);
          });
      return null;
    } catch (RuntimeException e) {
      return e;
    }
  }

  private static List<Integer> sqlErrorCodes(Throwable throwable) {
    List<Integer> codes = new ArrayList<>();
    for (Throwable t = throwable; t != null; t = t.getCause()) {
      if (t instanceof SQLException sql) {
        codes.add(sql.getErrorCode());
      }
    }
    return codes;
  }

  /**
   * Creates the scenario, arms the pause, starts the activation of {@code toActivate} and waits
   * until it holds the activation-scope locks, sends {@code competing} from this thread (it waits
   * for the lock and loses), then releases the activation and requires it to complete with 200.
   */
  private Contest contest(Scenario s, Supplier<ResponseEntity<String>> competing) throws Exception {
    Map<String, String> before = snapshot(s.specKey());
    long outboxBefore = outboxRepository.count();
    double dbErrorsBefore = counterValue("id_ms_db_error_count");
    double breakerOpensBefore = counterValue("id_ms_db_circuit_breaker_open_count");
    activationLockPause.arm();
    Future<ResponseEntity<String>> activation =
        pool.submit(
            () ->
                exchange(
                    HttpMethod.PUT,
                    SPEC_BASE + "/draft/" + s.toActivate().draftId(),
                    s.toActivate().etag(),
                    null,
                    activationBody(s.specKey())));
    ResponseEntity<String> loser;
    long loserMillis;
    Map<String, String> whileHeld;
    long outboxWhileHeld;
    double dbErrorsAfter;
    double breakerOpensAfter;
    try {
      activationLockPause.awaitLockAcquired();
      long started = System.nanoTime();
      loser = competing.get();
      loserMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      whileHeld = snapshot(s.specKey());
      outboxWhileHeld = outboxRepository.count();
      dbErrorsAfter = counterValue("id_ms_db_error_count");
      breakerOpensAfter = counterValue("id_ms_db_circuit_breaker_open_count");
    } finally {
      activationLockPause.release();
    }
    ResponseEntity<String> activationResponse = activation.get(30, TimeUnit.SECONDS);
    LOG.info("Lost-lock contest for {}: loser waited {} ms", s.specKey(), loserMillis);
    assertThat(activationResponse.getStatusCode().value())
        .as("the winning activation completes normally, body: %s", activationResponse.getBody())
        .isEqualTo(200);
    return new Contest(
        loser,
        activationResponse,
        loserMillis,
        before,
        whileHeld,
        outboxBefore,
        outboxWhileHeld,
        dbErrorsBefore,
        dbErrorsAfter,
        breakerOpensBefore,
        breakerOpensAfter);
  }

  private void assertLostLock(Contest contest, String correlationId) {
    ResponseEntity<String> response = contest.loser();
    assertThat(response.getStatusCode().value())
        .as("the request that lost the lock, body: %s", response.getBody())
        .isEqualTo(409);
    JsonNode body = readTree(response.getBody());
    assertThat(body.path("code").asText()).isEqualTo("CONCURRENT_MODIFICATION");
    assertThat(body.path("reason").asText()).isEqualTo("CONCURRENT_MODIFICATION");
    assertThat(body.path("message").asText()).isEqualTo(MESSAGE);
    assertThat(body.path("status").asInt()).isEqualTo(409);
    assertThat(body.path("referenceError").asText())
        .isEqualTo("https://ime.example.com.au/errors/CONCURRENT_MODIFICATION");
    assertThat(body.path("@type").asText()).isEqualTo("Error");
    HttpHeaders headers = response.getHeaders();
    assertThat(headers.getContentType()).isNotNull();
    assertThat(headers.getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
    assertThat(headers.getFirst(HttpHeaders.CONTENT_LANGUAGE)).isEqualTo("en-AU");
    assertThat(headers.getFirst("X-Platform-Extension")).isEqualTo("true");
    assertThat(headers.getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
    assertThat(headers.getFirst("X-Correlation-Id")).isEqualTo(correlationId);
    assertThat(headers.containsHeader(HttpHeaders.RETRY_AFTER)).as("no Retry-After").isFalse();
    assertThat(contest.loserMillis())
        .as("the loser waited for the lock rather than failing at once")
        .isGreaterThanOrEqualTo(250);
    assertThat(contest.recordsWhileLockHeld())
        .as("no specification record changed because of the loser")
        .isEqualTo(contest.recordsBefore());
    assertThat(contest.outboxWhileLockHeld())
        .as("no webhook outbox row was written by the loser")
        .isEqualTo(contest.outboxBefore());
    assertThat(contest.dbErrorsAfter()).isEqualTo(contest.dbErrorsBefore());
    assertThat(contest.breakerOpensAfter()).isEqualTo(contest.breakerOpensBefore());
  }

  private void assertOneFailureAudit(String correlationId, String operation, String resourceId) {
    List<IdMsAuditRecord> rows =
        auditRepository.findAll().stream()
            .filter(record -> correlationId.equals(record.getCorrelationId()))
            .toList();
    assertThat(rows)
        .as("every audit row for the loser's correlation id: one FAILURE, no SUCCESS")
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getResult()).isEqualTo("FAILURE");
              assertThat(record.getReasonCode()).isEqualTo("CONCURRENT_MODIFICATION");
              assertThat(record.getOperation()).isEqualTo(operation);
              assertThat(record.getResourceId()).isEqualTo(resourceId);
              assertThat(record.getSpecKey()).isNull();
              assertThat(record.getVersion()).isNull();
              assertThat(record.getPreviousLifecycleStatus()).isNull();
              assertThat(record.getNewLifecycleStatus()).isNull();
              assertThat(record.getCallerIdentity()).isNotBlank();
            });
  }

  private List<IdMsAuditRecord> auditRowsWith(String operation, String result, String resourceId) {
    return auditRepository.findAll().stream()
        .filter(record -> operation.equals(record.getOperation()))
        .filter(record -> result.equals(record.getResult()))
        .filter(record -> resourceId.equals(record.getResourceId()))
        .toList();
  }

  private Scenario scenario(String specKey) {
    String devops = FunctionalTestJwtSupport.devopsToken();
    CreatedDraft activeDraft = createDraft(devops, specKey);
    ActivatedSpecification active =
        activateDraft(devops, activeDraft.draftId(), activeDraft.etag(), specKey);
    CreatedDraft toActivate = createDraft(devops, specKey);
    CreatedDraft contested = createDraft(devops, specKey);
    return new Scenario(specKey, activeDraft, active, toActivate, contested);
  }

  private Map<String, String> snapshot(String specKey) {
    return repository.findBySpecKeyOrderByCreatedAtAsc(specKey).stream()
        .collect(
            Collectors.toMap(
                IntentSpecificationRecord::getDraftId,
                r -> r.getLifecycleStatus() + "|" + r.getEtag() + "|" + r.getResourceBody()));
  }

  private IntentSpecificationRecord row(String specKey, String draftId) {
    return repository.findBySpecKeyOrderByCreatedAtAsc(specKey).stream()
        .filter(r -> draftId.equals(r.getDraftId()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no record for draft " + draftId));
  }

  /** The ETag header value is quoted; the persisted ETag is not. */
  private static String bare(String etagHeader) {
    return etagHeader.replace("\"", "");
  }

  private double counterValue(String meterName) {
    Counter counter = meterRegistry.find(meterName).counter();
    return counter == null ? 0d : counter.count();
  }

  private ResponseEntity<String> exchange(
      HttpMethod method, String path, String ifMatch, String correlationId, String body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    if (body != null) {
      headers.setContentType(
          method == HttpMethod.PATCH
              ? MediaType.valueOf("application/merge-patch+json")
              : MediaType.APPLICATION_JSON);
    }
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

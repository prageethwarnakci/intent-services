package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * ID-AC-024 and specification section 4.7 against the real database: the lost locks that H2 cannot
 * show. Another session holds (1) an exclusive lock on the whole specification table, so a {@code
 * GET} waits longer than the lock timeout, (2) the create lock of a plain id, so a draft {@code
 * POST} waits for it, and (3) the row lock of the track's NaaS mapping record, so a draft {@code
 * POST} that joins the track waits for it. Each is answered {@code 409 CONCURRENT_MODIFICATION}
 * with the governed headers and no {@code Retry-After}, changes nothing, writes one FAILURE audit
 * record with the request's correlation id, and leaves the outage counters where they were; the
 * same request succeeds once the lock is free. The class is skipped, not passed, on a machine
 * without Docker.
 */
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class LostLockPostgresFunctionalTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";
  private static final String LOCK = "select pg_advisory_xact_lock(hashtextextended(?, 0))";
  private static final String MESSAGE =
      "The request conflicted with a concurrent change to the same IntentSpecification and was not"
          + " applied. Re-read the resource and retry with its current ETag.";

  @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.4");

  @Autowired private IdMsAuditRepository auditRepository;
  @Autowired private MeterRegistry meterRegistry;

  @DynamicPropertySource
  static void application(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    registry.add("spring.flyway.locations", () -> "classpath:db/migration,classpath:db/{vendor}");
    registry.add("spring.flyway.postgresql.transactional-lock", () -> "false");
    registry.add(
        "spring.datasource.hikari.connection-init-sql",
        () -> "SET lock_timeout = 1000; SET statement_timeout = 30000");
  }

  private static Connection session() throws SQLException {
    Connection connection =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    connection.setAutoCommit(false);
    return connection;
  }

  private static String newKey() {
    return "ll" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  private ResponseEntity<String> send(
      HttpMethod method, String path, String correlationId, String body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.set("X-Correlation-Id", correlationId);
    if (body != null) {
      headers.setContentType(MediaType.APPLICATION_JSON);
    }
    return restTemplate.exchange(url(path), method, new HttpEntity<>(body, headers), String.class);
  }

  private ResponseEntity<String> create(
      String specKey, String naasId, String version, String correlationId) {
    ObjectNode body = JSON.createObjectNode();
    body.put("specKey", specKey);
    body.put("naasId", naasId);
    body.put("version", version);
    body.put("name", "Lost Lock " + specKey);
    return send(HttpMethod.POST, BASE, correlationId, body.toString());
  }

  private double counter(String name) {
    Counter counter = meterRegistry.find(name).counter();
    return counter == null ? 0d : counter.count();
  }

  /** The governed 409 of section 4.7, and the outage counters left where they were. */
  private void assertLostLock(ResponseEntity<String> response, String correlationId, long millis) {
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(409);
    JsonNode body = readTree(response.getBody());
    assertThat(body.path("code").asText()).isEqualTo("CONCURRENT_MODIFICATION");
    assertThat(body.path("reason").asText()).isEqualTo("CONCURRENT_MODIFICATION");
    assertThat(body.path("message").asText()).isEqualTo(MESSAGE);
    assertThat(body.path("status").asInt()).isEqualTo(409);
    assertThat(body.path("referenceError").asText())
        .isEqualTo("https://ime.example.com.au/errors/CONCURRENT_MODIFICATION");
    assertThat(body.path("@type").asText()).isEqualTo("Error");
    HttpHeaders headers = response.getHeaders();
    assertThat(headers.getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
    assertThat(headers.getFirst(HttpHeaders.CONTENT_LANGUAGE)).isEqualTo("en-AU");
    assertThat(headers.getFirst("X-Platform-Extension")).isEqualTo("true");
    assertThat(headers.getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
    assertThat(headers.getFirst("X-Correlation-Id")).isEqualTo(correlationId);
    assertThat(headers.containsHeader(HttpHeaders.RETRY_AFTER)).as("no Retry-After").isFalse();
    assertThat(millis).as("the request waited for the lock timeout").isGreaterThanOrEqualTo(900);
  }

  private IdMsAuditRecord onlyFailureRecord(String correlationId) {
    List<IdMsAuditRecord> rows =
        auditRepository.findAll().stream()
            .filter(row -> correlationId.equals(row.getCorrelationId()))
            .toList();
    assertThat(rows).as("every audit record of the request").hasSize(1);
    IdMsAuditRecord row = rows.get(0);
    assertThat(row.getResult()).isEqualTo("FAILURE");
    assertThat(row.getReasonCode()).isEqualTo("CONCURRENT_MODIFICATION");
    return row;
  }

  private long rowsOf(String specKey) {
    return naasFixtureJdbc.queryForObject(
        "select count(*) from intent_specification where spec_key = ?", Long.class, specKey);
  }

  // --- a GET while the database holds a lock on the table --------------------------------------

  @Test
  void aGetWhileTheTableIsLockedForLongerThanTheLockTimeoutIs409WithItsFailureRecord()
      throws Exception {
    String correlationId = "corr-table-lock-get-" + UUID.randomUUID();
    double errorsBefore = counter("id_ms_db_error_count");
    double opensBefore = counter("id_ms_db_circuit_breaker_open_count");
    ResponseEntity<String> lost;
    long millis;
    try (Connection holder = session()) {
      holder.createStatement().execute("lock table intent_specification in access exclusive mode");
      long started = System.nanoTime();
      lost = send(HttpMethod.GET, BASE + "?offset=0&limit=5", correlationId, null);
      millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      holder.rollback();
    }

    assertLostLock(lost, correlationId, millis);
    IdMsAuditRecord record = onlyFailureRecord(correlationId);
    assertThat(record.getCallerIdentity()).isNotBlank();
    assertThat(counter("id_ms_db_error_count")).isEqualTo(errorsBefore);
    assertThat(counter("id_ms_db_circuit_breaker_open_count")).isEqualTo(opensBefore);
    assertThat(
            send(
                    HttpMethod.GET,
                    BASE + "?offset=0&limit=5",
                    "corr-after-" + UUID.randomUUID(),
                    null)
                .getStatusCode()
                .value())
        .as("the same request succeeds once the lock is free")
        .isEqualTo(200);
  }

  // --- a draft POST that loses the create lock -------------------------------------------------

  @Test
  void aDraftPostThatLosesTheCreateLockIs409AndStoresNothing() throws Exception {
    String key = newKey();
    String naasId = UUID.randomUUID().toString();
    String correlationId = "corr-create-lock-" + UUID.randomUUID();
    double errorsBefore = counter("id_ms_db_error_count");
    double opensBefore = counter("id_ms_db_circuit_breaker_open_count");
    ResponseEntity<String> lost;
    long millis;
    try (Connection holder = session();
        PreparedStatement lock = holder.prepareStatement(LOCK)) {
      lock.setString(1, "ispec-" + key);
      lock.execute();
      long started = System.nanoTime();
      lost = create(key, naasId, "v1.0.0", correlationId);
      millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      holder.rollback();
    }

    assertLostLock(lost, correlationId, millis);
    assertThat(onlyFailureRecord(correlationId).getOperation()).isEqualTo("CREATE_SPECIFICATION");
    assertThat(rowsOf(key)).as("no specification row").isZero();
    assertThat(
            naasFixtureJdbc.queryForObject(
                "select count(*) from naas_major_track where spec_key = ?", Long.class, key))
        .as("no track")
        .isZero();
    assertThat(counter("id_ms_db_error_count")).isEqualTo(errorsBefore);
    assertThat(counter("id_ms_db_circuit_breaker_open_count")).isEqualTo(opensBefore);
    assertThat(
            create(key, naasId, "v1.0.0", "corr-retry-" + UUID.randomUUID())
                .getStatusCode()
                .value())
        .as("the same create succeeds once the lock is free")
        .isEqualTo(201);
  }

  // --- a draft POST that joins a track and loses the lock on the mapping record ----------------

  @Test
  void aDraftPostThatJoinsATrackAndLosesTheMappingLockIs409AndStoresNothing() throws Exception {
    String key = newKey();
    String naasId = UUID.randomUUID().toString();
    assertThat(
            create(key, naasId, "v1.0.0", "corr-first-" + UUID.randomUUID())
                .getStatusCode()
                .value())
        .isEqualTo(201);
    String correlationId = "corr-mapping-lock-" + UUID.randomUUID();
    ResponseEntity<String> lost;
    long millis;
    try (Connection holder = session();
        PreparedStatement lock =
            holder.prepareStatement(
                "select spec_id from naas_major_track where naas_id = ? for update")) {
      lock.setString(1, naasId);
      try (ResultSet result = lock.executeQuery()) {
        assertThat(result.next()).as("the mapping record is locked by this session").isTrue();
      }
      long started = System.nanoTime();
      lost = create(key, naasId, "v1.1.0", correlationId);
      millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      holder.rollback();
    }

    assertLostLock(lost, correlationId, millis);
    assertThat(onlyFailureRecord(correlationId).getOperation()).isEqualTo("CREATE_SPECIFICATION");
    assertThat(
            naasFixtureJdbc.queryForList(
                "select version from intent_specification where spec_key = ? order by version",
                String.class,
                key))
        .as("only the first DRAFT is stored")
        .containsExactly("v1.0.0");
    assertThat(
            create(key, naasId, "v1.1.0", "corr-retry-" + UUID.randomUUID())
                .getStatusCode()
                .value())
        .as("the same create succeeds once the lock is free")
        .isEqualTo(201);
  }
}

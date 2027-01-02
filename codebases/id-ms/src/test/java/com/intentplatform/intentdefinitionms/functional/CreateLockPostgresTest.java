package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The create lock on the plain id (OpenSpec change {@code feat-1770-id-ms-major-tracks}, task 5.5;
 * ID MS specification section 3.19, Create; design brief sections 5.3 and 6; ID-AC-043). Every
 * create of one {@code specKey} takes the transaction-scoped advisory lock of the plain id {@code
 * ispec-<slug>} first and the row of the track after it. H2 has no advisory lock, so the test runs
 * against the real database with the real migrations and reads what PostgreSQL itself reports:
 * {@code pg_try_advisory_xact_lock} from another session, and {@code pg_locks} for a waiting
 * request.
 *
 * <p>The class is skipped, not passed, on a machine without Docker.
 */
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class CreateLockPostgresTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";
  private static final String TRY_LOCK = "select pg_try_advisory_xact_lock(hashtextextended(?, 0))";
  private static final String LOCK = "select pg_advisory_xact_lock(hashtextextended(?, 0))";

  @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.4");

  @Autowired private JdbcTemplate jdbc;

  @DynamicPropertySource
  static void application(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    registry.add("spring.flyway.locations", () -> "classpath:db/migration,classpath:db/{vendor}");
    registry.add("spring.flyway.postgresql.transactional-lock", () -> "false");
  }

  @AfterEach
  void dropTrigger() {
    jdbc.execute("drop trigger if exists lock_probe_delay on intent_specification");
    jdbc.execute("drop function if exists lock_probe_delay_fn()");
  }

  private static Connection session() throws SQLException {
    return DriverManager.getConnection(
        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
  }

  private static String newKey() {
    return "lock-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  private static String plainIdOf(String specKey) {
    return "ispec-" + specKey;
  }

  private ResponseEntity<String> create(String specKey, String naasId, String version) {
    ObjectNode body = JSON.createObjectNode();
    body.put("specKey", specKey);
    body.put("naasId", naasId);
    body.put("version", version);
    body.put("name", "Name " + specKey);
    HttpEntity<String> request = withAuth(FunctionalTestJwtSupport.busopsToken(), body.toString());
    return restTemplate.exchange(url(BASE), HttpMethod.POST, request, String.class);
  }

  /** True when this session takes the lock at once; the lock is released when the session ends. */
  private static boolean tryLock(Connection session, String plainId) throws SQLException {
    try (PreparedStatement statement = session.prepareStatement(TRY_LOCK)) {
      statement.setString(1, plainId);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getBoolean(1);
      }
    }
  }

  private int waitingAdvisoryLocks() {
    return jdbc.queryForObject(
        "select count(*) from pg_locks where locktype = 'advisory' and not granted", Integer.class);
  }

  private void awaitWaitingAdvisoryLock() throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (waitingAdvisoryLocks() == 0) {
      assertThat(System.nanoTime()).as("a create waits for the advisory lock").isLessThan(deadline);
      Thread.sleep(50);
    }
  }

  @Test
  @DisplayName(
      "ID-AC-043: while a create holds the create lock of a plain id, another session cannot take it")
  void aCreateHoldsTheLockOfItsPlainIdUntilItCommits() throws Exception {
    String key = newKey();
    // The insert of the DRAFT row sleeps inside the create's transaction, after the create lock
    // was taken, so the lock is observable for about three seconds.
    jdbc.execute(
        "create or replace function lock_probe_delay_fn() returns trigger language plpgsql as $$"
            + " begin perform pg_sleep(3); return new; end $$");
    jdbc.execute(
        "create trigger lock_probe_delay before insert on intent_specification"
            + " for each row execute function lock_probe_delay_fn()");

    CompletableFuture<ResponseEntity<String>> create =
        CompletableFuture.supplyAsync(() -> create(key, UUID.randomUUID().toString(), "v1.0.0"));
    try (Connection other = session()) {
      other.setAutoCommit(false);
      boolean taken = true;
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      // The create may not have reached the lock yet: poll until the lock is refused.
      while (taken && System.nanoTime() < deadline) {
        taken = tryLock(other, plainIdOf(key));
        if (taken) {
          other.rollback();
          Thread.sleep(20);
        }
      }
      assertThat(taken)
          .as("a second session cannot take the create lock while the first create holds it")
          .isFalse();
      assertThat(create.isDone()).as("the create has not committed yet").isFalse();
      assertThat(tryLock(other, plainIdOf(newKey())))
          .as("the lock belongs to the plain id and no other")
          .isTrue();
      other.rollback();
    }

    ResponseEntity<String> answer = create.get(60, TimeUnit.SECONDS);
    assertThat(answer.getStatusCode().value()).as(answer.getBody()).isEqualTo(201);
    try (Connection other = session()) {
      other.setAutoCommit(false);
      assertThat(tryLock(other, plainIdOf(key)))
          .as("the create lock is released when the create commits")
          .isTrue();
      other.rollback();
    }
  }

  @Test
  @DisplayName(
      "ID-AC-043: a create waits on the create lock before it locks the track row, then completes once the lock is free")
  void aCreateTakesTheCreateLockBeforeTheTrackRow() throws Exception {
    String key = newKey();
    String naasId = UUID.randomUUID().toString();
    assertThat(create(key, naasId, "v1.0.0").getStatusCode().value()).isEqualTo(201);

    try (Connection holder = session();
        Connection probe = session()) {
      holder.setAutoCommit(false);
      probe.setAutoCommit(false);
      try (PreparedStatement statement = holder.prepareStatement(LOCK)) {
        statement.setString(1, plainIdOf(key));
        statement.execute();
      }

      CompletableFuture<ResponseEntity<String>> joining =
          CompletableFuture.supplyAsync(() -> create(key, naasId, "v1.1.0"));
      awaitWaitingAdvisoryLock();
      assertThat(joining.isDone()).as("the create waits for the held lock").isFalse();

      // A create that joins the track locks its row for update, after the create lock. The waiting
      // create has not reached that point, so the row is free to another session.
      try (PreparedStatement statement =
          probe.prepareStatement(
              "select spec_id from naas_major_track where naas_id = ? for update nowait")) {
        statement.setString(1, naasId);
        try (ResultSet result = statement.executeQuery()) {
          assertThat(result.next())
              .as("the waiting create has not yet locked the track row")
              .isTrue();
        }
      }
      probe.rollback();

      holder.commit();
      ResponseEntity<String> answer = joining.get(60, TimeUnit.SECONDS);
      assertThat(answer.getStatusCode().value()).as(answer.getBody()).isEqualTo(201);
    }
    assertThat(
            jdbc.queryForList(
                "select version from intent_specification where spec_key = ? order by version",
                String.class,
                key))
        .isEqualTo(List.of("v1.0.0", "v1.1.0"));
  }
}

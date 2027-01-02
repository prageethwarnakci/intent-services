package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Concurrent creates on PostgreSQL (OpenSpec change {@code feat-1770-id-ms-major-tracks}, task 2.2;
 * ID MS specification section 3.19, Create; design brief sections 5.3 and 6; ID-AC-043, ID-AC-151,
 * ID-AC-165). H2 cannot show the advisory lock of the create or the way PostgreSQL waits on a
 * unique index, so these races run against the real database with the real migrations.
 *
 * <p>Each race starts two requests from two threads at one moment. A trigger that sleeps on the
 * insert of the table under test holds the first transaction open long enough that the second
 * request has read, or is waiting on the lock, while the first has not committed; without it the
 * first request could finish before the second begins and no race would be tried. No answer may be
 * a {@code 500}.
 *
 * <p>The class is skipped, not passed, on a machine without Docker. The image is {@code
 * postgres:18.4}, the version the platform pins. The limit of a track is 2 here.
 */
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = "intent.track.max-drafts=2")
class CreateMajorTrackRacePostgresTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";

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
  void dropTriggers() {
    for (String table : List.of("naas_major_track", "intent_specification")) {
      jdbc.execute("drop trigger if exists race_delay on " + table);
    }
    jdbc.execute("drop function if exists race_delay_fn()");
  }

  /**
   * Makes each insert into the table sleep before it is written, inside the insert's transaction.
   */
  private void delayInsertsInto(String table) {
    jdbc.execute(
        "create or replace function race_delay_fn() returns trigger language plpgsql as $$ begin"
            + " perform pg_sleep(1.5); return new; end $$");
    jdbc.execute(
        "create trigger race_delay before insert on "
            + table
            + " for each row execute function race_delay_fn()");
  }

  private static String newKey() {
    return "race-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  private static ObjectNode body(String specKey, String naasId, String version) {
    ObjectNode node = JSON.createObjectNode();
    node.put("specKey", specKey);
    node.put("naasId", naasId);
    node.put("version", version);
    node.put("name", "Name " + specKey);
    return node;
  }

  private ResponseEntity<String> post(ObjectNode body) {
    HttpEntity<String> request = withAuth(FunctionalTestJwtSupport.busopsToken(), body.toString());
    return restTemplate.exchange(url(BASE), HttpMethod.POST, request, String.class);
  }

  private void createdOnce(String specKey, String naasId, String version) {
    assertThat(post(body(specKey, naasId, version)).getStatusCode().value()).isEqualTo(201);
  }

  /** Sends both bodies at one moment from two threads and returns the two answers. */
  private List<ResponseEntity<String>> race(ObjectNode first, ObjectNode second) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      CountDownLatch ready = new CountDownLatch(2);
      CountDownLatch go = new CountDownLatch(1);
      List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
      for (ObjectNode request : List.of(first, second)) {
        Callable<ResponseEntity<String>> call =
            () -> {
              ready.countDown();
              go.await();
              return post(request);
            };
        futures.add(pool.submit(call));
      }
      assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
      go.countDown();
      List<ResponseEntity<String>> answers = new ArrayList<>();
      for (Future<ResponseEntity<String>> future : futures) {
        answers.add(future.get(90, TimeUnit.SECONDS));
      }
      return answers;
    } finally {
      pool.shutdownNow();
    }
  }

  private static int count(List<ResponseEntity<String>> answers, int status) {
    return (int) answers.stream().filter(a -> a.getStatusCode().value() == status).count();
  }

  private ResponseEntity<String> theOneThatIsNot(List<ResponseEntity<String>> answers, int status) {
    return answers.stream()
        .filter(a -> a.getStatusCode().value() != status)
        .findFirst()
        .orElseThrow();
  }

  private void assertNo500(List<ResponseEntity<String>> answers) {
    assertThat(answers)
        .as("no answer is a server error: %s", answers)
        .noneMatch(a -> a.getStatusCode().is5xxServerError());
  }

  @Test
  @DisplayName(
      "ID-AC-165: one new naasId claimed by two specKeys at once gives one 201 and one 409 VERSION_CONFLICT")
  void oneNaasIdClaimedByTwoSpecKeys() throws Exception {
    delayInsertsInto("naas_major_track");
    String naasId = UUID.randomUUID().toString();
    String keyA = newKey();
    String keyB = newKey();

    List<ResponseEntity<String>> answers =
        race(body(keyA, naasId, "v1.0.0"), body(keyB, naasId, "v1.0.0"));

    assertNo500(answers);
    assertThat(count(answers, 201)).as(answers.toString()).isEqualTo(1);
    ResponseEntity<String> loser = theOneThatIsNot(answers, 201);
    assertThat(loser.getStatusCode().value()).as(loser.getBody()).isEqualTo(409);
    JsonNode error = readTree(loser.getBody());
    assertThat(error.path("code").asText()).isEqualTo("VERSION_CONFLICT");
    assertThat(error.path("reason").asText()).isEqualTo("VERSION_CONFLICT");
    assertThat(
            jdbc.queryForObject(
                "select count(*) from naas_major_track where naas_id = ?", Integer.class, naasId))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "select count(*) from intent_specification where naas_id = ?",
                Integer.class,
                naasId))
        .isEqualTo(1);
  }

  @Test
  @DisplayName(
      "ID-AC-065: two creates of the next major at once give one 201 and one 422 VERSION_INVALID")
  void twoCreatesOfTheNextMajor() throws Exception {
    String key = newKey();
    createdOnce(key, UUID.randomUUID().toString(), "v1.0.0");
    delayInsertsInto("naas_major_track");
    String naasIdA = UUID.randomUUID().toString();
    String naasIdB = UUID.randomUUID().toString();

    List<ResponseEntity<String>> answers =
        race(body(key, naasIdA, "v2.0.0"), body(key, naasIdB, "v2.0.0"));

    assertNo500(answers);
    assertThat(count(answers, 201)).as(answers.toString()).isEqualTo(1);
    ResponseEntity<String> loser = theOneThatIsNot(answers, 201);
    assertThat(loser.getStatusCode().value()).as(loser.getBody()).isEqualTo(422);
    assertThat(readTree(loser.getBody()).path("reason").asText()).isEqualTo("VERSION_INVALID");
    assertThat(
            jdbc.queryForObject(
                "select count(*) from naas_major_track where spec_key = ?", Integer.class, key))
        .isEqualTo(2);
  }

  @Test
  @DisplayName(
      "ID-AC-043: two creates of one version in one track at once give one 201 and one 422 VERSION_IN_USE")
  void twoCreatesOfOneVersion() throws Exception {
    String key = newKey();
    String naasId = UUID.randomUUID().toString();
    createdOnce(key, naasId, "v1.0.0");
    delayInsertsInto("intent_specification");

    List<ResponseEntity<String>> answers =
        race(body(key, naasId, "v1.1.0"), body(key, naasId, "v1.1.0"));

    assertNo500(answers);
    assertThat(count(answers, 201)).as(answers.toString()).isEqualTo(1);
    ResponseEntity<String> loser = theOneThatIsNot(answers, 201);
    assertThat(loser.getStatusCode().value()).as(loser.getBody()).isEqualTo(422);
    assertThat(readTree(loser.getBody()).path("reason").asText()).isEqualTo("VERSION_IN_USE");
    assertThat(
            jdbc.queryForObject(
                "select count(*) from intent_specification where spec_key = ?", Integer.class, key))
        .isEqualTo(2);
  }

  @Test
  @DisplayName(
      "ID-AC-151: a track with room for one more and two creates at once gives one 201 and one DRAFT_LIMIT_REACHED")
  void twoCreatesForTheLastPlace() throws Exception {
    String key = newKey();
    String naasId = UUID.randomUUID().toString();
    createdOnce(key, naasId, "v1.0.0");
    delayInsertsInto("intent_specification");

    List<ResponseEntity<String>> answers =
        race(body(key, naasId, "v1.1.0"), body(key, naasId, "v1.2.0"));

    assertNo500(answers);
    assertThat(count(answers, 201)).as(answers.toString()).isEqualTo(1);
    ResponseEntity<String> loser = theOneThatIsNot(answers, 201);
    assertThat(loser.getStatusCode().value()).as(loser.getBody()).isEqualTo(422);
    assertThat(readTree(loser.getBody()).path("reason").asText()).isEqualTo("DRAFT_LIMIT_REACHED");
    assertThat(
            jdbc.queryForObject(
                "select count(*) from intent_specification where spec_key = ?", Integer.class, key))
        .isEqualTo(2);
  }
}

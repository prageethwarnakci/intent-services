package com.intentplatform.intentcontrollerms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentcontrollerms.functional.support.FakeRedisServer;
import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.functional.support.RedisCacheFunctionalTestBase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * RED for review finding CR-002 on OpenSpec {@code cache-refresh-at-lifecycle} tasks 2.4/2.5
 * (ADR-019 rule 11): {@code lifecycleStatus} is normalised once (trimmed, any letter case) before
 * both the cache key and the source query, so whether a request is valid never depends on whether
 * an equal request was cached before. Today the key is normalised but the query is not, so a cold
 * {@code " Active "} fails while the same request after an {@code Active} list is cached succeeds.
 *
 * <p>IC-AC-017: an invalid status answers 400 BAD_REQUEST (no Retry-After) both cold and warm, and
 * never reaches Redis.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iccachestatusnorm;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.external.redis.enabled=true",
      "intent.external.redis.host=127.0.0.1",
      "intent.external.redis.namespace=intent",
      "intent.external.redis.connect-timeout=500ms",
      "intent.external.redis.command-timeout=200ms"
    })
class RedisCacheLifecycleStatusNormalisationFunctionalTest extends RedisCacheFunctionalTestBase {

  private static final FakeRedisServer REDIS = FakeRedisServer.start();

  @DynamicPropertySource
  static void redisPort(DynamicPropertyRegistry registry) {
    registry.add("intent.external.redis.port", REDIS::port);
  }

  @AfterAll
  static void stopRedis() {
    REDIS.close();
  }

  @Override
  protected FakeRedisServer redis() {
    return REDIS;
  }

  @Test
  @DisplayName("CR-002 cold: ' Active ', ACTIVE, active and Active all answer 200 with one result")
  void coldWhitespaceAndCaseVariantsAnswerTheSameList() {
    String id = seedIntent("INT-SN-A", "Alpha");

    ResponseEntity<String> padded = getStatus(" Active ");
    ResponseEntity<String> upper = getStatus("ACTIVE");
    ResponseEntity<String> lower = getStatus("active");
    ResponseEntity<String> mixed = getStatus("Active");
    ResponseEntity<String> tabbed = getStatus("\tactive\t");

    assertThat(padded.getStatusCode().value())
        .as("cold ' Active ' (body: %s)", padded.getBody())
        .isEqualTo(200);
    assertThat(tabbed.getStatusCode().value()).as("cold tab-padded 'active'").isEqualTo(200);
    assertThat(upper.getStatusCode().value()).as("cold ACTIVE").isEqualTo(200);
    assertThat(lower.getStatusCode().value()).as("cold active").isEqualTo(200);
    assertThat(mixed.getStatusCode().value()).as("cold Active").isEqualTo(200);
    assertThat(padded.getBody()).as("' Active ' result").contains(id).isEqualTo(mixed.getBody());
    assertThat(upper.getBody()).as("ACTIVE result").isEqualTo(mixed.getBody());
    assertThat(lower.getBody()).as("active result").isEqualTo(mixed.getBody());
    assertThat(redis().keysContaining(INTENT_LIST_KEYS))
        .as("one list entry for every spelling of the same status")
        .hasSize(1);
  }

  @Test
  @DisplayName("CR-002 warm: after an Active list is cached, ' Active ' answers 200 with the same")
  void warmWhitespaceVariantAnswersTheSameList() {
    String id = seedIntent("INT-SN-B", "Bravo");
    ResponseEntity<String> cached = getStatus("Active");

    ResponseEntity<String> padded = getStatus(" Active ");

    assertThat(cached.getStatusCode().value()).as("Active").isEqualTo(200);
    assertThat(padded.getStatusCode().value()).as("warm ' Active '").isEqualTo(200);
    assertThat(padded.getBody()).as("' Active ' result").contains(id).isEqualTo(cached.getBody());
  }

  @Test
  @DisplayName("CR-002: a genuinely invalid status answers 400, padded cold and plain warm")
  void invalidStatusAnswersTheSameColdAndWarm() {
    seedIntent("INT-SN-C", "Charlie");

    ResponseEntity<String> coldPadded = getStatus(" NOT-A-STATUS ");
    getStatus("Active");
    ResponseEntity<String> warmPlain = getStatus("NOT-A-STATUS");

    assertThat(coldPadded.getStatusCode().value()).as("cold padded invalid status").isEqualTo(400);
    assertThat(warmPlain.getStatusCode().value()).as("warm plain invalid status").isEqualTo(400);
    assertThat(coldPadded.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
    assertThat(warmPlain.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
    assertThat(redis().keysContaining(INTENT_LIST_KEYS))
        .as("only the valid Active list is cached; the invalid value never reaches Redis")
        .hasSize(1)
        .noneMatch(key -> key.toUpperCase(java.util.Locale.ROOT).contains("NOT-A-STATUS"));
  }

  @Test
  @DisplayName("IC-AC-017: cold ' Degraded ' then warm 'Degraded' return the same ETag, no space")
  void coldPaddedThenWarmPlainStatusReturnTheSameWhitespaceFreeEtag() {
    seedIntent("INT-SN-D", "Delta");

    ResponseEntity<String> coldPadded = getStatus(" Degraded ");
    ResponseEntity<String> warmPlain = getStatus("Degraded");

    String paddedEtag = coldPadded.getHeaders().getFirst(HttpHeaders.ETAG);
    String plainEtag = warmPlain.getHeaders().getFirst(HttpHeaders.ETAG);
    assertThat(coldPadded.getStatusCode().value()).isEqualTo(200);
    assertThat(warmPlain.getStatusCode().value()).isEqualTo(200);
    assertThat(paddedEtag).isNotNull().doesNotContainPattern("\\s");
    assertThat(plainEtag).isEqualTo(paddedEtag);
  }

  @Test
  @DisplayName("IC-AC-018: a rejected list window answers 422 and never reaches Redis")
  void overCapWindowAnswers422AndIsNeverCached() {
    seedIntent("INT-SN-W", "Whiskey");

    ResponseEntity<String> overLimit = getWindow("limit=5001");
    ResponseEntity<String> overSum = getWindow("offset=1&limit=5000");
    ResponseEntity<String> huge = getWindow("offset=1&limit=2147483647");

    assertThat(overLimit.getStatusCode().value()).as("limit=5001").isEqualTo(422);
    assertThat(overSum.getStatusCode().value()).as("offset=1&limit=5000").isEqualTo(422);
    assertThat(huge.getStatusCode().value()).as("huge limit").isEqualTo(422);
    assertThat(overLimit.getBody()).contains("WINDOW_INVALID");
    assertThat(overLimit.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
    assertThat(redis().keysContaining(INTENT_LIST_KEYS))
        .as("a rejected window never writes a cache key")
        .isEmpty();
  }

  private ResponseEntity<String> getWindow(String query) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    return restTemplate.exchange(
        INTENT_BASE + "?" + query, HttpMethod.GET, new HttpEntity<Void>(headers), String.class);
  }

  /** Sends the status as a URI variable, so blanks reach the server percent-encoded. */
  private ResponseEntity<String> getStatus(String lifecycleStatus) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    return restTemplate.exchange(
        INTENT_BASE + "?limit=50&lifecycleStatus={status}",
        HttpMethod.GET,
        new HttpEntity<Void>(headers),
        String.class,
        lifecycleStatus);
  }
}

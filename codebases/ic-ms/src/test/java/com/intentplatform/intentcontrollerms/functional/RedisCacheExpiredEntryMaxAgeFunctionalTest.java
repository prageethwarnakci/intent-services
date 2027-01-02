package com.intentplatform.intentcontrollerms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentcontrollerms.functional.support.FakeRedisServer;
import com.intentplatform.intentcontrollerms.functional.support.RedisCacheFunctionalTestBase;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * RED for review finding CR-001 on OpenSpec {@code cache-refresh-at-lifecycle} tasks 2.4/2.5
 * (ADR-019 rule 9; specification 2.10 "the time the entry has left"): the entry is read from the
 * cache, then expires before the separate time-left ({@code PTTL}) call. The fake Redis clock is
 * moved past the end of the entry when the {@code PTTL} command arrives, so Redis answers {@code
 * -2}.
 *
 * <p>Two outcomes are valid: the stale cached body with {@code max-age=0} (no time left), or the
 * raced entry discarded and the answer read from the source with the full time. The one outcome
 * that is never valid is the stale body with a positive {@code max-age}, which lets a client keep
 * an already-expired answer for a whole new time.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iccacheexpiredrace;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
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
class RedisCacheExpiredEntryMaxAgeFunctionalTest extends RedisCacheFunctionalTestBase {

  private static final Pattern MAX_AGE = Pattern.compile("max-age=(\\d+)");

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
  @DisplayName(
      "CR-001: an intent that expires between the cache read and PTTL never gets the full 300"
          + " with its stale body")
  void intentExpiringBeforePttlIsNotServedStaleWithFullMaxAge() {
    String id = seedIntent("INT-RACE-A", "Alpha");
    String path = INTENT_BASE + "/" + id;
    get(path);
    changeIntentNameInDatabase(id, "Beta");

    ResponseEntity<String> raced = getWithExpiryAtPttl(path);

    assertNotStaleWithTime(raced, "Alpha", "Beta", 300);
  }

  @Test
  @DisplayName(
      "CR-001: an intent list that expires between the cache read and PTTL never gets the full 60"
          + " with its stale body")
  void intentListExpiringBeforePttlIsNotServedStaleWithFullMaxAge() {
    String id = seedIntent("INT-RACE-B", "Stale-list");
    String path = INTENT_BASE + "?limit=200";
    get(path);
    changeIntentNameInDatabase(id, "Fresh-list");

    ResponseEntity<String> raced = getWithExpiryAtPttl(path);

    assertNotStaleWithTime(raced, "\"Stale-list\"", "\"Fresh-list\"", 60);
  }

  @Test
  @DisplayName(
      "CR-001: a single report that expires between the cache read and PTTL never gets the full"
          + " 300 with its stale body")
  void reportExpiringBeforePttlIsNotServedStaleWithFullMaxAge() {
    String intentId = seedIntent("INT-RACE-C", "Charlie");
    String reportId = seedReport(intentId);
    String path = INTENT_BASE + "/" + intentId + "/intentReport/" + reportId;
    get(path);
    changeReportInDatabase(reportId, "second");

    ResponseEntity<String> raced = getWithExpiryAtPttl(path);

    assertNotStaleWithTime(raced, "first", "second", 300);
  }

  @Test
  @DisplayName(
      "CR-001: a report list that expires between the cache read and PTTL never gets the full 60"
          + " with its stale body")
  void reportListExpiringBeforePttlIsNotServedStaleWithFullMaxAge() {
    String intentId = seedIntent("INT-RACE-D", "Delta");
    String reportId = seedReport(intentId);
    String path = INTENT_BASE + "/" + intentId + "/intentReport";
    get(path);
    changeReportInDatabase(reportId, "second");

    ResponseEntity<String> raced = getWithExpiryAtPttl(path);

    assertNotStaleWithTime(raced, "first", "second", 60);
  }

  @Test
  @DisplayName(
      "guard (passes today): a normal cache hit still carries the seconds left, not the full time")
  void aCacheHitWithoutTheRaceCarriesTheTimeLeft() {
    String path = INTENT_BASE + "/" + seedIntent("INT-RACE-E", "Echo");
    get(path);
    redis().advanceClock(Duration.ofSeconds(100));

    ResponseEntity<String> hit = get(path);

    assertThat(maxAge(hit))
        .as("served from the cache 100s after it was stored")
        .isBetween(199, 200);
  }

  // ---- helpers --------------------------------------------------------------------------------

  /** Reads {@code path}; the cached entry's time ends when the PTTL command arrives. */
  private ResponseEntity<String> getWithExpiryAtPttl(String path) {
    AtomicBoolean fired = new AtomicBoolean();
    redis()
        .onDataCommand(
            name -> {
              if ("PTTL".equals(name) && fired.compareAndSet(false, true)) {
                redis().advanceClock(Duration.ofHours(1));
              }
            });
    ResponseEntity<String> response = get(path);
    assertThat(fired).as("the read asked Redis for the time the entry has left (PTTL)").isTrue();
    return response;
  }

  private void changeReportInDatabase(String reportId, String summary) {
    jdbcTemplate.update(
        "update intent_report set report_body = ? where id = ?",
        "{\"summary\":\"" + summary + "\"}",
        reportId);
  }

  /**
   * Valid: stale body with {@code max-age=0}, or fresh body with the full time. Invalid: stale body
   * with a positive {@code max-age}.
   */
  private static void assertNotStaleWithTime(
      ResponseEntity<String> response, String staleMarker, String freshMarker, int fullTime) {
    String body = response.getBody() == null ? "" : response.getBody();
    int maxAge = maxAge(response);
    boolean fresh = body.contains(freshMarker);
    boolean stale = body.contains(staleMarker) && !fresh;
    assertThat(stale || fresh)
        .as(
            "the body is either the stale (%s) or the fresh (%s) value: %s",
            staleMarker, freshMarker, body)
        .isTrue();
    if (stale) {
      assertThat(maxAge)
          .as(
              "stale cached body whose entry expired before PTTL must carry max-age=0, got %d",
              maxAge)
          .isZero();
    } else {
      assertThat(maxAge)
          .as("fresh source body carries the full time (%d)", fullTime)
          .isBetween(fullTime - 1, fullTime);
    }
  }

  private static int maxAge(ResponseEntity<String> response) {
    String header = response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL);
    Matcher matcher = MAX_AGE.matcher(header == null ? "" : header);
    assertThat(matcher.find()).as("Cache-Control '%s' has a max-age", header).isTrue();
    return Integer.parseInt(matcher.group(1));
  }
}

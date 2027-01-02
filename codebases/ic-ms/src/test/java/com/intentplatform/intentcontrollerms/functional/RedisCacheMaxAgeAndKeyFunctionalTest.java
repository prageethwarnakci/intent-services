package com.intentplatform.intentcontrollerms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentcontrollerms.functional.support.FakeRedisServer;
import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.functional.support.RedisCacheFunctionalTestBase;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.assertj.core.api.SoftAssertions;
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
 * RED for OpenSpec {@code cache-refresh-at-lifecycle} task 2.4 (ic-ms; ADR-019 rules 14 and 15;
 * specification 2.10 Key and lookup): {@code Cache-Control: max-age} of a cached answer is the time
 * the entry has left, an answer from the source of truth carries the full cache time, and the list
 * key inputs are normalised where equal values give equal results. Mirrors id-ms {@code
 * RedisCacheMaxAgeAndKeyFunctionalTest}.
 *
 * <p>The time is aged with {@link FakeRedisServer#advanceClock}: the fake keeps the time to live of
 * an entry, answers {@code PTTL}/{@code TTL} from it and drops the entry when it ends. What this
 * cannot prove is how production reads the time left (a {@code PTTL} call or another way): the
 * assertions are on the header alone. The default times apply (300 seconds for a single item, 60
 * for a list); {@code max-age} is compared within one second because the wall clock keeps running
 * during a test. The intent list key rule: {@code lifecycleStatus} in any letter case is one value
 * ({@code IntentLifecycleStatus.fromExternalValue} ignores case), a blank {@code version} is the
 * same as none (the query ignores it), and a non-blank {@code version} is used as sent, so {@code
 * v1} and {@code " v1"} are two entries.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iccachemaxage;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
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
class RedisCacheMaxAgeAndKeyFunctionalTest extends RedisCacheFunctionalTestBase {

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

  // ---- max-age is the time left ---------------------------------------------------------------

  @Test
  @DisplayName(
      "ADR-019 rule 14: an intent served from the cache carries the seconds it has left; one"
          + " served from the source carries the full 300")
  void intentMaxAgeIsTheTimeLeftWhenServedFromTheCache() {
    String path = INTENT_BASE + "/" + seedIntent("INT-MA-A", "Alpha");

    ResponseEntity<String> fromSource = get(path);
    redis().advanceClock(Duration.ofSeconds(290));
    ResponseEntity<String> fromCache = get(path);
    ResponseEntity<String> refreshed = get(path, FunctionalTestJwtSupport.devopsToken(), true);
    ResponseEntity<String> afterRefresh = get(path);

    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(maxAge(fromSource)).as("served from the source").isEqualTo(300);
          softly
              .assertThat(maxAge(fromCache))
              .as("served from the cache 290s after it was stored (300s time)")
              .isBetween(9, 10);
          softly
              .assertThat(maxAge(refreshed))
              .as("no-cache read, answered from the source")
              .isEqualTo(300);
          softly
              .assertThat(maxAge(afterRefresh))
              .as("entry refreshed by the no-cache read")
              .isBetween(299, 300);
        });
  }

  @Test
  @DisplayName(
      "ADR-019 rule 14: an intent list served from the cache carries the seconds it has left; one"
          + " served from the source carries the full 60")
  void intentListMaxAgeIsTheTimeLeftWhenServedFromTheCache() {
    seedIntent("INT-MA-B", "Bravo");
    String path = INTENT_BASE + "?limit=5";

    ResponseEntity<String> fromSource = get(path);
    redis().advanceClock(Duration.ofSeconds(50));
    ResponseEntity<String> fromCache = get(path);

    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(maxAge(fromSource)).as("served from the source").isEqualTo(60);
          softly
              .assertThat(maxAge(fromCache))
              .as("served from the cache 50s after it was stored (60s time)")
              .isBetween(9, 10);
        });
  }

  @Test
  @DisplayName(
      "ADR-019 rule 14: a report list served from the cache carries the seconds it has left; one"
          + " served from the source carries the full 60")
  void reportListMaxAgeIsTheTimeLeftWhenServedFromTheCache() {
    String intentId = seedIntent("INT-MA-C", "Charlie");
    seedReport(intentId);
    String path = INTENT_BASE + "/" + intentId + "/intentReport";

    ResponseEntity<String> fromSource = get(path);
    redis().advanceClock(Duration.ofSeconds(50));
    ResponseEntity<String> fromCache = get(path);

    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(maxAge(fromSource)).as("served from the source").isEqualTo(60);
          softly
              .assertThat(maxAge(fromCache))
              .as("served from the cache 50s after it was stored (60s time)")
              .isBetween(9, 10);
        });
  }

  @Test
  @DisplayName(
      "ADR-019 rule 14: a single report served from the cache carries the seconds it has left; one"
          + " served from the source carries the full 300")
  void singleReportMaxAgeIsTheTimeLeftWhenServedFromTheCache() {
    String intentId = seedIntent("INT-MA-D", "Delta");
    String reportId = seedReport(intentId);
    String path = INTENT_BASE + "/" + intentId + "/intentReport/" + reportId;

    ResponseEntity<String> fromSource = get(path);
    redis().advanceClock(Duration.ofSeconds(200));
    ResponseEntity<String> fromCache = get(path);

    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(maxAge(fromSource)).as("served from the source").isEqualTo(300);
          softly
              .assertThat(maxAge(fromCache))
              .as("served from the cache 200s after it was stored (300s time)")
              .isBetween(99, 100);
        });
  }

  // ---- list key inputs are normalised ---------------------------------------------------------

  @Test
  @DisplayName("ADR-019 rule 15: lifecycleStatus in any letter case shares one intent list entry")
  void lifecycleStatusInAnyCaseSharesOneListEntry() {
    get(INTENT_BASE + "?limit=5&lifecycleStatus=active");
    get(INTENT_BASE + "?limit=5&lifecycleStatus=ACTIVE");
    get(INTENT_BASE + "?limit=5&lifecycleStatus=Active");

    assertThat(redis().keysContaining(INTENT_LIST_KEYS))
        .as("list entries for active, ACTIVE and Active")
        .hasSize(1);
  }

  @Test
  @DisplayName("ADR-019 rule 15: a blank version and no version share one intent list entry")
  void blankVersionAndNoVersionShareOneListEntry() {
    get(INTENT_BASE + "?limit=5");
    get(INTENT_BASE + "?limit=5&version=");
    getWithVersion(" ");

    assertThat(redis().keysContaining(INTENT_LIST_KEYS))
        .as("list entries for no version, an empty version and a blank version")
        .hasSize(1);
  }

  @Test
  @DisplayName(
      "guard (passes today): a non-blank version is used as sent, so v1 and ' v1' are two entries")
  void aNonBlankVersionIsNotTrimmed() {
    getWithVersion("v1");
    getWithVersion(" v1");

    assertThat(redis().keysContaining(INTENT_LIST_KEYS))
        .as("list entries for v1 and ' v1' (the query treats them as different versions)")
        .hasSize(2);
  }

  // ---- helpers --------------------------------------------------------------------------------

  /** Sends the version as a URI variable, so a space reaches the server as {@code %20}. */
  private ResponseEntity<String> getWithVersion(String version) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    return restTemplate.exchange(
        INTENT_BASE + "?limit=5&version={version}",
        HttpMethod.GET,
        new HttpEntity<Void>(headers),
        String.class,
        version);
  }

  private static int maxAge(ResponseEntity<String> response) {
    String header = response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL);
    Matcher matcher = MAX_AGE.matcher(header == null ? "" : header);
    assertThat(matcher.find()).as("Cache-Control '%s' has a max-age", header).isTrue();
    return Integer.parseInt(matcher.group(1));
  }
}

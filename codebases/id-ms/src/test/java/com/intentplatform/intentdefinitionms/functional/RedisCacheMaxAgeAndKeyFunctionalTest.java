package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FakeRedisServer;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.LifecycleRefreshFunctionalTestBase;
import java.net.URI;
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
 * {@code Cache-Control: max-age} from the time left in the cache, and the list key inputs (OpenSpec
 * change {@code cache-refresh-at-lifecycle}, task 1.4; ADR-019 rules 14 and 15).
 *
 * <p>The time is aged with {@link FakeRedisServer#advanceClock}: the fake keeps the time to live of
 * an entry, answers {@code PTTL}/{@code TTL} from it and drops the entry when it ends. What this
 * cannot prove is how production reads the time left (a {@code PTTL} call or another way): the
 * assertions are on the header alone. The default times apply (300 seconds for a single item, 60
 * for a list); {@code max-age} is compared within one second because the wall clock keeps running
 * during a test.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "intent.external.redis.enabled=true",
      "intent.external.redis.host=127.0.0.1",
      "intent.external.redis.namespace=intent",
      "intent.external.redis.connect-timeout=500ms",
      "intent.external.redis.command-timeout=200ms"
    })
class RedisCacheMaxAgeAndKeyFunctionalTest extends LifecycleRefreshFunctionalTestBase {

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

  // ---- D: max-age is the time left ------------------------------------------------------------

  @Test
  @DisplayName(
      "ADR-019 rule 14: a single item served from the cache carries the seconds it has left; one"
          + " served from the source carries the full 300")
  void singleItemMaxAgeIsTheTimeLeftWhenServedFromTheCache() {
    ActivatedSpecification specification = createActiveSpecification(uniqueSpecKey("maxage"));
    String path = SPEC_BASE + "/" + specification.specId();

    // Activation refreshes this entry (ADR-019 rule 2), so a plain read would be a hit: the
    // no-cache
    // read is the "from the source" step and stores the entry the 290 seconds are counted from.
    ResponseEntity<String> fromSource = get(path, true);
    redis().advanceClock(Duration.ofSeconds(290));
    ResponseEntity<String> fromCache = get(path, false);
    ResponseEntity<String> refreshed = get(path, true);
    ResponseEntity<String> afterRefresh = get(path, false);

    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(maxAge(fromSource)).as("served from the source").isEqualTo(300);
          softly
              .assertThat(maxAge(fromCache))
              .as("served from the cache 290s after it was stored (300s time)")
              .isBetween(9, 10);
          softly
              .assertThat(maxAge(refreshed))
              .as("no-cache read, compiled from the source")
              .isEqualTo(300);
          softly
              .assertThat(maxAge(afterRefresh))
              .as("cache entry refreshed by the no-cache read")
              .isBetween(299, 300);
        });
  }

  @Test
  @DisplayName("ADR-019 rule 14: a draft served from the cache carries the seconds it has left")
  void draftMaxAgeIsTheTimeLeftWhenServedFromTheCache() {
    CreatedDraft draft = createGovernedDraft(uniqueSpecKey("maxage-draft"));
    String path = SPEC_BASE + "/draft/" + draft.draftId();

    ResponseEntity<String> fromSource = get(path, false);
    redis().advanceClock(Duration.ofSeconds(200));
    ResponseEntity<String> fromCache = get(path, false);

    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(maxAge(fromSource)).as("served from the source").isEqualTo(300);
          softly
              .assertThat(maxAge(fromCache))
              .as("served from the cache 200s after it was stored")
              .isBetween(99, 100);
        });
  }

  @Test
  @DisplayName(
      "ADR-019 rule 14: a list served from the cache carries the seconds it has left; one served"
          + " from the source carries the full 60")
  void listMaxAgeIsTheTimeLeftWhenServedFromTheCache() {
    String path = SPEC_BASE + "?limit=5";

    ResponseEntity<String> fromSource = get(path, false);
    redis().advanceClock(Duration.ofSeconds(50));
    ResponseEntity<String> fromCache = get(path, false);

    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(maxAge(fromSource)).as("served from the source").isEqualTo(60);
          softly
              .assertThat(maxAge(fromCache))
              .as("served from the cache 50s after it was stored (60s time)")
              .isBetween(9, 10);
        });
  }

  // ---- E: list key inputs are normalised ------------------------------------------------------

  @Test
  @DisplayName("ADR-019 rule 15: lifecycleStatus in any letter case shares one list entry")
  void lifecycleStatusInAnyCaseSharesOneListEntry() {
    get(SPEC_BASE + "?limit=5&lifecycleStatus=active", false);
    get(SPEC_BASE + "?limit=5&lifecycleStatus=ACTIVE", false);
    get(SPEC_BASE + "?limit=5&lifecycleStatus=Active", false);

    assertThat(redis().keysContaining(LISTS + "::"))
        .as("list entries for active, ACTIVE and Active")
        .hasSize(1);
  }

  @Test
  @DisplayName("ADR-019 rule 15: a blank version and no version share one list entry")
  void blankVersionAndNoVersionShareOneListEntry() {
    get(SPEC_BASE + "?limit=5", false);
    get(SPEC_BASE + "?limit=5&version=", false);
    getWithEncodedQuery(SPEC_BASE + "?limit=5&version=%20");

    assertThat(redis().keysContaining(LISTS + "::"))
        .as("list entries for no version, an empty version and a blank version")
        .hasSize(1);
  }

  /** Sends the URI as written: {@code %20} reaches the server as one space, not encoded twice. */
  private void getWithEncodedQuery(String pathAndQuery) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    restTemplate.exchange(
        URI.create(url(pathAndQuery)), HttpMethod.GET, new HttpEntity<Void>(headers), String.class);
  }

  private static int maxAge(ResponseEntity<String> response) {
    String header = response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL);
    Matcher matcher = MAX_AGE.matcher(header == null ? "" : header);
    assertThat(matcher.find()).as("Cache-Control '%s' has a max-age", header).isTrue();
    return Integer.parseInt(matcher.group(1));
  }
}

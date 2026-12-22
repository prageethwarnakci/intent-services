package com.intentplatform.intentcontrollerms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentcontrollerms.functional.support.FakeRedisServer;
import com.intentplatform.intentcontrollerms.functional.support.RedisCacheFunctionalTestBase;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * RED for OpenSpec {@code cache-refresh-at-lifecycle} task 2.4 (ic-ms; ADR-019 rule 14;
 * specification 2.10): the single-item and list cache times come from the deployment configuration
 * ({@code intent.cache.single-resource-ttl-seconds} and {@code intent.cache.list-ttl-seconds}), and
 * the {@code Cache-Control: max-age} of an answer from the source of truth is the configured time,
 * not a fixed number. Today the controllers send 300 and 60 whatever is configured.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iccacheconfiguredtime;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.external.redis.enabled=true",
      "intent.external.redis.host=127.0.0.1",
      "intent.external.redis.namespace=intent",
      "intent.external.redis.connect-timeout=500ms",
      "intent.external.redis.command-timeout=200ms",
      "intent.cache.single-resource-ttl-seconds=120",
      "intent.cache.list-ttl-seconds=30"
    })
class RedisCacheConfiguredTimeFunctionalTest extends RedisCacheFunctionalTestBase {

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
      "ADR-019 rule 14: answers from the source carry the configured single-item and list times")
  void answersFromTheSourceCarryTheConfiguredTimes() {
    String intentId = seedIntent("INT-CT-A", "Alpha");
    String reportId = seedReport(intentId);

    ResponseEntity<String> intent = get(INTENT_BASE + "/" + intentId);
    ResponseEntity<String> intentList = get(INTENT_BASE + "?limit=5");
    ResponseEntity<String> report = get(INTENT_BASE + "/" + intentId + "/intentReport/" + reportId);
    ResponseEntity<String> reportList = get(INTENT_BASE + "/" + intentId + "/intentReport");

    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(maxAge(intent)).as("intent (single-item time)").isEqualTo(120);
          softly.assertThat(maxAge(report)).as("single report (single-item time)").isEqualTo(120);
          softly.assertThat(maxAge(intentList)).as("intent list (list time)").isEqualTo(30);
          softly.assertThat(maxAge(reportList)).as("report list (list time)").isEqualTo(30);
        });
  }

  private static int maxAge(ResponseEntity<String> response) {
    String header = response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL);
    Matcher matcher = MAX_AGE.matcher(header == null ? "" : header);
    assertThat(matcher.find()).as("Cache-Control '%s' has a max-age", header).isTrue();
    return Integer.parseInt(matcher.group(1));
  }
}

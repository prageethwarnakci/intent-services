package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.intentplatform.intentdefinitionms.functional.support.FakeRedisServer;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.RedisCacheBreakerFunctionalTestBase;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * Removal of the clear-on-write read-cache behaviour (OpenSpec change {@code
 * cache-refresh-at-lifecycle}, task 1.2), on the real application and a {@link FakeRedisServer}: a
 * draft create and a draft update do no cache work, the delayed-clear scheduler is gone, and the
 * cache key holds no caller.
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
class RedisCacheWriteAndKeyFunctionalTest extends RedisCacheBreakerFunctionalTestBase {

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

  @MockitoSpyBean private CacheManager cacheManager;

  @Autowired private ApplicationContext context;

  @Test
  @DisplayName(
      "§3.12 Refresh: a draft create and a draft update make no cache call and the writes succeed")
  void draftCreateAndDraftUpdateMakeNoCacheCall() {
    String token = FunctionalTestJwtSupport.devopsToken();
    String specKey = uniqueSpecKey("nowrite");
    clearInvocations(cacheManager);
    redis().resetCommandHistory();

    CreatedDraft created = createDraft(token, specKey);
    ResponseEntity<String> updated =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + created.draftId()),
            HttpMethod.PUT,
            withAuthAndIfMatch(
                token, created.etag(), "{\"specKey\": \"" + specKey + "\", \"name\": \"Renamed\"}"),
            String.class);

    assertThat(updated.getStatusCode().value()).as("the draft update succeeds").isEqualTo(200);
    assertThat(redis().dataCommandNames())
        .as("Redis commands (clear, evict, put) issued by a draft create and update")
        .isEmpty();
    verify(cacheManager, never()).getCache(anyString());
  }

  @Test
  @DisplayName("§3.12 Refresh: no delayed-clear scheduler bean and no SchedulingConfiguration")
  void noDelayedClearSchedulerBeanAndNoSchedulingConfigurationClass() {
    assertThat(context.containsBean("cacheReinvalidationScheduler"))
        .as("bean cacheReinvalidationScheduler")
        .isFalse();
    assertThatThrownBy(
            () ->
                Class.forName(
                    "com.intentplatform.intentdefinitionms.config.SchedulingConfiguration"))
        .as("class SchedulingConfiguration")
        .isInstanceOf(ClassNotFoundException.class);
  }

  @Test
  @DisplayName(
      "§3.12 Key and lookup, ID-AC-009: two callers with different names and roles share one entry,"
          + " for a single item and for a list")
  void callersWithDifferentNamesAndRolesShareOneCacheEntry() {
    ActivatedSpecification specification = createActiveSpecification(uniqueSpecKey("key"));
    // Activation refreshes its own entries (ADR-019 rule 2); start from an empty cache so the
    // entries counted below are the ones the two callers' reads create.
    redis().reset();
    String devops = FunctionalTestJwtSupport.devopsToken();
    String busops = FunctionalTestJwtSupport.busopsToken();

    String itemFirst = get(SPEC_BASE + "/" + specification.specId(), devops).getBody();
    String itemSecond = get(SPEC_BASE + "/" + specification.specId(), busops).getBody();
    String listFirst = get(SPEC_BASE + "?limit=5", devops).getBody();
    String listSecond = get(SPEC_BASE + "?limit=5", busops).getBody();

    List<String> itemKeys = redis().keysContaining("id-ms-single-resource::");
    List<String> listKeys = redis().keysContaining("id-ms-list::");
    assertThat(itemKeys).as("single-item cache entries").hasSize(1);
    assertThat(listKeys).as("list cache entries").hasSize(1);
    assertThat(itemKeys.get(0) + listKeys.get(0))
        .as("a key holds no caller name and no role")
        .doesNotContain("functional-tester", "devops", "busops");
    assertThat(itemSecond)
        .as("the cached body served to the second caller is the first caller's")
        .isNotBlank()
        .isEqualTo(itemFirst);
    assertThat(listSecond).as("cached list served to the second caller").isEqualTo(listFirst);
  }

  private ResponseEntity<String> get(String path, String token) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    return restTemplate.exchange(
        url(path), HttpMethod.GET, new HttpEntity<Void>(headers), String.class);
  }
}

package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FakeRedisServer;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.LifecycleRefreshFunctionalTestBase;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * ID-AC-009 and specification 3.12 "Refresh", second bullet, for the draft route: an update of a
 * draft does not refresh its cache entry, so a plain read inside the cache time still returns the
 * earlier body and ETag, a {@code Cache-Control: no-cache} read returns the current ones and
 * refreshes the entry, and a conditional update that carries the earlier ETag taken from the stale
 * read is refused with 412 and changes nothing.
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
class DraftReadCacheStalenessFunctionalTest extends LifecycleRefreshFunctionalTestBase {

  private static final FakeRedisServer REDIS = FakeRedisServer.start();

  @Autowired private IntentSpecificationRecordRepository repository;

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
      "ID-AC-009: after a draft update a plain read is the earlier cached body and ETag, a no-cache"
          + " read is the current ones and refreshes the entry")
  void plainReadAfterAnUpdateIsStaleAndNoCacheReadIsCurrent_IdAc009() {
    String specKey = uniqueSpecKey("draft-stale");
    CreatedDraft draft = createGovernedDraft(specKey);
    String path = SPEC_BASE + "/draft/" + draft.draftId();

    ResponseEntity<String> firstRead = get(path, false);
    assertThat(firstRead.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(hasEntry(ITEMS, "draft|" + draft.draftId()))
        .as("the first plain read stores the draft entry")
        .isTrue();
    String earlierEtag = firstRead.getHeaders().getETag();

    ResponseEntity<String> update = replaceName(draft, earlierEtag, specKey, "Renamed After Cache");
    assertThat(update.getStatusCode()).isEqualTo(HttpStatus.OK);
    String currentEtag = update.getHeaders().getETag();
    assertThat(currentEtag).isNotEqualTo(earlierEtag);

    ResponseEntity<String> plainRead = get(path, false);
    assertThat(plainRead.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(plainRead.getBody()).path("name").asText())
        .as("a plain read inside the cache time returns the earlier body")
        .isEqualTo(readTree(firstRead.getBody()).path("name").asText())
        .isNotEqualTo("Renamed After Cache");
    assertThat(plainRead.getHeaders().getETag()).as("and the earlier ETag").isEqualTo(earlierEtag);

    ResponseEntity<String> noCacheRead = get(path, true);
    assertThat(noCacheRead.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(noCacheRead.getBody()).path("name").asText())
        .isEqualTo("Renamed After Cache");
    assertThat(noCacheRead.getHeaders().getETag()).isEqualTo(currentEtag);

    ResponseEntity<String> afterRefresh = get(path, false);
    assertThat(readTree(afterRefresh.getBody()).path("name").asText())
        .as("the no-cache read refreshed the entry, so the next plain read is current")
        .isEqualTo("Renamed After Cache");
    assertThat(afterRefresh.getHeaders().getETag()).isEqualTo(currentEtag);
  }

  @Test
  @DisplayName(
      "ID-AC-009: a conditional update with the earlier ETag taken from a stale read is refused"
          + " with 412 and changes nothing")
  void conditionalUpdateWithTheStaleReadEtagIsRefused_IdAc009() {
    String specKey = uniqueSpecKey("draft-stale-if-match");
    CreatedDraft draft = createGovernedDraft(specKey);
    String path = SPEC_BASE + "/draft/" + draft.draftId();
    String earlierEtag = get(path, false).getHeaders().getETag();
    ResponseEntity<String> update = replaceName(draft, earlierEtag, specKey, "Current Name");
    assertThat(update.getStatusCode()).isEqualTo(HttpStatus.OK);
    String currentEtag = update.getHeaders().getETag();
    String staleEtag = get(path, false).getHeaders().getETag();
    assertThat(staleEtag).as("the plain read is the stale one").isEqualTo(earlierEtag);

    ResponseEntity<String> refused = replaceName(draft, staleEtag, specKey, "Lost Update");

    assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
    IntentSpecificationRecord stored = repository.findByDraftId(draft.draftId()).orElseThrow();
    assertThat("\"" + stored.getEtag() + "\"")
        .as("the stored ETag did not move")
        .isEqualTo(currentEtag);
    assertThat(readTree(stored.getResourceBody()).path("name").asText())
        .as("the stored body is the last accepted update")
        .isEqualTo("Current Name");
  }

  private ResponseEntity<String> replaceName(
      CreatedDraft draft, String ifMatch, String specKey, String name) {
    String body =
        """
        {
          "specKey": "%s",
          "name": "%s",
          "specCharacteristic": [{"id": "context", "name": "context"}],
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
            .formatted(specKey, name);
    return restTemplate.exchange(
        url(SPEC_BASE + "/draft/" + draft.draftId()),
        HttpMethod.PUT,
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), ifMatch, body),
        String.class);
  }
}

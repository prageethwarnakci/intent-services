package com.intentplatform.intentdefinitionms.functional.support;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Shared scaffolding for the lifecycle-refresh functional tests (OpenSpec change {@code
 * cache-refresh-at-lifecycle}, task 1.4): governed drafts, the three lifecycle moments over real
 * HTTP, stale entries planted straight into the cache, and reads of a cached entry as it is stored.
 * A key in the cache is the request shape the controller uses: {@code id|<specId>|<version>} and
 * {@code draft|<draftId>} in the single-item cache, {@code list|...} in the list cache.
 */
public abstract class LifecycleRefreshFunctionalTestBase
    extends RedisCacheBreakerFunctionalTestBase {

  protected static final String ITEMS = "id-ms-single-resource";
  protected static final String LISTS = "id-ms-list";

  /** Name carried by every planted entry, so a test can tell stale content from fresh. */
  protected static final String STALE_NAME = "STALE";

  @Autowired protected CacheManager cacheManager;

  /** A draft with the governed fields, so it can be activated by PUT or by a one-field PATCH. */
  protected CreatedDraft createGovernedDraft(String specKey) {
    String payload =
        """
        {
          "specKey": "%s",
          "name": "Lifecycle Refresh Spec",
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
            .formatted(specKey);
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE),
            HttpMethod.POST,
            withAuth(FunctionalTestJwtSupport.devopsToken(), payload),
            String.class);
    if (response.getStatusCode().value() != 201) {
      throw new IllegalStateException("Fixture: draft create returned " + response.getStatusCode());
    }
    JsonNode body = readTree(response.getBody());
    return new CreatedDraft(
        body.path("draftId").asText(), body.path("id").asText(), response.getHeaders().getETag());
  }

  /** Activates a draft by PUT (the full governed body) or PATCH (lifecycleStatus only). */
  protected ResponseEntity<String> activate(CreatedDraft draft, String specKey, boolean patch) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, draft.etag());
    String body;
    HttpMethod method;
    if (patch) {
      headers.setContentType(MediaType.valueOf("application/merge-patch+json"));
      body = "{\"lifecycleStatus\":\"ACTIVE\"}";
      method = HttpMethod.PATCH;
    } else {
      headers.setContentType(MediaType.APPLICATION_JSON);
      body =
          """
          {
            "specKey": "%s",
            "name": "Lifecycle Refresh Spec",
            "lifecycleStatus": "ACTIVE",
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
              .formatted(specKey);
      method = HttpMethod.PUT;
    }
    return restTemplate.exchange(
        url(SPEC_BASE + "/draft/" + draft.draftId()),
        method,
        new HttpEntity<>(body, headers),
        String.class);
  }

  protected ResponseEntity<String> retire(String specId, String etag) {
    return restTemplate.exchange(
        url(SPEC_BASE + "/" + specId),
        HttpMethod.DELETE,
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), etag),
        String.class);
  }

  protected ResponseEntity<String> deleteDraft(String draftId, String etag) {
    return restTemplate.exchange(
        url(SPEC_BASE + "/draft/" + draftId),
        HttpMethod.DELETE,
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), etag),
        String.class);
  }

  protected ResponseEntity<String> get(String path, boolean noCache) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    if (noCache) {
      headers.set(HttpHeaders.CACHE_CONTROL, "no-cache");
    }
    return restTemplate.exchange(
        url(path), HttpMethod.GET, new HttpEntity<Void>(headers), String.class);
  }

  /** Puts a stale entry (body named {@value #STALE_NAME}) under the request shape. */
  protected void plantStaleEntry(String cacheName, String requestShape) {
    cacheManager
        .getCache(cacheName)
        .put(
            requestShape,
            "{\"body\":{\"id\":\"planted\",\"name\":\"STALE\",\"lifecycleStatus\":\"ACTIVE\","
                + "\"version\":\"0.0\"},\"etag\":\"\\\"stale\\\"\"}");
  }

  /** Whether the cache holds an entry under exactly this request shape. */
  protected boolean hasEntry(String cacheName, String requestShape) {
    String suffix = cacheName + "::" + requestShape;
    return redis().keysContaining(suffix).stream().anyMatch(key -> key.endsWith(suffix));
  }

  /** The cached representation as stored (the {@code body} of the entry), or null if absent. */
  protected JsonNode entryBody(String cacheName, String requestShape) {
    Cache cache = cacheManager.getCache(cacheName);
    String stored = cache.get(requestShape, String.class);
    return stored == null ? null : readTree(stored).path("body");
  }

  protected boolean hasAnyListEntry() {
    return !redis().keysContaining(LISTS + "::").isEmpty();
  }
}

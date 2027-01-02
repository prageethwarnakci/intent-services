package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.config.ReadCacheConfiguration;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * Functional coverage for the retrieve-by-version rules of {@code GET
 * /intentManagement/v5/intentSpecification/{id}} (spec section 7, ID-AC-008). Official versions are
 * seeded directly through the repository using the MAJOR.MINOR shape, each with a distinguishing
 * {@code name}, so the test can tell which stored version a response represents. Every test uses
 * its own specId because the cached application context (and its read cache) is shared across
 * functional test classes.
 */
class RetrieveByVersionFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private IntentSpecificationRecordRepository repository;
  @Autowired private CacheManager cacheManager;

  private final List<String> preloadedCacheKeys = new ArrayList<>();

  @AfterEach
  void evictPreloadedCacheEntries() {
    Cache cache = cacheManager.getCache(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE);
    preloadedCacheKeys.forEach(cache::evict);
    preloadedCacheKeys.clear();
  }

  private void seed(
      String specId, String version, SpecificationLifecycleStatus status, Instant activatedAt) {
    String draftId = "draft-" + specId + "-" + (version == null ? "none" : version);
    Instant retiredAt = status == SpecificationLifecycleStatus.RETIRED ? Instant.now() : null;
    repository.save(
        new IntentSpecificationRecord(
            specId,
            "key-" + specId,
            draftId,
            NaasFixtures.orFreshVersion(version),
            status,
            specId,
            "etag-" + specId + "-" + (version == null ? "none" : version),
            "{\"name\":\"name-" + version + "\",\"description\":\"desc-" + version + "\"}",
            activatedAt,
            retiredAt,
            NaasFixtures.naasIdFor("key-" + specId),
            BigInteger.ONE));
  }

  private ResponseEntity<String> get(String pathAndQuery) {
    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.busopsToken());
    return restTemplate.exchange(
        url(SPEC_BASE + pathAndQuery), HttpMethod.GET, request, String.class);
  }

  private JsonNode json(ResponseEntity<String> response) {
    return readTree(response.getBody());
  }

  private void assertNotFound(ResponseEntity<String> response) {
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(response.getBody()).contains("RESOURCE_NOT_FOUND");
  }

  // Rule 1 positive: absent version returns the current ACTIVE version, not an older RETIRED one.
  @Test
  void absentVersionReturnsCurrentActiveVersion() {
    String id = "ispec-rbv-absent";
    seed(id, "1.1", SpecificationLifecycleStatus.RETIRED, Instant.parse("2026-01-01T00:00:00Z"));
    seed(id, "1.2", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-02-01T00:00:00Z"));

    JsonNode body = json(get("/" + id));

    assertThat(body.path("version").asText()).isEqualTo("1.2");
    assertThat(body.path("lifecycleStatus").asText()).isEqualTo("ACTIVE");
  }

  // Rule 1: a blank ?version= is treated as absent.
  @Test
  void blankVersionIsTreatedAsAbsent() {
    String id = "ispec-rbv-blank";
    seed(id, "1.1", SpecificationLifecycleStatus.RETIRED, Instant.parse("2026-01-01T00:00:00Z"));
    seed(id, "1.2", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-02-01T00:00:00Z"));

    ResponseEntity<String> response = get("/" + id + "?version=");

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(json(response).path("version").asText()).isEqualTo("1.2");
  }

  // Rule 1 negative + rule 3: with version absent and no ACTIVE version, the answer is 404.
  @Test
  void absentVersionWithNoActiveVersionReturnsNotFound() {
    String id = "ispec-rbv-noactive";
    seed(id, "1.1", SpecificationLifecycleStatus.RETIRED, Instant.parse("2026-01-01T00:00:00Z"));

    assertNotFound(get("/" + id));
  }

  // Rule 2 positive: an explicit version returns that exact version, ACTIVE or RETIRED.
  @Test
  void explicitVersionReturnsRetiredAndActiveVersions() {
    String id = "ispec-rbv-explicit";
    seed(id, "1.1", SpecificationLifecycleStatus.RETIRED, Instant.parse("2026-01-01T00:00:00Z"));
    seed(id, "1.2", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-02-01T00:00:00Z"));

    JsonNode retired = json(get("/" + id + "?version=1.1"));
    JsonNode active = json(get("/" + id + "?version=1.2"));

    assertThat(retired.path("version").asText()).isEqualTo("1.1");
    assertThat(retired.path("lifecycleStatus").asText()).isEqualTo("RETIRED");
    assertThat(retired.path("name").asText()).isEqualTo("name-1.1");
    assertThat(active.path("version").asText()).isEqualTo("1.2");
    assertThat(active.path("lifecycleStatus").asText()).isEqualTo("ACTIVE");
    assertThat(active.path("name").asText()).isEqualTo("name-1.2");
  }

  // Rule 2 negative + rule 3: exact match only; extra segments, range operators and wildcards do
  // not match.
  @Test
  void versionMatchIsExactNotFuzzy() {
    String id = "ispec-rbv-exact";
    seed(id, "1.1", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-01-01T00:00:00Z"));

    assertNotFound(get("/" + id + "?version=1.1.0"));
    assertNotFound(get("/" + id + "?version=%3E%3D1.1"));
    assertNotFound(get("/" + id + "?version=1.*"));
  }

  // Rule 3: unknown id with a version, and known id with an unknown version, are both 404.
  @Test
  void unknownIdOrUnknownVersionReturnsNotFound() {
    String id = "ispec-rbv-unknown";
    seed(id, "1.1", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-01-01T00:00:00Z"));

    assertNotFound(get("/ispec-rbv-no-such-id?version=1.1"));
    assertNotFound(get("/" + id + "?version=9.9"));
  }

  // Rule 4: a DRAFT candidate is never returned by GET /{id}, with or without version.
  @Test
  void draftCandidateIsNeverReturnedByIdRoute() {
    String id = "ispec-rbv-draftonly";
    seed(id, null, SpecificationLifecycleStatus.DRAFT, null);

    assertNotFound(get("/" + id));
    assertNotFound(get("/" + id + "?version=1.1"));
    assertNotFound(get("/" + id + "?version=null"));
  }

  // Rule 4: a DRAFT candidate beside an ACTIVE version does not leak into the by-id result.
  @Test
  void draftCandidateBesideActiveVersionIsNotReturned() {
    String id = "ispec-rbv-draftbeside";
    seed(id, "1.1", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-01-01T00:00:00Z"));
    seed(id, null, SpecificationLifecycleStatus.DRAFT, null);

    JsonNode body = json(get("/" + id));

    assertThat(body.path("version").asText()).isEqualTo("1.1");
    assertThat(body.path("lifecycleStatus").asText()).isEqualTo("ACTIVE");
  }

  private ResponseEntity<String> getWithIfNoneMatch(String pathAndQuery, String etag) {
    HttpHeaders headers = new HttpHeaders();
    headers.putAll(withAuth(FunctionalTestJwtSupport.busopsToken()).getHeaders());
    headers.set(HttpHeaders.IF_NONE_MATCH, etag);
    return restTemplate.exchange(
        url(SPEC_BASE + pathAndQuery), HttpMethod.GET, new HttpEntity<Void>(headers), String.class);
  }

  // Rule 4 (CR-001): an inconsistent DRAFT row carrying a non-null version is still never returned
  // by an explicit-version lookup, and leaks no draft content.
  @Test
  void draftWithNonNullVersionIsNeverReturnedByExplicitVersion() {
    String id = "ispec-rbv-draftver-only";
    seed(id, "1.1", SpecificationLifecycleStatus.DRAFT, null);

    ResponseEntity<String> response = get("/" + id + "?version=1.1");

    assertNotFound(response);
    assertThat(response.getBody()).doesNotContain("name-1.1").doesNotContain("desc-1.1");
    assertNotFound(get("/" + id));
  }

  // Rule 4 (CR-001): the same DRAFT-with-version beside an ACTIVE row of a different version is
  // 404 for its own version, while the ACTIVE version is still served.
  @Test
  void draftWithNonNullVersionBesideActiveIsNotReturnedButActiveIs() {
    String id = "ispec-rbv-draftver-beside";
    seed(id, "1.0", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-01-01T00:00:00Z"));
    seed(id, "1.1", SpecificationLifecycleStatus.DRAFT, null);

    ResponseEntity<String> draft = get("/" + id + "?version=1.1");
    ResponseEntity<String> active = get("/" + id + "?version=1.0");

    assertNotFound(draft);
    assertThat(draft.getBody()).doesNotContain("name-1.1").doesNotContain("desc-1.1");
    assertThat(active.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(json(active).path("version").asText()).isEqualTo("1.0");
    assertThat(json(active).path("lifecycleStatus").asText()).isEqualTo("ACTIVE");
    assertThat(json(active).path("name").asText()).isEqualTo("name-1.0");
  }

  // Rule 4 (CR-001), ETag path: If-None-Match carrying the draft's stored etag must yield 404, not
  // 304 (which would confirm the draft exists) and not 200.
  @Test
  void ifNoneMatchWithDraftEtagDoesNotLeakDraftWithNonNullVersion() {
    String id = "ispec-rbv-draftver-etag";
    seed(id, "1.0", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-01-01T00:00:00Z"));
    seed(id, "1.1", SpecificationLifecycleStatus.DRAFT, null);
    String draftEtag = "\"etag-" + id + "-1.1\"";

    ResponseEntity<String> response = getWithIfNoneMatch("/" + id + "?version=1.1", draftEtag);

    assertNotFound(response);
    assertThat(response.getBody()).doesNotContain("name-1.1").doesNotContain("desc-1.1");
    assertThat(response.getHeaders().getETag()).isNull();
  }

  // Rule 5: version is the official version, not the ETag; the ETag value never selects a version.
  @Test
  void etagValueDoesNotSelectAVersion() {
    String id = "ispec-rbv-etag";
    seed(id, "1.1", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-01-01T00:00:00Z"));

    ResponseEntity<String> current = get("/" + id);
    String etag = current.getHeaders().getETag();
    assertThat(etag).isNotBlank();
    String etagValue = etag.replace("\"", "").replace("W/", "");

    assertNotFound(get("/" + id + "?version=" + etagValue));
    assertNotFound(get("/" + id + "?version=etag-" + id + "-1.1"));
  }

  // Rule 6: href and Content-Location carry ?version=<requested version> on the by-id route.
  @Test
  void hrefAndContentLocationCarryRequestedVersion() {
    String id = "ispec-rbv-href";
    seed(id, "1.1", SpecificationLifecycleStatus.RETIRED, Instant.parse("2026-01-01T00:00:00Z"));
    seed(id, "1.2", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-02-01T00:00:00Z"));

    ResponseEntity<String> response = get("/" + id + "?version=1.1");

    String expected = SPEC_BASE + "/" + id + "?version=1.1";
    assertThat(json(response).path("href").asText()).isEqualTo(expected);
    assertThat(response.getHeaders().getFirst("Content-Location")).isEqualTo(expected);
  }

  // Rule 6: the href of the current ACTIVE version (no version requested) also pins its version.
  @Test
  void hrefOfCurrentActiveVersionCarriesItsVersion() {
    String id = "ispec-rbv-href-active";
    seed(id, "1.2", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-02-01T00:00:00Z"));

    ResponseEntity<String> response = get("/" + id);

    String expected = SPEC_BASE + "/" + id + "?version=1.2";
    assertThat(json(response).path("href").asText()).isEqualTo(expected);
    assertThat(response.getHeaders().getFirst("Content-Location")).isEqualTo(expected);
  }

  // Rule 7: fields combines with version and only projects; it never changes which version.
  @Test
  void fieldsProjectsTheSelectedVersionOnly() {
    String id = "ispec-rbv-fields";
    seed(id, "1.1", SpecificationLifecycleStatus.RETIRED, Instant.parse("2026-01-01T00:00:00Z"));
    seed(id, "1.2", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-02-01T00:00:00Z"));

    JsonNode body = json(get("/" + id + "?version=1.1&fields=id,version,name"));

    assertThat(body.path("version").asText()).isEqualTo("1.1");
    assertThat(body.path("name").asText()).isEqualTo("name-1.1");
    assertThat(body.has("lifecycleStatus")).isFalse();
    assertThat(body.has("description")).isFalse();
  }

  // Rule 7 negative: fields cannot rescue a non-matching version.
  @Test
  void fieldsDoesNotChangeVersionSelection() {
    String id = "ispec-rbv-fields-miss";
    seed(id, "1.1", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-01-01T00:00:00Z"));

    assertNotFound(get("/" + id + "?version=9.9&fields=id,version"));
  }

  // Rule 8: a partial or malformed version returns 404 (never 400) when 1.20 is stored.
  @Test
  void partialOrMalformedVersionReturnsNotFoundNotBadRequest() {
    String id = "ispec-rbv-partial";
    seed(id, "1.20", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-01-01T00:00:00Z"));

    assertThat(json(get("/" + id + "?version=1.20")).path("version").asText()).isEqualTo("1.20");
    assertNotFound(get("/" + id + "?version=1"));
    assertNotFound(get("/" + id + "?version=1.2"));
    assertNotFound(get("/" + id + "?version=abc"));
  }

  // Rule 9: the by-id read cache is keyed by version. Sequential requests for version A, version
  // B, no version, and A again (each now a cache hit) must each return their own representation.
  @Test
  void readCacheDoesNotCrossVersions() {
    String id = "ispec-rbv-cache";
    seed(id, "1.1", SpecificationLifecycleStatus.RETIRED, Instant.parse("2026-01-01T00:00:00Z"));
    seed(id, "1.2", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-02-01T00:00:00Z"));

    ResponseEntity<String> a = get("/" + id + "?version=1.1");
    ResponseEntity<String> b = get("/" + id + "?version=1.2");
    ResponseEntity<String> none = get("/" + id);
    ResponseEntity<String> aAgain = get("/" + id + "?version=1.1");
    ResponseEntity<String> noneAgain = get("/" + id);

    assertThat(json(a).path("name").asText()).isEqualTo("name-1.1");
    assertThat(json(b).path("name").asText()).isEqualTo("name-1.2");
    assertThat(json(none).path("name").asText()).isEqualTo("name-1.2");
    assertThat(json(aAgain).path("name").asText()).isEqualTo("name-1.1");
    assertThat(json(noneAgain).path("name").asText()).isEqualTo("name-1.2");
    assertThat(a.getHeaders().getETag()).isNotEqualTo(b.getHeaders().getETag());
    assertThat(aAgain.getHeaders().getETag()).isEqualTo(a.getHeaders().getETag());
  }

  // ---- CR-001 pass 2: entries already sitting in the shared read cache (e.g. written by the
  // previous, vulnerable revision, TTL 300s) must not bypass the ACTIVE/RETIRED invariant. ----

  private Cache singleResourceCache() {
    return cacheManager.getCache(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE);
  }

  /**
   * The cache key is the request only (§3.12 Key and lookup), so a preloaded entry has no caller
   * prefix.
   */
  private String cacheKeyPrefix() {
    return "";
  }

  private String preloadCachedEntry(
      String specId, String version, String lifecycleStatus, String etag) {
    String key = cacheKeyPrefix() + "id|" + specId + "|" + version;
    String payload =
        "{\"body\":{\"naasId\":\"2b1e7a50-6c0d-4d0e-9a4c-0e6f3a9c1b11\",\"naasMajorVersion\":1,\"naasLifecycleStatus\":\"In Study\",\"naasPublicationState\":\"internal\",\"id\":\""
            + specId
            + "\",\"version\":\""
            + version
            + "\",\"lifecycleStatus\":\""
            + lifecycleStatus
            + "\",\"name\":\"cached-name-"
            + version
            + "\",\"description\":\"cached-desc-"
            + version
            + "\",\"href\":\""
            + SPEC_BASE
            + "/"
            + specId
            + "?version="
            + version
            + "\"},\"etag\":\""
            + etag
            + "\"}";
    singleResourceCache().put(key, payload);
    preloadedCacheKeys.add(key);
    return key;
  }

  // CR-001 cache path (a): a DRAFT entry cached under the by-id key is not served.
  @Test
  void cachedDraftEntryIsNotServedByExplicitVersion() {
    String id = "ispec-rbv-cache-draft";
    preloadCachedEntry(id, "1.1", "DRAFT", "cached-etag-" + id);

    ResponseEntity<String> response = get("/" + id + "?version=1.1");

    assertNotFound(response);
    assertThat(response.getBody()).doesNotContain("cached-name-1.1").doesNotContain("DRAFT");
  }

  // CR-001 cache path (b): fields must not project a cached DRAFT body.
  @Test
  void cachedDraftEntryIsNotProjectedByFields() {
    String id = "ispec-rbv-cache-draft-fields";
    preloadCachedEntry(id, "1.1", "DRAFT", "cached-etag-" + id);

    ResponseEntity<String> response = get("/" + id + "?version=1.1&fields=id,version,name");

    assertNotFound(response);
    assertThat(response.getBody()).doesNotContain("cached-name-1.1");
  }

  // CR-001 cache path (c): the cached DRAFT etag must not confirm via 304 nor be echoed on 200.
  @Test
  void ifNoneMatchWithCachedDraftEtagYieldsNotFound() {
    String id = "ispec-rbv-cache-draft-etag";
    preloadCachedEntry(id, "1.1", "DRAFT", "cached-etag-" + id);

    ResponseEntity<String> response =
        getWithIfNoneMatch("/" + id + "?version=1.1", "\"cached-etag-" + id + "\"");

    assertNotFound(response);
    assertThat(response.getHeaders().getETag()).isNull();
  }

  // CR-001 cache path (d): the poisoned entry is discarded, so a second request is still 404 and
  // the entry no longer sits in the cache.
  @Test
  void cachedDraftEntryIsDiscardedAndNotServedOnSecondRequest() {
    String id = "ispec-rbv-cache-draft-twice";
    String key = preloadCachedEntry(id, "1.1", "DRAFT", "cached-etag-" + id);

    assertNotFound(get("/" + id + "?version=1.1"));
    ResponseEntity<String> second = get("/" + id + "?version=1.1");

    assertNotFound(second);
    assertThat(second.getBody()).doesNotContain("cached-name-1.1");
    assertThat(singleResourceCache().get(key)).isNull();
  }

  // CR-001 cache path: a cached DRAFT entry beside an ACTIVE row of a different version does not
  // leak, while the ACTIVE version is still served.
  @Test
  void cachedDraftEntryBesideActiveRowIsNotServedButActiveIs() {
    String id = "ispec-rbv-cache-draft-beside";
    seed(id, "1.0", SpecificationLifecycleStatus.ACTIVE, Instant.parse("2026-01-01T00:00:00Z"));
    preloadCachedEntry(id, "1.1", "DRAFT", "cached-etag-" + id);

    assertNotFound(get("/" + id + "?version=1.1"));
    ResponseEntity<String> active = get("/" + id + "?version=1.0");
    assertThat(active.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(json(active).path("name").asText()).isEqualTo("name-1.0");
  }

  // Positive control: a legitimate ACTIVE or RETIRED cached entry is still served from the cache
  // (no database row exists, so a 200 with the cached content and etag proves a real cache hit).
  @Test
  void cachedActiveAndRetiredEntriesAreStillServedFromCache() {
    String id = "ispec-rbv-cache-hit";
    preloadCachedEntry(id, "1.1", "RETIRED", "cached-etag-retired-" + id);
    preloadCachedEntry(id, "1.2", "ACTIVE", "cached-etag-active-" + id);

    ResponseEntity<String> retired = get("/" + id + "?version=1.1");
    ResponseEntity<String> active = get("/" + id + "?version=1.2");

    assertThat(retired.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(json(retired).path("name").asText()).isEqualTo("cached-name-1.1");
    assertThat(retired.getHeaders().getETag()).isEqualTo("\"cached-etag-retired-" + id + "\"");
    assertThat(active.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(json(active).path("name").asText()).isEqualTo("cached-name-1.2");
    assertThat(active.getHeaders().getETag()).isEqualTo("\"cached-etag-active-" + id + "\"");
  }

  // Regression guard for the shared loadObject: the draft route has no lifecycle predicate, so a
  // cached DRAFT body under its draft key is still served from the cache.
  @Test
  void cachedDraftEntryIsStillServedByTheDraftRoute() {
    String draftId = "draft-rbv-cache-hit";
    String key = cacheKeyPrefix() + "draft|" + draftId;
    singleResourceCache()
        .put(
            key,
            "{\"body\":{\"naasId\":\"2b1e7a50-6c0d-4d0e-9a4c-0e6f3a9c1b11\",\"naasMajorVersion\":1,\"naasLifecycleStatus\":\"In Study\",\"naasPublicationState\":\"internal\",\"id\":\"ispec-rbv-cache-draftroute\",\"lifecycleStatus\":\"DRAFT\","
                + "\"name\":\"cached-draft-name\",\"href\":\""
                + SPEC_BASE
                + "/draft/"
                + draftId
                + "\"},\"etag\":\"cached-etag-"
                + draftId
                + "\"}");
    preloadedCacheKeys.add(key);

    ResponseEntity<String> response = get("/draft/" + draftId);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(json(response).path("name").asText()).isEqualTo("cached-draft-name");
    assertThat(response.getHeaders().getETag()).isEqualTo("\"cached-etag-" + draftId + "\"");
  }
}

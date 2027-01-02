package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** Functional coverage for {@code GET /intentManagement/v5/intentSpecification} (list). */
class ListSpecificationsFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private IntentSpecificationRecordRepository repository;
  @Autowired private CacheManager cacheManager;

  // A cached list from an earlier class can also be served here, so both caches are cleared too.
  // These tests assert on the first page of an unfiltered / ACTIVE-filtered list, and the H2
  // database is shared by every functional class in the run, so rows left behind by classes that
  // ran earlier (in any order) would push this class's fixtures past the page. Start from empty.
  @BeforeEach
  void startFromAnEmptyStore() {
    repository.deleteAll();
    cacheManager.getCacheNames().forEach(name -> cacheManager.getCache(name).clear());
  }

  @Test
  void authorisedCallerListsSpecifications() {
    createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-list-entry");

    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.busopsToken());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "?offset=0&limit=20"), HttpMethod.GET, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getHeaders().getFirst("X-Total-Count")).isNotBlank();
    assertThat(response.getHeaders().getFirst("X-Result-Count")).isNotBlank();
    assertThat(response.getBody()).contains("functional-list-entry");
  }

  @Test
  void nameFilterReturnsOnlyTheMatchingSpecification() {
    // Names deliberately avoid characters needing URL-encoding: TestRestTemplate's String-URL
    // overload treats the string as a URI template and encodes it, so a pre-encoded literal like
    // "%20" in the query string gets double-encoded into "%2520".
    createNamedDraft("functional-list-filter-match", "FunctionalListFilterMatch");
    createNamedDraft("functional-list-filter-other", "FunctionalListFilterOther");

    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.busopsToken());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "?name=FunctionalListFilterMatch"),
            HttpMethod.GET,
            request,
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).contains("functional-list-filter-match");
    assertThat(response.getBody()).doesNotContain("functional-list-filter-other");
  }

  @Test
  void lifecycleStatusFilterReturnsOnlyMatchingSpecifications() {
    CreatedDraft activeDraft =
        createNamedDraft("functional-list-filter-active", "Functional List Filter Active");
    activateDraft(
        FunctionalTestJwtSupport.devopsToken(),
        activeDraft.draftId(),
        activeDraft.etag(),
        "functional-list-filter-active");
    createNamedDraft("functional-list-filter-draft", "Functional List Filter Draft");

    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.busopsToken());
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "?lifecycleStatus=ACTIVE"), HttpMethod.GET, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).contains("functional-list-filter-active");
    assertThat(response.getBody()).doesNotContain("functional-list-filter-draft");
  }

  @Test
  void partialWindowIsAPlain200WithNoLinkHeader_IdAc017() {
    createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-list-window-a");
    createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-list-window-b");
    createDraft(FunctionalTestJwtSupport.devopsToken(), "functional-list-window-c");

    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.busopsToken());
    ResponseEntity<String> partial =
        restTemplate.exchange(
            url(SPEC_BASE + "?offset=1&limit=1"), HttpMethod.GET, request, String.class);
    ResponseEntity<String> complete =
        restTemplate.exchange(
            url(SPEC_BASE + "?offset=0&limit=20"), HttpMethod.GET, request, String.class);

    assertThat(partial.getStatusCode())
        .as("a partial window is never 206")
        .isEqualTo(HttpStatus.OK);
    assertThat(partial.getHeaders().getFirst("X-Total-Count")).isEqualTo("3");
    assertThat(partial.getHeaders().getFirst("X-Result-Count")).isEqualTo("1");
    assertThat(partial.getHeaders().containsHeader(HttpHeaders.LINK))
        .as("no Link header on a partial window")
        .isFalse();
    assertThat(complete.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(complete.getHeaders().containsHeader(HttpHeaders.LINK))
        .as("no Link header on a complete window")
        .isFalse();
  }

  private CreatedDraft createNamedDraft(String specKey, String name) {
    HttpEntity<String> request =
        withAuth(
            FunctionalTestJwtSupport.devopsToken(),
            "{\"specKey\": \"%s\", \"name\": \"%s\"}".formatted(specKey, name));
    ResponseEntity<String> response =
        restTemplate.exchange(url(SPEC_BASE), HttpMethod.POST, request, String.class);
    var body = readTree(response.getBody());
    return new CreatedDraft(
        body.path("draftId").asText(), body.path("id").asText(), response.getHeaders().getETag());
  }

  // The kind seed script resumes an interrupted DRAFT with this exact request, so the real list
  // must carry the draftId when it is asked for and must leave it out when it is not.
  @Test
  void draftListCarriesTheDraftIdOnlyWhenFieldsAsksForIt() {
    CreatedDraft draft = createNamedDraft("functional-list-draft-id", "FunctionalListDraftId");

    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.devopsToken());
    ResponseEntity<String> withFields =
        restTemplate.exchange(
            url(SPEC_BASE + "?lifecycleStatus=DRAFT&name=FunctionalListDraftId&fields=id,draftId"),
            HttpMethod.GET,
            request,
            String.class);
    ResponseEntity<String> defaults =
        restTemplate.exchange(
            url(SPEC_BASE + "?lifecycleStatus=DRAFT&name=FunctionalListDraftId"),
            HttpMethod.GET,
            request,
            String.class);

    assertThat(withFields.getStatusCode()).isEqualTo(HttpStatus.OK);
    var asked = readTree(withFields.getBody()).get(0);
    assertThat(asked.path("draftId").asText()).isEqualTo(draft.draftId());
    assertThat(asked.path("id").asText()).isEqualTo(draft.specId());

    assertThat(defaults.getStatusCode()).isEqualTo(HttpStatus.OK);
    var plain = readTree(defaults.getBody()).get(0);
    assertThat(plain.path("id").asText()).isEqualTo(draft.specId());
    assertThat(plain.has("draftId")).as("the default list leaves draftId out").isFalse();
  }

  @Test
  void callerWithoutBusopsOrDevopsIsRejected() {
    HttpEntity<Void> request = withAuth(FunctionalTestJwtSupport.negativeToken());
    ResponseEntity<String> response =
        restTemplate.exchange(url(SPEC_BASE), HttpMethod.GET, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }
}

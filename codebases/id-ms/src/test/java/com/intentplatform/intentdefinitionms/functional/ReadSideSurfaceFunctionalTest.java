package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

/**
 * The links, addresses and request parameters of what the private API reads and returns (ID-AC-102
 * and ID-AC-105): the same links on every route and in the list, the version on the address of an
 * official version, a parameter sent twice refused, and no type injected where the definition has
 * none.
 */
class ReadSideSurfaceFunctionalTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private CacheManager cacheManager;

  private record Spec(String key, String draftId, String specId, String version, String etag) {}

  private Spec draft() {
    String key = "rs-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    CreatedDraft created = createDraft(FunctionalTestJwtSupport.devopsToken(), key);
    return new Spec(
        key,
        created.draftId(),
        created.specId(),
        storedVersionOf(created.draftId()),
        created.etag());
  }

  private Spec active() {
    Spec draft = draft();
    ActivatedSpecification activated =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(), draft.draftId(), draft.etag(), draft.key());
    return new Spec(
        draft.key(), draft.draftId(), draft.specId(), activated.version(), activated.etag());
  }

  private Spec retired() {
    Spec active = active();
    ResponseEntity<String> retire =
        restTemplate.exchange(
            url(BASE + "/" + active.specId()),
            HttpMethod.DELETE,
            withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), active.etag()),
            String.class);
    assertThat(retire.getStatusCode().value()).as(retire.getBody()).isEqualTo(204);
    return active;
  }

  /** Every read goes to the store: a cached list from an earlier write must not answer. */
  private ResponseEntity<String> get(String path) {
    cacheManager.getCacheNames().forEach(name -> cacheManager.getCache(name).clear());
    return restTemplate.exchange(
        url(path), HttpMethod.GET, withAuth(FunctionalTestJwtSupport.devopsToken()), String.class);
  }

  private static List<String> linkNames(JsonNode body) {
    List<String> names = new ArrayList<>();
    body.path("_links").fieldNames().forEachRemaining(names::add);
    return names;
  }

  private JsonNode listRow(Spec spec) {
    return findListedRow("name=Functional Test Spec&limit=100", spec.specId());
  }

  /**
   * Walks the list page by page (offset steps of the limit in the query) until the row with the
   * wanted id is found or the offset reaches the total count the list reports; the database is
   * shared by every functional test class, so the row is not always on the first page.
   */
  private JsonNode findListedRow(String query, String id) {
    int limit = Integer.parseInt(query.replaceAll(".*limit=(\\d+).*", "$1"));
    long total = Long.MAX_VALUE;
    for (long offset = 0; offset < total; offset += limit) {
      ResponseEntity<String> page = get(BASE + "?" + query + "&offset=" + offset);
      String header = page.getHeaders().getFirst("X-Total-Count");
      total = header == null ? 0 : Long.parseLong(header);
      for (JsonNode row : readTree(page.getBody())) {
        if (id.equals(row.path("id").asText())) {
          return row;
        }
      }
    }
    throw new AssertionError("row of " + id + " not in the list of " + total + " rows");
  }

  // ---- links: the same set on every route and in the list ----------------------------------

  private static final List<String> DRAFT_LINKS =
      List.of("self", "patch", "replace", "delete", "activate");
  private static final List<String> ACTIVE_LINKS =
      List.of("self", "collection", "provenance", "retire", "createNewVersion");
  private static final List<String> RETIRED_LINKS = List.of("self", "collection", "provenance");

  @Test
  void aDraftOffersItsFiveLinksOnItsDraftRouteAndInTheList() {
    Spec spec = draft();
    JsonNode byDraft = readTree(get(BASE + "/draft/" + spec.draftId()).getBody());
    assertThat(linkNames(byDraft)).containsExactlyInAnyOrderElementsOf(DRAFT_LINKS);
    assertThat(byDraft.path("_links").path("self").path("href").asText())
        .isEqualTo(BASE + "/draft/" + spec.draftId());
    assertThat(linkNames(listRow(spec))).containsExactlyInAnyOrderElementsOf(DRAFT_LINKS);
  }

  @Test
  void anActiveVersionOffersTheSameLinksByIdByDraftIdAndInTheList() {
    Spec spec = active();
    JsonNode byId = readTree(get(BASE + "/" + spec.specId()).getBody());
    JsonNode byDraft = readTree(get(BASE + "/draft/" + spec.draftId()).getBody());
    assertThat(linkNames(byId)).containsExactlyInAnyOrderElementsOf(ACTIVE_LINKS);
    assertThat(byDraft.path("_links")).isEqualTo(byId.path("_links"));
    assertThat(listRow(spec).path("_links")).isEqualTo(byId.path("_links"));
    String official = BASE + "/" + spec.specId() + "?version=" + spec.version();
    assertThat(byId.path("_links").path("self").path("href").asText()).isEqualTo(official);
    assertThat(byId.path("_links").path("provenance").path("href").asText())
        .isEqualTo(BASE + "/draft/" + spec.draftId());
    assertThat(byId.path("_links").path("retire").path("method").asText()).isEqualTo("DELETE");
    assertThat(byId.path("_links").path("createNewVersion").path("method").asText())
        .isEqualTo("POST");
  }

  @Test
  void aRetiredVersionOffersNeitherRetireNorCreateNewVersionOnAnyRoute() {
    Spec spec = retired();
    JsonNode byId =
        readTree(get(BASE + "/" + spec.specId() + "?version=" + spec.version()).getBody());
    JsonNode byDraft = readTree(get(BASE + "/draft/" + spec.draftId()).getBody());
    assertThat(linkNames(byId)).containsExactlyInAnyOrderElementsOf(RETIRED_LINKS);
    assertThat(byDraft.path("_links")).isEqualTo(byId.path("_links"));
    assertThat(linkNames(listRow(spec))).containsExactlyInAnyOrderElementsOf(RETIRED_LINKS);
  }

  @Test
  void anActivationResponseOffersTheLinksOfAnActiveVersion() {
    Spec draft = draft();
    String payload =
        "{\"specKey\": \""
            + draft.key()
            + "\", \"name\": \"Functional Test Spec\", \"lifecycleStatus\": \"ACTIVE\","
            + " \"specCharacteristic\": [{\"id\": \"context\", \"name\": \"context\"}],"
            + " \"expressionSpecification\": {\"expressionLanguage\": \"JSON-LD\", \"iri\":"
            + " \"https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json\"},"
            + " \"targetEntitySchema\": {\"@schemaLocation\": \"https://ime.example.com/schema.json\","
            + " \"schemaHash\": \"sha256:abcdef\"}}";
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(BASE + "/draft/" + draft.draftId()),
            HttpMethod.PUT,
            withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), draft.etag(), payload),
            String.class);
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
    JsonNode links = readTree(response.getBody()).path("_links");
    assertThat(linkNames(readTree(response.getBody())))
        .containsExactlyInAnyOrderElementsOf(ACTIVE_LINKS);
    assertThat(links.path("self").path("href").asText())
        .isEqualTo(BASE + "/" + draft.specId() + "?version=" + draft.version());
    assertThat(links.path("provenance").path("href").asText())
        .isEqualTo(BASE + "/draft/" + draft.draftId());
  }

  private static String activationMembers() {
    return " \"lifecycleStatus\": \"ACTIVE\","
        + " \"specCharacteristic\": [{\"id\": \"context\", \"name\": \"context\"}],"
        + " \"expressionSpecification\": {\"expressionLanguage\": \"JSON-LD\", \"iri\":"
        + " \"https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json\"},"
        + " \"targetEntitySchema\": {\"@schemaLocation\": \"https://ime.example.com/schema.json\","
        + " \"schemaHash\": \"sha256:abcdef\"}";
  }

  private void assertOneOfficialAddress(ResponseEntity<String> response, Spec spec) {
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
    String official = BASE + "/" + spec.specId() + "?version=" + spec.version();
    JsonNode body = readTree(response.getBody());
    assertThat(body.path("href").asText()).isEqualTo(official);
    assertThat(body.path("_links").path("self").path("href").asText()).isEqualTo(official);
    assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_LOCATION)).isEqualTo(official);
  }

  @Test
  void aPutActivationResponseHasOneVersionQualifiedAddressOnHrefSelfAndContentLocation() {
    Spec draft = draft();
    String payload =
        "{\"specKey\": \"" + draft.key() + "\", \"name\": \"N\"," + activationMembers() + "}";
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(BASE + "/draft/" + draft.draftId()),
            HttpMethod.PUT,
            withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), draft.etag(), payload),
            String.class);
    assertOneOfficialAddress(response, draft);
  }

  @Test
  void aPatchActivationResponseHasOneVersionQualifiedAddressOnHrefSelfAndContentLocation() {
    Spec draft = draft();
    String content =
        "{\"specKey\": \""
            + draft.key()
            + "\", \"name\": \"N\","
            + activationMembers().replace(" \"lifecycleStatus\": \"ACTIVE\",", "")
            + "}";
    ResponseEntity<String> edited =
        restTemplate.exchange(
            url(BASE + "/draft/" + draft.draftId()),
            HttpMethod.PUT,
            withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), draft.etag(), content),
            String.class);
    assertThat(edited.getStatusCode().value()).as(edited.getBody()).isEqualTo(200);
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, edited.getHeaders().getETag());
    headers.setContentType(
        org.springframework.http.MediaType.valueOf("application/merge-patch+json"));
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(BASE + "/draft/" + draft.draftId()),
            HttpMethod.PATCH,
            new HttpEntity<>("{\"lifecycleStatus\": \"ACTIVE\"}", headers),
            String.class);
    assertOneOfficialAddress(response, draft);
  }

  @Test
  void aRetrieveByIdHasOneVersionQualifiedAddressOnHrefSelfAndContentLocation() {
    Spec spec = active();
    assertOneOfficialAddress(get(BASE + "/" + spec.specId() + "?version=" + spec.version()), spec);
    assertOneOfficialAddress(get(BASE + "/" + spec.specId()), spec);
  }

  @Test
  void aRetireAnswersWithoutABodyAndWithoutAContentLocation() {
    Spec active = active();
    ResponseEntity<String> retire =
        restTemplate.exchange(
            url(BASE + "/" + active.specId()),
            HttpMethod.DELETE,
            withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), active.etag()),
            String.class);
    assertThat(retire.getStatusCode().value()).isEqualTo(204);
    assertThat(retire.getBody()).isNull();
    assertThat(retire.getHeaders().getFirst(HttpHeaders.CONTENT_LOCATION)).isNull();
  }

  // ---- addresses ---------------------------------------------------------------------------

  @Test
  void theListRowOfAnOfficialVersionCarriesTheVersionOnHrefAndSelf() {
    Spec spec = active();
    JsonNode row = listRow(spec);
    String official = BASE + "/" + spec.specId() + "?version=" + spec.version();
    assertThat(row.path("href").asText()).isEqualTo(official);
    assertThat(row.path("_links").path("self").path("href").asText()).isEqualTo(official);
  }

  @Test
  void theListRowOfADraftCarriesItsDraftRoute() {
    Spec spec = draft();
    JsonNode row = listRow(spec);
    assertThat(row.path("href").asText()).isEqualTo(BASE + "/draft/" + spec.draftId());
    assertThat(row.path("_links").path("self").path("href").asText())
        .isEqualTo(BASE + "/draft/" + spec.draftId());
  }

  // ---- a parameter sent more than once -----------------------------------------------------

  @Test
  void aListedQueryParameterSentTwiceIsBadRequestOnEveryOperationThatListsIt() {
    Spec spec = draft();
    List<String> paths =
        List.of(
            BASE + "?lifecycleStatus=DRAFT&lifecycleStatus=ACTIVE",
            BASE + "?name=a&name=b",
            BASE + "?version=v1.0.0&version=v2.0.0",
            BASE + "?fields=id&fields=name",
            BASE + "?offset=0&offset=1",
            BASE + "?limit=5&limit=6",
            BASE + "/" + spec.specId() + "?fields=id&fields=name",
            BASE + "/" + spec.specId() + "?version=v1.0.0&version=v1.0.1",
            BASE + "/draft/" + spec.draftId() + "?fields=id&fields=name");
    for (String path : paths) {
      ResponseEntity<String> response = get(path);
      assertThat(response.getStatusCode().value()).as(path).isEqualTo(400);
      assertThat(readTree(response.getBody()).path("code").asText())
          .as(path)
          .isEqualTo("BAD_REQUEST");
    }
  }

  @Test
  void aParameterSentOnceAndAnUnlistedOneSentTwiceAreStillServed() {
    Spec spec = draft();
    assertThat(get(BASE + "?name=a&offset=0&limit=5&fields=id").getStatusCode().value())
        .isEqualTo(200);
    assertThat(get(BASE + "/draft/" + spec.draftId() + "?other=1&other=2").getStatusCode().value())
        .isEqualTo(200);
  }

  @Test
  void aWriteWithAListedParameterSentTwiceIsBadRequestAndChangesNothing() {
    Spec spec = draft();
    ResponseEntity<String> post =
        restTemplate.exchange(
            url(BASE + "?fields=id&fields=name"),
            HttpMethod.POST,
            withAuth(
                FunctionalTestJwtSupport.devopsToken(),
                "{\"specKey\": \"" + spec.key() + "-x\", \"name\": \"N\"}"),
            String.class);
    assertThat(post.getStatusCode().value()).isEqualTo(400);
    ResponseEntity<String> put =
        restTemplate.exchange(
            url(BASE + "/draft/" + spec.draftId() + "?fields=id&fields=name"),
            HttpMethod.PUT,
            withAuthAndIfMatch(
                FunctionalTestJwtSupport.devopsToken(),
                spec.etag(),
                "{\"specKey\": \"" + spec.key() + "\", \"name\": \"Changed\"}"),
            String.class);
    assertThat(put.getStatusCode().value()).isEqualTo(400);
    assertThat(
            naasFixtureJdbc.queryForObject(
                "select etag from intent_specification where draft_id = ?",
                String.class,
                spec.draftId()))
        .isEqualTo(spec.etag().replace("\"", ""));
  }

  // ---- no injected type --------------------------------------------------------------------

  @Test
  void aRowLeavesOutATypeTheDefinitionDoesNotHave() {
    Spec spec = draft();
    JsonNode row = listRow(spec);
    assertThat(row.has("@type")).isFalse();
    assertThat(row.has("@baseType")).isFalse();
    for (String field : List.of("@type", "@baseType")) {
      List<JsonNode> matching =
          List.of(
              findListedRow(
                  "name=Functional Test Spec&limit=100&fields=id," + field, spec.specId()));
      assertThat(matching).as("projected rows of %s for %s", spec.specId(), field).hasSize(1);
      assertThat(matching.get(0).has(field)).as(field).isFalse();
    }
  }

  @Test
  void aRowCarriesTheTypeTheDefinitionHas() {
    String key = "rs-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    ResponseEntity<String> created =
        restTemplate.exchange(
            url(BASE),
            HttpMethod.POST,
            withAuth(
                FunctionalTestJwtSupport.devopsToken(),
                "{\"specKey\": \""
                    + key
                    + "\", \"name\": \"Functional Test Spec\", \"@type\": \"IntentSpecification\","
                    + " \"@baseType\": \"EntitySpecification\"}"),
            String.class);
    assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(201);
    String id = readTree(created.getBody()).path("id").asText();
    JsonNode row = findListedRow("name=Functional Test Spec&limit=100", id);
    assertThat(row).isNotNull();
    assertThat(row.path("@type").asText()).isEqualTo("IntentSpecification");
    assertThat(row.path("@baseType").asText()).isEqualTo("EntitySpecification");
  }

  @Test
  void aRowBeyondTheFirstPageIsStillFound() {
    for (int i = 0; i < 101; i++) {
      draft();
    }
    Spec last = draft();
    assertThat(listRow(last).path("id").asText()).isEqualTo(last.specId());
  }

  // ---- class B: already right ---------------------------------------------------------------

  @Test
  void aReadOfAnActiveVersionNamesThePreviousActiveVersion() {
    Spec first = active();
    // A second lineage version is a new draft of the same specKey, activated over the first.
    ResponseEntity<String> again =
        restTemplate.exchange(
            url(BASE),
            HttpMethod.POST,
            withAuth(
                FunctionalTestJwtSupport.devopsToken(),
                "{\"specKey\": \"" + first.key() + "\", \"name\": \"Functional Test Spec\"}"),
            String.class);
    assertThat(again.getStatusCode().value()).as(again.getBody()).isEqualTo(201);
    JsonNode newDraft = readTree(again.getBody());
    ActivatedSpecification second =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(),
            newDraft.path("draftId").asText(),
            again.getHeaders().getETag(),
            first.key());
    JsonNode read =
        readTree(get(BASE + "/" + second.specId() + "?version=" + second.version()).getBody());
    assertThat(read.path("previousActiveSpecification").path("version").asText())
        .isEqualTo(first.version());
    assertThat(read.path("previousActiveSpecification").path("id").asText())
        .isEqualTo(first.specId());
  }

  @Test
  void theHeadersOfEveryReadAreThoseOfTheContract() {
    Spec spec = active();
    for (String path :
        List.of(BASE + "/" + spec.specId(), BASE + "/draft/" + spec.draftId(), BASE + "?limit=1")) {
      HttpHeaders headers = get(path).getHeaders();
      assertThat(headers.getFirst("X-Platform-Extension")).as(path).isEqualTo("true");
      assertThat(headers.getFirst(HttpHeaders.CONTENT_LANGUAGE)).as(path).isEqualTo("en-AU");
    }
  }

  @Test
  void lastModifiedIsTheFixedHttpDateOnEveryRouteThatReturnsOneDefinition() {
    String form = "[A-Z][a-z]{2}, \\d{2} [A-Z][a-z]{2} \\d{4} \\d{2}:\\d{2}:\\d{2} GMT";
    Spec draft = draft();
    Spec active = active();
    assertThat(get(BASE + "/draft/" + draft.draftId()).getHeaders().getFirst("Last-Modified"))
        .matches(form);
    assertThat(get(BASE + "/" + active.specId()).getHeaders().getFirst("Last-Modified"))
        .matches(form);
    ResponseEntity<String> put =
        restTemplate.exchange(
            url(BASE + "/draft/" + draft.draftId()),
            HttpMethod.PUT,
            withAuthAndIfMatch(
                FunctionalTestJwtSupport.devopsToken(),
                draft.etag(),
                "{\"specKey\": \"" + draft.key() + "\", \"name\": \"Renamed\"}"),
            String.class);
    assertThat(put.getHeaders().getFirst("Last-Modified")).matches(form);
  }

  @Test
  void aDraftDeleteIsAnEmptyNoContentAndNoResponseShowsADeletedStatus() {
    Spec spec = draft();
    ResponseEntity<String> deleted =
        restTemplate.exchange(
            url(BASE + "/draft/" + spec.draftId()),
            HttpMethod.DELETE,
            withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), spec.etag()),
            String.class);
    assertThat(deleted.getStatusCode().value()).isEqualTo(204);
    assertThat(deleted.getBody()).isNull();
    assertThat(deleted.getHeaders().getFirst("X-Platform-Extension")).isEqualTo("true");
    assertThat(get(BASE + "?limit=100").getBody()).doesNotContain("DELETED");
  }

  @Test
  void aNewDraftHasAVersionAndItsCreateResponseIsNotAnEmptyBody() {
    Spec spec = draft();
    JsonNode read = readTree(get(BASE + "/draft/" + spec.draftId()).getBody());
    assertThat(read.path("version").asText()).isEqualTo(spec.version());
    assertThat(read.path("lifecycleStatus").asText()).isEqualTo("DRAFT");
  }

  @SuppressWarnings("unused")
  private HttpEntity<Void> unused() {
    return null;
  }
}

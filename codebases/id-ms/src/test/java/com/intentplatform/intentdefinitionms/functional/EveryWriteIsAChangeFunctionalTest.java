package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Every accepted write of a DRAFT is a change (ID-AC-097, ID-AC-099, ID-AC-102): a new, distinct
 * {@code ETag} even for writes that follow at once or leave the content as it was, a new {@code
 * lastUpdate} and its own audit record, and one instant for the response, the stored row, a later
 * read and {@code Last-Modified}.
 */
class EveryWriteIsAChangeFunctionalTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";

  private record Draft(String key, String draftId, String createEtag, JsonNode createBody) {}

  private Draft create() {
    String key = "ew-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    String body =
        "{\"specKey\": \""
            + key
            + "\", \"naasId\": \""
            + UUID.randomUUID()
            + "\", \"version\": \"v1.0.0\", \"name\": \"N\"}";
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(BASE),
            HttpMethod.POST,
            withAuth(FunctionalTestJwtSupport.devopsToken(), body),
            String.class);
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
    JsonNode tree = readTree(response.getBody());
    return new Draft(key, tree.path("draftId").asText(), response.getHeaders().getETag(), tree);
  }

  private String storedEtag(Draft draft) {
    return naasFixtureJdbc.queryForObject(
        "select etag from intent_specification where draft_id = ?", String.class, draft.draftId());
  }

  private ResponseEntity<String> put(Draft draft, String name) {
    return restTemplate.exchange(
        url(BASE + "/draft/" + draft.draftId()),
        HttpMethod.PUT,
        withAuthAndIfMatch(
            FunctionalTestJwtSupport.devopsToken(),
            storedEtag(draft),
            "{\"specKey\": \"" + draft.key() + "\", \"name\": \"" + name + "\"}"),
        String.class);
  }

  private ResponseEntity<String> patch(Draft draft, String json) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, storedEtag(draft));
    headers.setContentType(MediaType.valueOf("application/merge-patch+json"));
    return restTemplate.exchange(
        url(BASE + "/draft/" + draft.draftId()),
        HttpMethod.PATCH,
        new HttpEntity<>(json, headers),
        String.class);
  }

  private ResponseEntity<String> read(Draft draft) {
    return restTemplate.exchange(
        url(BASE + "/draft/" + draft.draftId()),
        HttpMethod.GET,
        withAuth(FunctionalTestJwtSupport.devopsToken()),
        String.class);
  }

  private long auditRecords(Draft draft, String operation) {
    return naasFixtureJdbc.queryForObject(
        "select count(*) from id_ms_audit where operation = ? and spec_key = ? and result = 'SUCCESS'",
        Long.class,
        operation,
        draft.key());
  }

  /** The instant a {@code Last-Modified} header names, to the second. */
  private static Instant lastModifiedInstant(ResponseEntity<String> response) {
    return ZonedDateTime.parse(
            response.getHeaders().getFirst(HttpHeaders.LAST_MODIFIED),
            DateTimeFormatter.RFC_1123_DATE_TIME)
        .toInstant();
  }

  @Test
  void aPutThatChangesNothingGetsANewEtagANewLastUpdateAndItsOwnAuditRecord() {
    Draft draft = create();
    String createdEtag = storedEtag(draft);
    ResponseEntity<String> first = put(draft, "N");
    assertThat(first.getStatusCode().value()).as(first.getBody()).isEqualTo(200);
    ResponseEntity<String> second = put(draft, "N");
    assertThat(second.getStatusCode().value()).as(second.getBody()).isEqualTo(200);

    String firstEtag = first.getHeaders().getETag();
    String secondEtag = second.getHeaders().getETag();
    assertThat(List.of(createdEtag, firstEtag, secondEtag)).doesNotHaveDuplicates();
    assertThat(secondEtag).isEqualTo(read(draft).getHeaders().getETag());
    Instant created = Instant.parse(draft.createBody().path("creationDate").asText());
    Instant firstUpdate = Instant.parse(readTree(first.getBody()).path("lastUpdate").asText());
    Instant secondUpdate = Instant.parse(readTree(second.getBody()).path("lastUpdate").asText());
    assertThat(firstUpdate).isAfter(created);
    assertThat(secondUpdate).isAfter(firstUpdate);
    assertThat(auditRecords(draft, "REPLACE_DRAFT_SPECIFICATION")).isEqualTo(2);
  }

  @Test
  void aPatchThatChangesNothingGetsANewEtagANewLastUpdateAndItsOwnAuditRecord() {
    Draft draft = create();
    String createdEtag = storedEtag(draft);
    ResponseEntity<String> first = patch(draft, "{\"name\": \"N\"}");
    assertThat(first.getStatusCode().value()).as(first.getBody()).isEqualTo(200);
    ResponseEntity<String> second = patch(draft, "{}");
    assertThat(second.getStatusCode().value()).as(second.getBody()).isEqualTo(200);

    assertThat(List.of(createdEtag, first.getHeaders().getETag(), second.getHeaders().getETag()))
        .doesNotHaveDuplicates();
    assertThat(Instant.parse(readTree(second.getBody()).path("lastUpdate").asText()))
        .isAfter(Instant.parse(readTree(first.getBody()).path("lastUpdate").asText()));
    assertThat(auditRecords(draft, "PATCH_DRAFT_SPECIFICATION")).isEqualTo(2);
  }

  @Test
  void writesThatFollowAtOnceNeverRepeatAnEtagOrALastUpdate() {
    Draft draft = create();
    Set<String> etags = new HashSet<>();
    etags.add(storedEtag(draft));
    List<Instant> updates = new ArrayList<>();
    for (int write = 0; write < 25; write++) {
      ResponseEntity<String> response = put(draft, "N");
      assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
      assertThat(etags.add(response.getHeaders().getETag()))
          .as("write " + write + " gave an ETag the row had before")
          .isTrue();
      updates.add(Instant.parse(readTree(response.getBody()).path("lastUpdate").asText()));
    }
    for (int index = 1; index < updates.size(); index++) {
      assertThat(updates.get(index)).isAfter(updates.get(index - 1));
    }
  }

  @Test
  void aStaleEtagOfAnEarlierNoChangeWriteIsRefused() {
    Draft draft = create();
    String before = storedEtag(draft);
    assertThat(put(draft, "N").getStatusCode().value()).isEqualTo(200);

    ResponseEntity<String> stale =
        restTemplate.exchange(
            url(BASE + "/draft/" + draft.draftId()),
            HttpMethod.PUT,
            withAuthAndIfMatch(
                FunctionalTestJwtSupport.devopsToken(),
                before,
                "{\"specKey\": \"" + draft.key() + "\", \"name\": \"N\"}"),
            String.class);

    assertThat(stale.getStatusCode().value()).isEqualTo(412);
  }

  @Test
  void theCreateResponseTheStoredRowALaterReadAndLastModifiedAgreeOnOneInstant() {
    String key = "ew-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    ResponseEntity<String> created =
        restTemplate.exchange(
            url(BASE),
            HttpMethod.POST,
            withAuth(
                FunctionalTestJwtSupport.devopsToken(),
                "{\"specKey\": \""
                    + key
                    + "\", \"naasId\": \""
                    + UUID.randomUUID()
                    + "\", \"version\": \"v1.0.0\", \"name\": \"N\"}"),
            String.class);
    JsonNode body = readTree(created.getBody());
    Draft draft =
        new Draft(key, body.path("draftId").asText(), created.getHeaders().getETag(), body);

    Instant creationDate = Instant.parse(body.path("creationDate").asText());
    Instant lastUpdate = Instant.parse(body.path("lastUpdate").asText());
    assertThat(lastUpdate).isEqualTo(creationDate);
    assertThat(lastModifiedInstant(created)).isEqualTo(lastUpdate.truncatedTo(ChronoUnit.SECONDS));
    JsonNode later = readTree(read(draft).getBody());
    assertThat(later.path("creationDate").asText()).isEqualTo(body.path("creationDate").asText());
    assertThat(later.path("lastUpdate").asText()).isEqualTo(body.path("lastUpdate").asText());
    assertThat(
            naasFixtureJdbc.queryForObject(
                "select created_at = updated_at from intent_specification where draft_id = ?",
                Boolean.class,
                draft.draftId()))
        .isTrue();
  }

  @Test
  void anEditResponseALaterReadTheStoredRowAndLastModifiedAgreeOnOneInstant() {
    Draft draft = create();
    ResponseEntity<String> edited = put(draft, "Renamed");
    JsonNode body = readTree(edited.getBody());
    Instant lastUpdate = Instant.parse(body.path("lastUpdate").asText());

    assertThat(body.path("creationDate").asText())
        .isEqualTo(draft.createBody().path("creationDate").asText());
    assertThat(lastModifiedInstant(edited)).isEqualTo(lastUpdate.truncatedTo(ChronoUnit.SECONDS));
    ResponseEntity<String> read = read(draft);
    JsonNode later = readTree(read.getBody());
    assertThat(later.path("lastUpdate").asText()).isEqualTo(body.path("lastUpdate").asText());
    assertThat(later.path("creationDate").asText()).isEqualTo(body.path("creationDate").asText());
    assertThat(lastModifiedInstant(read)).isEqualTo(lastUpdate.truncatedTo(ChronoUnit.SECONDS));
    assertThat(
            naasFixtureJdbc
                .queryForObject(
                    "select updated_at from intent_specification where draft_id = ?",
                    java.sql.Timestamp.class,
                    draft.draftId())
                .toInstant())
        .isEqualTo(lastUpdate);
  }

  @Test
  void anActivationAndARetirementCarryOneInstantToTheBodyTheRowAndTheNewEtag() {
    String key = "ew-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), key);
    ActivatedSpecification active =
        activateDraft(FunctionalTestJwtSupport.devopsToken(), draft.draftId(), draft.etag(), key);

    assertThat(active.etag()).isNotEqualTo(draft.etag());
    assertThat(active.etag()).isEqualTo("\"" + etagOfRow(draft.draftId()) + "\"");
    Instant activatedUpdate = storedUpdatedAt(draft.draftId());
    JsonNode activeRead =
        readTree(
            restTemplate
                .exchange(
                    url(BASE + "/draft/" + draft.draftId()),
                    HttpMethod.GET,
                    withAuth(FunctionalTestJwtSupport.devopsToken()),
                    String.class)
                .getBody());
    assertThat(activeRead.path("lastUpdate").asText()).isEqualTo(activatedUpdate.toString());
    assertThat(activeRead.path("creationDate").asText())
        .isEqualTo(storedCreatedAt(draft.draftId()).toString());

    ResponseEntity<String> retired =
        restTemplate.exchange(
            url(BASE + "/" + active.specId()),
            HttpMethod.DELETE,
            withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), active.etag()),
            String.class);
    assertThat(retired.getStatusCode().value()).isEqualTo(204);

    assertThat("\"" + etagOfRow(draft.draftId()) + "\"").isNotEqualTo(active.etag());
    assertThat(storedUpdatedAt(draft.draftId())).isAfter(activatedUpdate);
    JsonNode retiredRead =
        readTree(
            restTemplate
                .exchange(
                    url(BASE + "/draft/" + draft.draftId()),
                    HttpMethod.GET,
                    withAuth(FunctionalTestJwtSupport.devopsToken()),
                    String.class)
                .getBody());
    assertThat(retiredRead.path("lastUpdate").asText())
        .isEqualTo(storedUpdatedAt(draft.draftId()).toString());
    assertThat(retiredRead.path("statusChangeDate").asText())
        .isEqualTo(retiredRead.path("lastUpdate").asText());
  }

  private String etagOfRow(String draftId) {
    return naasFixtureJdbc.queryForObject(
        "select etag from intent_specification where draft_id = ?", String.class, draftId);
  }

  private Instant storedUpdatedAt(String draftId) {
    return naasFixtureJdbc
        .queryForObject(
            "select updated_at from intent_specification where draft_id = ?",
            java.sql.Timestamp.class,
            draftId)
        .toInstant();
  }

  private Instant storedCreatedAt(String draftId) {
    return naasFixtureJdbc
        .queryForObject(
            "select created_at from intent_specification where draft_id = ?",
            java.sql.Timestamp.class,
            draftId)
        .toInstant();
  }
}

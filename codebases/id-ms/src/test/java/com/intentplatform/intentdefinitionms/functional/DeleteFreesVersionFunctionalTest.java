package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Delete of a DRAFT frees its version on its major track (OpenSpec change {@code
 * feat-1770-id-ms-major-tracks}, task 4.4; ID-SL-013; ID MS specification sections 3.8, 3.11 and
 * 10; ID-AC-035, ID-AC-166 parts a, c, e and f). No publication item exists in this slice, so no
 * version was ever sent or queued and every deleted version is free again.
 */
class DeleteFreesVersionFunctionalTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private JdbcTemplate jdbc;

  private record Draft(String draftId, String etag) {}

  private static String newKey() {
    return "df-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  private ResponseEntity<String> post(String key, String naasId, String version) {
    ObjectNode body = JSON.createObjectNode();
    body.put("specKey", key).put("naasId", naasId).put("version", version).put("name", "N");
    return restTemplate.exchange(
        url(BASE),
        HttpMethod.POST,
        withAuth(FunctionalTestJwtSupport.busopsToken(), body.toString()),
        String.class);
  }

  private Draft create(String key, String naasId, String version) {
    ResponseEntity<String> response = post(key, naasId, version);
    assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
    return new Draft(
        readTree(response.getBody()).path("draftId").asText(), response.getHeaders().getETag());
  }

  private ResponseEntity<String> delete(Draft draft, String etag) {
    return restTemplate.exchange(
        url(BASE + "/draft/" + draft.draftId()),
        HttpMethod.DELETE,
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), etag),
        String.class);
  }

  private void activateRows(String key) {
    jdbc.update(
        "update intent_specification set lifecycle_status = 'ACTIVE' where draft_id ="
            + " (select min(draft_id) from intent_specification where spec_key = ?)",
        key);
  }

  @Test
  @DisplayName(
      "ID-AC-166 (a): after a delete the same version is created again, with a new draftId")
  void aDeletedVersionIsFreeAgain() {
    String key = newKey();
    String naasId = UUID.randomUUID().toString();
    create(key, naasId, "v1.0.0");
    Draft second = create(key, naasId, "v1.2.0");
    assertThat(post(key, naasId, "v1.2.0").getStatusCode().value()).isEqualTo(422);

    assertThat(delete(second, second.etag()).getStatusCode().value()).isEqualTo(204);
    ResponseEntity<String> again = post(key, naasId, "v1.2.0");

    assertThat(again.getStatusCode().value()).as(again.getBody()).isEqualTo(201);
    JsonNode body = readTree(again.getBody());
    assertThat(body.path("version").asText()).isEqualTo("v1.2.0");
    assertThat(body.path("draftId").asText()).isNotEqualTo(second.draftId());
    assertThat(body.path("naasId").asText()).isEqualTo(naasId);
  }

  @Test
  @DisplayName("ID-AC-166 (c): an ETag of the deleted DRAFT never fits the new DRAFT")
  void theOldEtagIsRefusedOnTheNewDraft() {
    String key = newKey();
    String naasId = UUID.randomUUID().toString();
    create(key, naasId, "v1.0.0");
    Draft old = create(key, naasId, "v1.2.0");
    assertThat(delete(old, old.etag()).getStatusCode().value()).isEqualTo(204);
    ResponseEntity<String> again = post(key, naasId, "v1.2.0");
    String newId = readTree(again.getBody()).path("draftId").asText();

    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, old.etag());
    headers.setContentType(MediaType.valueOf("application/merge-patch+json"));
    ResponseEntity<String> patched =
        restTemplate.exchange(
            url(BASE + "/draft/" + newId),
            HttpMethod.PATCH,
            new HttpEntity<>("{\"description\": \"x\"}", headers),
            String.class);
    ResponseEntity<String> put =
        restTemplate.exchange(
            url(BASE + "/draft/" + newId),
            HttpMethod.PUT,
            withAuthAndIfMatch(
                FunctionalTestJwtSupport.devopsToken(),
                old.etag(),
                "{\"specKey\": \"" + key + "\", \"name\": \"N\"}"),
            String.class);
    ResponseEntity<String> deleted =
        restTemplate.exchange(
            url(BASE + "/draft/" + newId),
            HttpMethod.DELETE,
            withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), old.etag()),
            String.class);

    for (ResponseEntity<String> response : new ResponseEntity[] {patched, put, deleted}) {
      assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(412);
      assertThat(readTree(response.getBody()).path("reason").asText()).isEqualTo("ETAG_MISMATCH");
    }
    assertThat(
            jdbc.queryForObject(
                "select count(*) from intent_specification where draft_id = ?",
                Integer.class,
                newId))
        .isEqualTo(1);
  }

  @Test
  @DisplayName("ID-AC-166 (e): deleting the only v1.0.0 DRAFT keeps the major open for v1.0.0")
  void theMajorStaysOpenAfterTheLastDraftIsDeleted() {
    String key = newKey();
    String naasId = UUID.randomUUID().toString();
    Draft only = create(key, naasId, "v1.0.0");
    ResponseEntity<String> first =
        restTemplate.exchange(
            url(BASE + "/draft/" + only.draftId()),
            HttpMethod.GET,
            withAuth(FunctionalTestJwtSupport.busopsToken()),
            String.class);
    String specId = readTree(first.getBody()).path("id").asText();

    assertThat(delete(only, only.etag()).getStatusCode().value()).isEqualTo(204);

    assertThat(
            jdbc.queryForObject(
                "select count(*) from naas_major_track where spec_key = ? and naas_id = ?",
                Integer.class,
                key,
                naasId))
        .isEqualTo(1);
    ResponseEntity<String> again = post(key, naasId, "v1.0.0");
    assertThat(again.getStatusCode().value()).as(again.getBody()).isEqualTo(201);
    assertThat(readTree(again.getBody()).path("id").asText()).isEqualTo(specId);
    assertThat(
            jdbc.queryForObject(
                "select count(*) from naas_major_track where spec_key = ?", Integer.class, key))
        .isEqualTo(1);
  }

  @Test
  @DisplayName("ID-AC-166 (e): a v1.0.0 DRAFT at In Test is deleted the same way, nothing is sent")
  void aDeleteAtInTestWritesNothingForNaas() {
    String key = newKey();
    String naasId = UUID.randomUUID().toString();
    Draft draft = create(key, naasId, "v1.0.0");

    assertThat(delete(draft, draft.etag()).getStatusCode().value()).isEqualTo(204);

    assertThat(post(key, naasId, "v1.0.0").getStatusCode().value()).isEqualTo(201);
  }

  @Test
  @DisplayName("ID-AC-166 (f): deleting v1.0.0 keeps the v1.1.0 DRAFT of the track")
  void anotherDraftOfTheTrackIsKept() {
    String key = newKey();
    String naasId = UUID.randomUUID().toString();
    Draft first = create(key, naasId, "v1.0.0");
    Draft second = create(key, naasId, "v1.1.0");

    assertThat(delete(first, first.etag()).getStatusCode().value()).isEqualTo(204);

    assertThat(
            jdbc.queryForObject(
                "select count(*) from intent_specification where draft_id = ?",
                Integer.class,
                second.draftId()))
        .isEqualTo(1);
    assertThat(post(key, naasId, "v1.1.0").getStatusCode().value()).isEqualTo(422);
    assertThat(post(key, naasId, "v1.0.0").getStatusCode().value()).isEqualTo(201);
  }

  @Test
  @DisplayName("ID-AC-035: only a DRAFT is deleted; an ACTIVE row keeps its version")
  void anActiveRowIsNotDeleted() {
    String key = newKey();
    String naasId = UUID.randomUUID().toString();
    Draft draft = create(key, naasId, "v1.0.0");
    activateRows(key);

    ResponseEntity<String> response = delete(draft, draft.etag());

    assertThat(response.getStatusCode().value()).isEqualTo(409);
    assertThat(post(key, naasId, "v1.0.0").getStatusCode().value()).isEqualTo(422);
  }
}

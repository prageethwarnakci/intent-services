package com.intentplatform.intentdefinitionms.functional.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Shared base for functional tests: boots the real embedded Spring Boot application on a random
 * port (real servlet container, real filter chain, real HTTP) and exposes a configured {@link
 * TestRestTemplate} plus request-building helpers so route-specific test classes don't repeat
 * boilerplate. Each subclass gets its own {@code @SpringBootTest} context per JUnit's default
 * per-class lifecycle.
 *
 * <p>{@code @AutoConfigureTestRestTemplate} is required explicitly since Boot 4.1.1: unlike 3.5.x,
 * a {@code RANDOM_PORT}/{@code DEFINED_PORT} {@code @SpringBootTest} no longer auto-registers a
 * {@link TestRestTemplate} bean on its own (the context-customizer mechanism that used to do this
 * was removed along with {@code TestRestTemplate}'s move into its own module).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
public abstract class FunctionalTestBase {

  @LocalServerPort protected int port;

  @Autowired protected TestRestTemplate restTemplate;

  /** Reads the tracks of the database, to complete a create with a naasId and a version. */
  @Autowired protected JdbcTemplate naasFixtureJdbc;

  /** A create that names a specKey but no naasId or version is completed with the two. */
  @BeforeEach
  void installNaasCreateFixture() {
    var interceptors = restTemplate.getRestTemplate().getInterceptors();
    if (interceptors.stream().noneMatch(NaasFixtures.CreateInterceptor.class::isInstance)) {
      interceptors.add(new NaasFixtures.CreateInterceptor(naasFixtureJdbc));
    }
  }

  protected static final ObjectMapper JSON = new ObjectMapper();

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  /** Result of creating a draft: its server-assigned draftId, specId, and the create ETag. */
  public record CreatedDraft(String draftId, String specId, String etag) {}

  /** Result of activating a draft: the assigned specId, official version, and new ETag. */
  public record ActivatedSpecification(String specId, String version, String etag) {}

  /** The version stored for a draft at create; activation keeps it. */
  protected String storedVersionOf(String draftId) {
    return naasFixtureJdbc.queryForObject(
        "select version from intent_specification where draft_id = ?", String.class, draftId);
  }

  /** Creates a minimal valid draft over real HTTP and returns its identifiers. */
  protected CreatedDraft createDraft(String token, String specKey) {
    HttpEntity<String> request =
        withAuth(token, "{\"specKey\": \"" + specKey + "\", \"name\": \"Functional Test Spec\"}");
    ResponseEntity<String> response =
        restTemplate.exchange(url(SPEC_BASE), HttpMethod.POST, request, String.class);
    if (response.getStatusCode().value() != 201) {
      throw new IllegalStateException(
          "Fixture setup failed creating draft: " + response.getStatusCode());
    }
    JsonNode body = readTree(response.getBody());
    return new CreatedDraft(
        body.path("draftId").asText(), body.path("id").asText(), response.getHeaders().getETag());
  }

  /**
   * Activates an existing draft over real HTTP (PUT with the governed activation payload) and
   * returns the resulting identifiers. Uses {@code devopsToken} since activation is devops-only.
   */
  protected ActivatedSpecification activateDraft(
      String devopsToken, String draftId, String createEtag, String specKey) {
    String activationPayload =
        """
        {
          "specKey": "%s",
          "name": "Functional Test Spec",
          "lifecycleStatus": "ACTIVE",
          "specCharacteristic": [
            {"id": "context", "name": "context"}
          ],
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
    HttpEntity<String> request = withAuthAndIfMatch(devopsToken, createEtag, activationPayload);
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draftId), HttpMethod.PUT, request, String.class);
    if (response.getStatusCode().value() != 200) {
      throw new IllegalStateException(
          "Fixture setup failed activating draft: " + response.getStatusCode());
    }
    JsonNode body = readTree(response.getBody());
    return new ActivatedSpecification(
        body.path("id").asText(), body.path("version").asText(), response.getHeaders().getETag());
  }

  protected JsonNode readTree(String json) {
    try {
      return JSON.readTree(json);
    } catch (Exception e) {
      throw new IllegalStateException("Failed to parse JSON response: " + json, e);
    }
  }

  protected String url(String path) {
    return "http://localhost:" + port + path;
  }

  protected HttpEntity<Void> withAuth(String token) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    return new HttpEntity<>(headers);
  }

  protected HttpEntity<Void> withAuthAndIfMatch(String token, String ifMatch) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    if (ifMatch != null) {
      headers.set(HttpHeaders.IF_MATCH, ifMatch);
    }
    return new HttpEntity<>(headers);
  }

  protected <T> HttpEntity<T> withAuth(String token, T body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    headers.setContentType(MediaType.APPLICATION_JSON);
    return new HttpEntity<>(body, headers);
  }

  protected <T> HttpEntity<T> withAuthAndIfMatch(String token, String ifMatch, T body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    headers.setContentType(MediaType.APPLICATION_JSON);
    if (ifMatch != null) {
      headers.set(HttpHeaders.IF_MATCH, ifMatch);
    }
    return new HttpEntity<>(body, headers);
  }
}

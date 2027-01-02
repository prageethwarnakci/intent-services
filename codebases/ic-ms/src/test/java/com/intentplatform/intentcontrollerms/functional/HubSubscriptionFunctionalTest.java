package com.intentplatform.intentcontrollerms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.functional.support.FunctionalWireMockSupport;
import com.intentplatform.intentcontrollerms.persistence.CallbackUrlValidator;
import java.net.InetAddress;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Functional coverage for both hub subscription route families -- strict TMF ({@code
 * /intentManagement/v5/hub}) and domain-scoped ({@code /intentManagement/v5/intent/hub}) -- per
 * {@code specs/ic-ms-functional-test-coverage/spec.md}'s "Hub subscription routes are covered
 * positively and negatively" requirement. Like ID MS's hub routes, IC MS's hub routes require
 * {@code hubops} or {@code devops} (ic-ms specification section 26.1); the {@code 403} role-gate
 * scenarios live in {@code HubRoleGateTest}, and this class covers the authorised caller plus
 * {@code 401} for a missing/invalid token.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:ichubfunctional;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class HubSubscriptionFunctionalTest extends FunctionalWireMockSupport {

  private static final String STRICT_HUB = "/intentManagement/v5/hub";
  private static final String DOMAIN_HUB = "/intentManagement/v5/intent/hub";

  private static final String CREATE_REQUEST =
      """
      {
        "callback": "https://ime.example.com/listener/intent/events",
        "query": "eventType=IntentStatusChangeEvent",
        "@type": "EventSubscription"
      }
      """;

  @Autowired private TestRestTemplate restTemplate;
  @Autowired private ObjectMapper objectMapper;

  @MockitoBean private CallbackUrlValidator.HostnameResolver hostnameResolver;

  // CREATE_REQUEST above uses https://ime.example.com/..., which CallbackUrlValidator's
  // fail-closed DNS guard would otherwise need to resolve for real. Stub only that fixture
  // hostname to a safe public-looking address and delegate every other hostname to the platform
  // resolver, so the validation logic still runs rather than being bypassed.
  @BeforeEach
  void stubCallbackHostnameResolution() throws Exception {
    when(hostnameResolver.resolve(anyString()))
        .thenAnswer(
            invocation -> {
              String hostname = invocation.getArgument(0);
              return "ime.example.com".equals(hostname)
                  ? new InetAddress[] {InetAddress.getByName("203.0.113.10")}
                  : InetAddress.getAllByName(hostname);
            });
  }

  private HttpHeaders jsonHeaders(String token) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.setAccept(java.util.List.of(MediaType.APPLICATION_JSON));
    if (token != null) {
      headers.setBearerAuth(token);
    }
    return headers;
  }

  private ResponseEntity<String> create(String route, String token) {
    return restTemplate.exchange(
        route, HttpMethod.POST, new HttpEntity<>(CREATE_REQUEST, jsonHeaders(token)), String.class);
  }

  // --- 4.1 / 4.2 create + retrieve, any authenticated role, both families ---

  @Test
  void hubopsAndDevopsCanCreateOnBothRouteFamilies() {
    ResponseEntity<String> strict = create(STRICT_HUB, FunctionalTestJwtSupport.hubopsToken());
    assertThat(strict.getStatusCode()).isEqualTo(HttpStatus.CREATED);

    ResponseEntity<String> domain = create(DOMAIN_HUB, FunctionalTestJwtSupport.devopsToken());
    assertThat(domain.getStatusCode()).isEqualTo(HttpStatus.CREATED);
  }

  @Test
  void createIsRejectedWithNoToken() {
    ResponseEntity<String> strict = create(STRICT_HUB, null);
    assertThat(strict.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

    ResponseEntity<String> domain = create(DOMAIN_HUB, null);
    assertThat(domain.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  void createIsRejectedWithInvalidToken() {
    String badToken = FunctionalTestJwtSupport.expiredToken(java.util.List.of("busops"));
    ResponseEntity<String> response = create(STRICT_HUB, badToken);
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  void retrieveDomainSubscriptionSucceedsForHubops() throws Exception {
    ResponseEntity<String> createResponse =
        create(DOMAIN_HUB, FunctionalTestJwtSupport.hubopsToken());
    String id = objectMapper.readTree(createResponse.getBody()).path("id").asText();

    ResponseEntity<String> response =
        restTemplate.exchange(
            DOMAIN_HUB + "/" + id,
            HttpMethod.GET,
            new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.hubopsToken())),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
  }

  @Test
  void retrieveDomainSubscriptionForUnknownIdReturnsNotFound() {
    ResponseEntity<String> response =
        restTemplate.exchange(
            DOMAIN_HUB + "/sub-does-not-exist",
            HttpMethod.GET,
            new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.hubopsToken())),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  // --- 4.3 delete precondition handling, both families ---

  private String createDomainSubscriptionAndReturnId() throws Exception {
    ResponseEntity<String> response = create(DOMAIN_HUB, FunctionalTestJwtSupport.devopsToken());
    return objectMapper.readTree(response.getBody()).path("id").asText();
  }

  private String etagFor(String id, String routeFamily) {
    ResponseEntity<String> response =
        restTemplate.exchange(
            DOMAIN_HUB + "/" + id,
            HttpMethod.GET,
            new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.devopsToken())),
            String.class);
    return response.getHeaders().getFirst(HttpHeaders.ETAG);
  }

  @Test
  void deleteDomainSubscriptionWithoutIfMatchIsRejected() throws Exception {
    String id = createDomainSubscriptionAndReturnId();

    ResponseEntity<String> response =
        restTemplate.exchange(
            DOMAIN_HUB + "/" + id,
            HttpMethod.DELETE,
            new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.devopsToken())),
            String.class);

    assertThat(response.getStatusCode().value()).isEqualTo(428);
  }

  @Test
  void deleteDomainSubscriptionWithStaleIfMatchIsRejected() throws Exception {
    String id = createDomainSubscriptionAndReturnId();
    HttpHeaders headers = jsonHeaders(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, "subscription-does-not-match-v1");

    ResponseEntity<String> response =
        restTemplate.exchange(
            DOMAIN_HUB + "/" + id, HttpMethod.DELETE, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
  }

  @Test
  void deleteDomainSubscriptionWithCorrectIfMatchSucceedsThenGetReturnsNotFound() throws Exception {
    String id = createDomainSubscriptionAndReturnId();
    String etag = etagFor(id, DOMAIN_HUB);
    HttpHeaders headers = jsonHeaders(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, etag);

    ResponseEntity<String> deleteResponse =
        restTemplate.exchange(
            DOMAIN_HUB + "/" + id, HttpMethod.DELETE, new HttpEntity<>(headers), String.class);
    assertThat(deleteResponse.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

    ResponseEntity<String> getResponse =
        restTemplate.exchange(
            DOMAIN_HUB + "/" + id,
            HttpMethod.GET,
            new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.devopsToken())),
            String.class);
    assertThat(getResponse.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void deleteStrictSubscriptionWithCorrectIfMatchSucceeds() throws Exception {
    ResponseEntity<String> createResponse =
        create(STRICT_HUB, FunctionalTestJwtSupport.devopsToken());
    String id = objectMapper.readTree(createResponse.getBody()).path("id").asText();
    String etag = etagFor(id, STRICT_HUB);
    HttpHeaders headers = jsonHeaders(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, etag);

    ResponseEntity<String> response =
        restTemplate.exchange(
            STRICT_HUB + "/" + id, HttpMethod.DELETE, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
  }

  @Test
  void deleteStrictSubscriptionWithoutIfMatchIsRejected() throws Exception {
    ResponseEntity<String> createResponse =
        create(STRICT_HUB, FunctionalTestJwtSupport.devopsToken());
    String id = objectMapper.readTree(createResponse.getBody()).path("id").asText();

    ResponseEntity<String> response =
        restTemplate.exchange(
            STRICT_HUB + "/" + id,
            HttpMethod.DELETE,
            new HttpEntity<>(jsonHeaders(FunctionalTestJwtSupport.devopsToken())),
            String.class);

    assertThat(response.getStatusCode().value()).isEqualTo(428);
  }

  @Test
  void deleteStrictSubscriptionWithStaleIfMatchIsRejected() throws Exception {
    ResponseEntity<String> createResponse =
        create(STRICT_HUB, FunctionalTestJwtSupport.devopsToken());
    String id = objectMapper.readTree(createResponse.getBody()).path("id").asText();
    HttpHeaders headers = jsonHeaders(FunctionalTestJwtSupport.devopsToken());
    headers.set(HttpHeaders.IF_MATCH, "subscription-does-not-match-v1");

    ResponseEntity<String> response =
        restTemplate.exchange(
            STRICT_HUB + "/" + id, HttpMethod.DELETE, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
  }

  // --- representative invalid-token coverage across every hub route/family ---

  @Test
  void domainCreateIsRejectedWithInvalidToken() {
    String badToken = FunctionalTestJwtSupport.expiredToken(java.util.List.of("busops"));

    ResponseEntity<String> response = create(DOMAIN_HUB, badToken);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  void domainRetrieveIsRejectedWithInvalidToken() throws Exception {
    String id = createDomainSubscriptionAndReturnId();
    String badToken = FunctionalTestJwtSupport.expiredToken(java.util.List.of("busops"));

    ResponseEntity<String> response =
        restTemplate.exchange(
            DOMAIN_HUB + "/" + id,
            HttpMethod.GET,
            new HttpEntity<>(jsonHeaders(badToken)),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  void domainDeleteIsRejectedWithInvalidToken() throws Exception {
    String id = createDomainSubscriptionAndReturnId();
    String etag = etagFor(id, DOMAIN_HUB);
    HttpHeaders headers =
        jsonHeaders(FunctionalTestJwtSupport.expiredToken(java.util.List.of("busops")));
    headers.set(HttpHeaders.IF_MATCH, etag);

    ResponseEntity<String> response =
        restTemplate.exchange(
            DOMAIN_HUB + "/" + id, HttpMethod.DELETE, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  void strictDeleteIsRejectedWithInvalidToken() throws Exception {
    ResponseEntity<String> createResponse =
        create(STRICT_HUB, FunctionalTestJwtSupport.devopsToken());
    String id = objectMapper.readTree(createResponse.getBody()).path("id").asText();
    String etag = etagFor(id, STRICT_HUB);
    HttpHeaders headers =
        jsonHeaders(FunctionalTestJwtSupport.expiredToken(java.util.List.of("busops")));
    headers.set(HttpHeaders.IF_MATCH, etag);

    ResponseEntity<String> response =
        restTemplate.exchange(
            STRICT_HUB + "/" + id, HttpMethod.DELETE, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }
}

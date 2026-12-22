package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FixtureHostnameResolution;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.CallbackUrlValidator;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRepository;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.convention.TestBean;

/**
 * The hub owner rule on a {@code HEAD} request (ID MS specification 2.1 and the Specification Owner
 * rule, ID-AC-014 and ID-AC-025; OpenSpec change {@code id-ms-head-requests-role-rules}, task 4.1).
 * A {@code HEAD} on {@code /intentSpecification/hub/{id}} meets the role rule of the {@code GET}
 * ({@code hubops} or {@code devops}) and then the owner rule of the service: another {@code hubops}
 * caller gets the answer for an unknown id, the creating {@code hubops} caller and {@code devops}
 * are served with the {@code ETag} of the {@code GET}, and a caller of another role is refused. A
 * {@code HEAD} response has no body (the servlet container drops it), so the answers are compared
 * by status and headers.
 */
class HeadRequestsHubOwnerFunctionalTest extends FunctionalTestBase {

  private static final String HUB_BASE = "/intentManagement/v5/intentSpecification/hub";

  // Distinct hubops callers: the owner rule tells them apart by the token sub alone.
  private static final String OWNER = "head-owner-5b7e2d91-subject";
  private static final String OTHER_HUBOPS = "head-other-c04a8f36-subject";

  /** The headers that must not tell a {@code HEAD} apart from the {@code GET} it stands for. */
  private static final List<String> COMPARED_HEADERS =
      List.of(
          HttpHeaders.CONTENT_TYPE,
          HttpHeaders.CONTENT_LANGUAGE,
          HttpHeaders.CACHE_CONTROL,
          HttpHeaders.ETAG,
          HttpHeaders.LOCATION,
          "X-Platform-Extension");

  @TestBean(methodName = FixtureHostnameResolution.FACTORY_METHOD)
  private CallbackUrlValidator.HostnameResolver hostnameResolver;

  @Autowired private IntentSpecificationSubscriptionRepository subscriptionRepository;

  private long liveSubscriptionsAtStart;

  @BeforeEach
  void countLiveSubscriptions() {
    liveSubscriptionsAtStart = liveSubscriptions();
  }

  /**
   * The functional contexts share one in-memory database, and a subscription left live keeps
   * receiving webhook deliveries from every later context's relay, so each test leaves the live
   * count where it found it.
   */
  @AfterEach
  void noSubscriptionIsLeftLive() {
    assertThat(liveSubscriptions())
        .as("live hub subscriptions after the test, against %d before it", liveSubscriptionsAtStart)
        .isEqualTo(liveSubscriptionsAtStart);
  }

  private long liveSubscriptions() {
    return subscriptionRepository.findAll().stream()
        .filter(subscription -> subscription.getDeletedAt() == null)
        .count();
  }

  @Test
  void headByTheCreatingHubopsCallerIsServedWithTheETagOfGet() {
    String owner = hubops(OWNER);
    ResponseEntity<String> created = createSubscription(owner, "head-hub-owner-self");
    String id = subscriptionId(created);
    try {
      ResponseEntity<String> get = exchange(HttpMethod.GET, id, owner);
      ResponseEntity<String> head = exchange(HttpMethod.HEAD, id, owner);

      assertThat(get.getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(head.getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(head.getHeaders().getETag())
          .as("HEAD ETag")
          .isNotNull()
          .isEqualTo(get.getHeaders().getETag())
          .isEqualTo(created.getHeaders().getETag());
      assertThat(headersOf(head)).isEqualTo(headersOf(get));
      assertThat(head.getBody()).as("HEAD body").isNullOrEmpty();
    } finally {
      deleteSubscription(owner, id, created.getHeaders().getETag());
    }
  }

  @Test
  void headByDevopsIsServedWithTheETagOfGetForASubscriptionOfHubops() {
    String owner = hubops(OWNER);
    String devops = FunctionalTestJwtSupport.devopsToken();
    ResponseEntity<String> created = createSubscription(owner, "head-hub-owner-devops");
    String id = subscriptionId(created);
    try {
      ResponseEntity<String> get = exchange(HttpMethod.GET, id, devops);
      ResponseEntity<String> head = exchange(HttpMethod.HEAD, id, devops);

      assertThat(get.getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(head.getStatusCode()).isEqualTo(HttpStatus.OK);
      assertThat(head.getHeaders().getETag())
          .as("HEAD ETag")
          .isNotNull()
          .isEqualTo(get.getHeaders().getETag());
      assertThat(head.getBody()).as("HEAD body").isNullOrEmpty();
    } finally {
      deleteSubscription(owner, id, created.getHeaders().getETag());
    }
  }

  @Test
  void headByAnotherHubopsCallerIsAnsweredAsAnUnknownIdLikeGet() {
    String owner = hubops(OWNER);
    String other = hubops(OTHER_HUBOPS);
    ResponseEntity<String> created = createSubscription(owner, "head-hub-owner-mask");
    String id = subscriptionId(created);
    try {
      ResponseEntity<String> headForUnknown = exchange(HttpMethod.HEAD, "sub-999993", other);
      ResponseEntity<String> head = exchange(HttpMethod.HEAD, id, other);
      ResponseEntity<String> get = exchange(HttpMethod.GET, id, other);

      assertThat(headForUnknown.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
      assertThat(get.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
      assertThat(head.getStatusCode()).as("HEAD by another hubops").isEqualTo(HttpStatus.NOT_FOUND);
      assertThat(headersOf(head))
          .as("against a HEAD for an unknown id")
          .isEqualTo(headersOf(headForUnknown));
      assertThat(headersOf(head)).as("against the GET").isEqualTo(headersOf(get));
      assertThat(head.getHeaders().getETag()).as("a 404 carries no ETag").isNull();
      assertThat(head.getBody()).as("HEAD body").isNullOrEmpty();

      // The owner is still served: the 404 above is the owner rule, not a missing subscription.
      assertThat(exchange(HttpMethod.HEAD, id, owner).getStatusCode()).isEqualTo(HttpStatus.OK);
    } finally {
      deleteSubscription(owner, id, created.getHeaders().getETag());
    }
  }

  @Test
  void headByACallerWithoutHubopsOrDevopsIsRefusedLikeGet() {
    String owner = hubops(OWNER);
    ResponseEntity<String> created = createSubscription(owner, "head-hub-owner-role");
    String id = subscriptionId(created);
    try {
      for (String role : List.of("busops", "readonly")) {
        String token = FunctionalTestJwtSupport.token(List.of(role));
        ResponseEntity<String> get = exchange(HttpMethod.GET, id, token);
        ResponseEntity<String> head = exchange(HttpMethod.HEAD, id, token);

        assertThat(get.getStatusCode()).as("GET by %s", role).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(head.getStatusCode()).as("HEAD by %s", role).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(headersOf(head)).as("HEAD by %s against GET", role).isEqualTo(headersOf(get));
        assertThat(head.getBody()).as("HEAD body").isNullOrEmpty();
      }
    } finally {
      deleteSubscription(owner, id, created.getHeaders().getETag());
    }
  }

  private static String hubops(String subject) {
    return FunctionalTestJwtSupport.token(List.of("hubops"), subject);
  }

  private ResponseEntity<String> createSubscription(String token, String callbackSlug) {
    ResponseEntity<String> created =
        restTemplate.exchange(
            url(HUB_BASE),
            HttpMethod.POST,
            withAuth(
                token,
                "{\"callback\": \"https://ime.example.com/listener/%s\", \"query\": \"\"}"
                    .formatted(callbackSlug)),
            String.class);
    assertThat(created.getStatusCode())
        .as("hub create, body: %s", created.getBody())
        .isEqualTo(HttpStatus.CREATED);
    return created;
  }

  private String subscriptionId(ResponseEntity<String> created) {
    return readTree(created.getBody()).path("id").asText();
  }

  private ResponseEntity<String> exchange(HttpMethod method, String id, String token) {
    return restTemplate.exchange(url(HUB_BASE + "/" + id), method, withAuth(token), String.class);
  }

  private void deleteSubscription(String token, String id, String etag) {
    ResponseEntity<String> deleted =
        restTemplate.exchange(
            url(HUB_BASE + "/" + id),
            HttpMethod.DELETE,
            withAuthAndIfMatch(token, etag),
            String.class);
    assertThat(deleted.getStatusCode()).as("hub delete").isEqualTo(HttpStatus.NO_CONTENT);
  }

  /** The compared headers of a response, with an absent one as {@code null}. */
  private static List<String> headersOf(ResponseEntity<String> response) {
    return COMPARED_HEADERS.stream().map(name -> response.getHeaders().getFirst(name)).toList();
  }
}

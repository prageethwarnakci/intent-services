package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.intentplatform.intentdefinitionms.functional.support.FixtureHostnameResolution;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.CallbackUrlValidator;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRepository;
import com.intentplatform.intentdefinitionms.persistence.WebhookDeliveryOutboxRecord;
import com.intentplatform.intentdefinitionms.persistence.WebhookDeliveryOutboxRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.convention.TestBean;

/**
 * Functional coverage for {@code POST}/{@code GET {id}}/{@code DELETE {id}} on {@code
 * /intentManagement/v5/intentSpecification/hub}, restricted to {@code hubops} or {@code devops}.
 */
class HubSubscriptionFunctionalTest extends FunctionalTestBase {

  private static final String HUB_BASE = "/intentManagement/v5/intentSpecification/hub";

  @TestBean(methodName = FixtureHostnameResolution.FACTORY_METHOD)
  private CallbackUrlValidator.HostnameResolver hostnameResolver;

  @Autowired private IntentSpecificationSubscriptionRepository subscriptionRepository;

  @Autowired private IdMsAuditRepository auditRepository;

  @Autowired private WebhookDeliveryOutboxRepository outboxRepository;

  // Distinct hubops callers: the owner rule (ID-AC-025) tells them apart by the token sub alone.
  private static final String OWNER_A = "owner-a-4f9c1e7b-subject";
  private static final String OWNER_B = "owner-b-83d2a6c0-subject";

  private long liveSubscriptionsAtStart;

  @BeforeEach
  void countLiveSubscriptions() {
    liveSubscriptionsAtStart = liveSubscriptions();
  }

  /**
   * The functional contexts share one in-memory database, so a subscription left live here keeps
   * receiving real webhook deliveries to its callback URL from every later context's relay. Every
   * test must therefore leave the live subscription count where it found it.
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
  void hubopsCallerManagesSubscriptionSuccessfully() {
    manageSubscriptionEndToEnd(FunctionalTestJwtSupport.hubopsToken(), "functional-hub-hubops");
  }

  @Test
  void devopsCallerManagesSubscriptionSuccessfully() {
    manageSubscriptionEndToEnd(FunctionalTestJwtSupport.devopsToken(), "functional-hub-devops");
  }

  private void manageSubscriptionEndToEnd(String token, String callbackSlug) {
    HttpEntity<String> createRequest =
        withAuth(
            token,
            """
            {
              "callback": "https://ime.example.com/listener/%s",
              "query": "eventType=IntentSpecificationStatusChangeEvent"
            }
            """
                .formatted(callbackSlug));
    ResponseEntity<String> createResponse =
        restTemplate.exchange(url(HUB_BASE), HttpMethod.POST, createRequest, String.class);
    assertStatus(createResponse, HttpStatus.CREATED);
    String subscriptionId = readTree(createResponse.getBody()).path("id").asText();
    String etag = createResponse.getHeaders().getETag();

    HttpEntity<Void> retrieveRequest = withAuth(token);
    ResponseEntity<String> retrieveResponse =
        restTemplate.exchange(
            url(HUB_BASE + "/" + subscriptionId), HttpMethod.GET, retrieveRequest, String.class);
    assertStatus(retrieveResponse, HttpStatus.OK);

    HttpEntity<Void> deleteRequest = withAuthAndIfMatch(token, etag);
    ResponseEntity<String> deleteResponse =
        restTemplate.exchange(
            url(HUB_BASE + "/" + subscriptionId), HttpMethod.DELETE, deleteRequest, String.class);
    assertStatus(deleteResponse, HttpStatus.NO_CONTENT);
  }

  @Test
  void callerWithoutHubopsOrDevopsIsRejectedOnEveryHubRoute() {
    String token = FunctionalTestJwtSupport.busopsToken();

    HttpEntity<String> createRequest =
        withAuth(
            token,
            """
            {
              "callback": "https://ime.example.com/listener/functional-hub-negative",
              "query": "eventType=IntentSpecificationStatusChangeEvent"
            }
            """);
    ResponseEntity<String> createResponse =
        restTemplate.exchange(url(HUB_BASE), HttpMethod.POST, createRequest, String.class);
    assertStatus(createResponse, HttpStatus.FORBIDDEN);

    HttpEntity<Void> retrieveRequest = withAuth(token);
    ResponseEntity<String> retrieveResponse =
        restTemplate.exchange(
            url(HUB_BASE + "/does-not-matter"), HttpMethod.GET, retrieveRequest, String.class);
    assertStatus(retrieveResponse, HttpStatus.FORBIDDEN);

    HttpEntity<Void> deleteRequest = withAuthAndIfMatch(token, "\"irrelevant\"");
    ResponseEntity<String> deleteResponse =
        restTemplate.exchange(
            url(HUB_BASE + "/does-not-matter"), HttpMethod.DELETE, deleteRequest, String.class);
    assertStatus(deleteResponse, HttpStatus.FORBIDDEN);
  }

  @Test
  void deleteRejectsMissingOrStaleIfMatch() {
    String token = FunctionalTestJwtSupport.hubopsToken();
    HttpEntity<String> createRequest =
        withAuth(
            token,
            """
            {
              "callback": "https://ime.example.com/listener/functional-hub-precondition",
              "query": "eventType=IntentSpecificationStatusChangeEvent"
            }
            """);
    ResponseEntity<String> createResponse =
        restTemplate.exchange(url(HUB_BASE), HttpMethod.POST, createRequest, String.class);
    assertStatus(createResponse, HttpStatus.CREATED);
    String subscriptionId = readTree(createResponse.getBody()).path("id").asText();
    // The POST returns the stored ETag because the body carries both query and callback.
    String etag = createResponse.getHeaders().getETag();
    assertThat(etag).isEqualTo("\"subscription-" + subscriptionId + "-v1\"");
    ResponseEntity<String> cleanup = null;
    Throwable primaryFailure = null;
    Throwable cleanupFailure = null;
    try {
      HttpEntity<Void> missingIfMatch = withAuth(token);
      ResponseEntity<String> missingResponse =
          restTemplate.exchange(
              url(HUB_BASE + "/" + subscriptionId),
              HttpMethod.DELETE,
              missingIfMatch,
              String.class);
      assertStatus(missingResponse, HttpStatus.PRECONDITION_REQUIRED);

      HttpEntity<Void> staleIfMatch = withAuthAndIfMatch(token, "\"deliberately-stale\"");
      ResponseEntity<String> staleResponse =
          restTemplate.exchange(
              url(HUB_BASE + "/" + subscriptionId), HttpMethod.DELETE, staleIfMatch, String.class);
      assertStatus(staleResponse, HttpStatus.PRECONDITION_FAILED);

      HttpEntity<Void> retrieveRequest = withAuth(token);
      ResponseEntity<String> retrieveResponse =
          restTemplate.exchange(
              url(HUB_BASE + "/" + subscriptionId), HttpMethod.GET, retrieveRequest, String.class);
      assertStatus(retrieveResponse, HttpStatus.OK);
    } catch (Throwable failure) {
      primaryFailure = failure;
      throw failure;
    } finally {
      // The rejected deletes leave the subscription live; remove it with its real ETag so it never
      // outlives the test. TestRestTemplate returns 4xx/5xx responses rather than throwing, so only
      // a transport failure can throw here; it is attached to the test's own failure as suppressed
      // so it can never replace it, and is reported below when the test had no failure of its own.
      try {
        cleanup =
            restTemplate.exchange(
                url(HUB_BASE + "/" + subscriptionId),
                HttpMethod.DELETE,
                withAuthAndIfMatch(token, etag),
                String.class);
      } catch (RuntimeException failure) {
        cleanupFailure = failure;
        if (primaryFailure != null) {
          primaryFailure.addSuppressed(failure);
        }
      }
    }
    if (cleanupFailure != null) {
      throw new AssertionError("hub subscription cleanup request failed", cleanupFailure);
    }
    assertThat(cleanup.getStatusCode())
        .as("hub subscription cleanup response: %s", cleanup.getBody())
        .isEqualTo(HttpStatus.NO_CONTENT);
  }

  // Specification 12.3: the production-like default (intent.hub.allow-http-callbacks=false, which
  // the functional context runs with) accepts only https callbacks.
  @Test
  void httpCallbackIsRejectedAndHttpsCallbackWithAPublicHostIsAccepted() {
    String token = FunctionalTestJwtSupport.hubopsToken();
    long subscriptionsBefore = subscriptionRepository.count();

    ResponseEntity<String> httpResponse =
        restTemplate.exchange(
            url(HUB_BASE),
            HttpMethod.POST,
            withAuth(
                token,
                "{\"callback\": \"http://ime.example.com/listener/functional-hub-http\","
                    + " \"query\": \"\"}"),
            String.class);

    assertStatus(httpResponse, HttpStatus.BAD_REQUEST);
    assertThat(readTree(httpResponse.getBody()).path("code").asText()).isEqualTo("BAD_REQUEST");
    assertThat(subscriptionRepository.count())
        .as("the rejected http subscription is not stored")
        .isEqualTo(subscriptionsBefore);

    ResponseEntity<String> httpsResponse =
        restTemplate.exchange(
            url(HUB_BASE),
            HttpMethod.POST,
            withAuth(
                token,
                "{\"callback\": \"https://ime.example.com/listener/functional-hub-https\","
                    + " \"query\": \"\"}"),
            String.class);

    assertStatus(httpsResponse, HttpStatus.CREATED);
    deleteSubscription(token, httpsResponse);
  }

  // Design brief 27.6: subscription create and delete each leave a SUCCESS audit row.
  @Test
  void subscriptionCreateAndDeleteWriteSuccessAuditRows() {
    String token = FunctionalTestJwtSupport.hubopsToken();
    ResponseEntity<String> created =
        restTemplate.exchange(
            url(HUB_BASE),
            HttpMethod.POST,
            withAuth(
                token,
                "{\"callback\": \"https://ime.example.com/listener/functional-hub-audit\","
                    + " \"query\": \"\"}"),
            String.class);
    assertStatus(created, HttpStatus.CREATED);
    String subscriptionId = readTree(created.getBody()).path("id").asText();

    assertThat(auditRowsFor("CREATE_HUB_SUBSCRIPTION", subscriptionId))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getResult()).isEqualTo("SUCCESS");
              assertThat(row.getReasonCode()).isEqualTo("HUB_SUBSCRIPTION_CREATED");
            });
    assertThat(auditRowsFor("DELETE_HUB_SUBSCRIPTION", subscriptionId))
        .as("nothing is audited as deleted before the delete")
        .isEmpty();

    deleteSubscription(token, created);

    assertThat(auditRowsFor("DELETE_HUB_SUBSCRIPTION", subscriptionId))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getResult()).isEqualTo("SUCCESS");
              assertThat(row.getReasonCode()).isEqualTo("HUB_SUBSCRIPTION_DELETED");
            });
  }

  // Design brief 27.6: a refused delete is audited as a FAILURE and the subscription survives.
  @Test
  void refusedSubscriptionDeletesWriteFailureAuditRows() {
    String token = FunctionalTestJwtSupport.hubopsToken();
    ResponseEntity<String> created =
        restTemplate.exchange(
            url(HUB_BASE),
            HttpMethod.POST,
            withAuth(
                token,
                "{\"callback\": \"https://ime.example.com/listener/functional-hub-audit-fail\","
                    + " \"query\": \"\"}"),
            String.class);
    assertStatus(created, HttpStatus.CREATED);
    String subscriptionId = readTree(created.getBody()).path("id").asText();
    try {
      ResponseEntity<String> missing =
          restTemplate.exchange(
              url(HUB_BASE + "/" + subscriptionId),
              HttpMethod.DELETE,
              withAuth(token),
              String.class);
      assertStatus(missing, HttpStatus.PRECONDITION_REQUIRED);
      ResponseEntity<String> stale =
          restTemplate.exchange(
              url(HUB_BASE + "/" + subscriptionId),
              HttpMethod.DELETE,
              withAuthAndIfMatch(token, "\"deliberately-stale\""),
              String.class);
      assertStatus(stale, HttpStatus.PRECONDITION_FAILED);

      assertThat(auditRowsFor("DELETE_HUB_SUBSCRIPTION", subscriptionId))
          .extracting(IdMsAuditRecord::getResult, IdMsAuditRecord::getReasonCode)
          .containsExactlyInAnyOrder(
              tuple("FAILURE", "IF_MATCH_REQUIRED"), tuple("FAILURE", "ETAG_MISMATCH"));
    } finally {
      deleteSubscription(token, created);
    }
  }

  // ID-AC-025: a non-owner hubops caller must not learn that the subscription exists, so its
  // 404 is byte-identical to the 404 for an id that was never issued.
  @Test
  void nonOwnerHubopsGetsTheSame404AsAnUnknownIdOnRetrieveAndDelete() {
    String tokenA = hubops(OWNER_A);
    String tokenB = hubops(OWNER_B);
    ResponseEntity<String> created = createSubscription(tokenA, "functional-hub-owner-mask");
    String id = subscriptionId(created);
    String etag = created.getHeaders().getETag();
    try {
      ResponseEntity<String> unknownGet = get(tokenB, "sub-999991");
      ResponseEntity<String> nonOwnerGet = get(tokenB, id);
      assertStatus(unknownGet, HttpStatus.NOT_FOUND);
      assertStatus(nonOwnerGet, HttpStatus.NOT_FOUND);
      assertSameResponse(nonOwnerGet, id, unknownGet, "sub-999991");

      ResponseEntity<String> unknownDelete = delete(tokenB, "sub-999992", etag);
      ResponseEntity<String> nonOwnerDelete = delete(tokenB, id, etag);
      assertStatus(unknownDelete, HttpStatus.NOT_FOUND);
      assertStatus(nonOwnerDelete, HttpStatus.NOT_FOUND);
      assertSameResponse(nonOwnerDelete, id, unknownDelete, "sub-999992");

      assertStatus(get(tokenA, id), HttpStatus.OK);
    } finally {
      assertStatus(delete(tokenA, id, etag), HttpStatus.NO_CONTENT);
    }
  }

  @Test
  void creatorRetrievesAndDeletesItsOwnSubscription() {
    String tokenA = hubops(OWNER_A);
    ResponseEntity<String> created = createSubscription(tokenA, "functional-hub-owner-self");
    String id = subscriptionId(created);

    assertStatus(get(tokenA, id), HttpStatus.OK);
    assertStatus(delete(tokenA, id, created.getHeaders().getETag()), HttpStatus.NO_CONTENT);
    assertStatus(get(tokenA, id), HttpStatus.NOT_FOUND);
  }

  @Test
  void devopsCallerRetrievesAndDeletesASubscriptionCreatedByHubops() {
    String tokenA = hubops(OWNER_A);
    String devops = FunctionalTestJwtSupport.devopsToken();
    ResponseEntity<String> created = createSubscription(tokenA, "functional-hub-owner-devops");
    String id = subscriptionId(created);

    assertStatus(get(devops, id), HttpStatus.OK);
    assertStatus(delete(devops, id, created.getHeaders().getETag()), HttpStatus.NO_CONTENT);
  }

  // Specification Owner rule: a subscription with no stored owner is devops only.
  @Test
  void ownerlessSubscriptionIsReachableByDevopsOnly() {
    String id = "sub-ownerless-" + UUID.randomUUID();
    String etag = "\"subscription-" + id + "-v1\"";
    IntentSpecificationSubscriptionRecord ownerless =
        subscriptionRepository.save(
            new IntentSpecificationSubscriptionRecord(
                id,
                "https://ime.example.com/listener/functional-hub-ownerless",
                "eventType=IntentSpecificationStatusChangeEvent",
                "subscription-" + id + "-v1",
                "{\"id\":\"" + id + "\"}"));
    try {
      String hubops = hubops(OWNER_A);
      assertStatus(get(hubops, id), HttpStatus.NOT_FOUND);
      assertStatus(delete(hubops, id, etag), HttpStatus.NOT_FOUND);
      assertStatus(delete(hubops, id, null), HttpStatus.NOT_FOUND);

      String devops = FunctionalTestJwtSupport.devopsToken();
      assertStatus(get(devops, id), HttpStatus.OK);
      assertStatus(delete(devops, id, etag), HttpStatus.NO_CONTENT);
    } finally {
      subscriptionRepository.delete(ownerless);
    }
  }

  // ID-AC-025 order: role, then lookup and owner (404), then If-Match presence (428), then
  // staleness (412). A non-owner must never reach the precondition checks.
  @Test
  void deleteChecksTheOwnerBeforeTheIfMatchPreconditions() {
    String tokenA = hubops(OWNER_A);
    String tokenB = hubops(OWNER_B);
    ResponseEntity<String> created = createSubscription(tokenA, "functional-hub-owner-order");
    String id = subscriptionId(created);
    String etag = created.getHeaders().getETag();
    try {
      assertStatus(delete(tokenB, id, null), HttpStatus.NOT_FOUND);
      assertStatus(delete(tokenB, id, "\"deliberately-stale\""), HttpStatus.NOT_FOUND);
      assertStatus(delete(tokenB, "sub-999993", null), HttpStatus.NOT_FOUND);
      assertStatus(delete(tokenA, "sub-999994", null), HttpStatus.NOT_FOUND);

      assertStatus(delete(tokenA, id, null), HttpStatus.PRECONDITION_REQUIRED);
      assertStatus(delete(tokenA, id, "\"deliberately-stale\""), HttpStatus.PRECONDITION_FAILED);
    } finally {
      assertStatus(delete(tokenA, id, etag), HttpStatus.NO_CONTENT);
    }
  }

  // The owner is never returned in a response, a webhook or a log (specification Owner rule).
  @Test
  void ownerSubIsNeverReturnedInAResponseOrAWebhookPayload() {
    String canary = "canary-sub-5d1b7e90-do-not-leak";
    String tokenA = hubops(canary);
    String devops = FunctionalTestJwtSupport.devopsToken();
    ResponseEntity<String> created =
        restTemplate.exchange(
            url(HUB_BASE),
            HttpMethod.POST,
            withAuth(
                tokenA,
                "{\"callback\": \"https://ime.example.com/listener/functional-hub-owner-leak\","
                    + " \"query\": \"\"}"),
            String.class);
    assertStatus(created, HttpStatus.CREATED);
    String id = subscriptionId(created);
    List<WebhookDeliveryOutboxRecord> queued = List.of();
    try {
      assertThat(created.getBody()).doesNotContain(canary);
      assertThat(created.getHeaders().toString()).doesNotContain(canary);
      ResponseEntity<String> retrieved = get(tokenA, id);
      assertStatus(retrieved, HttpStatus.OK);
      assertThat(retrieved.getBody()).doesNotContain(canary);
      assertThat(retrieved.getHeaders().toString()).doesNotContain(canary);
      assertThat(get(devops, id).getBody()).doesNotContain(canary);

      String specKey = "functional-hub-owner-leak-spec";
      CreatedDraft draft = createDraft(devops, specKey);
      activateDraft(devops, draft.draftId(), draft.etag(), specKey);

      queued =
          outboxRepository.findAll().stream()
              .filter(row -> id.equals(row.getSubscriptionId()))
              .toList();
      assertThat(queued).as("webhook rows queued for the subscription").isNotEmpty();
      assertThat(queued).allSatisfy(row -> assertThat(row.getPayloadBody()).doesNotContain(canary));
    } finally {
      outboxRepository.deleteAll(queued);
      assertStatus(delete(tokenA, id, created.getHeaders().getETag()), HttpStatus.NO_CONTENT);
    }
  }

  // Specification Owner rule / SEC-18: a hub create whose token has no usable sub is refused and
  // nothing is stored (otherwise the row would be ownerless and the creator would lose access).
  @Test
  void hubCreateWithATokenThatHasNoSubIsRefusedWithAuthenticationRequired() {
    String token = FunctionalTestJwtSupport.tokenWithoutSubject(List.of("hubops"));
    long subscriptionsBefore = subscriptionRepository.count();
    ResponseEntity<String> response = null;
    try {
      response =
          restTemplate.exchange(
              url(HUB_BASE),
              HttpMethod.POST,
              withAuth(
                  token,
                  "{\"callback\": \"https://ime.example.com/listener/functional-hub-no-sub\","
                      + " \"query\": \"\"}"),
              String.class);
      assertStatus(response, HttpStatus.UNAUTHORIZED);
      assertThat(readTree(response.getBody()).path("reason").asText())
          .isEqualTo("AUTHENTICATION_REQUIRED");
      assertThat(subscriptionRepository.count())
          .as("nothing is stored for the refused create")
          .isEqualTo(subscriptionsBefore);
    } finally {
      if (response != null && response.getStatusCode() == HttpStatus.CREATED) {
        // RED: the create was accepted; remove the row so the failure stays about the owner rule.
        deleteSubscription(FunctionalTestJwtSupport.devopsToken(), response);
      }
    }
  }

  // Check order on hub create: a usable sub (401, at token validation), then role (403), then body
  // validation (400).
  @Test
  void noSubWithAnInvalidCallbackUrlIsRefusedWithAuthenticationRequired() {
    assertCreateRefusedAsUnauthenticated(
        FunctionalTestJwtSupport.tokenWithoutSubject(List.of("hubops")),
        "{\"callback\": \"http://ime.example.com/listener/functional-hub-no-sub-http\","
            + " \"query\": \"\"}");
  }

  @Test
  void noSubWithAnInvalidQueryIsRefusedWithAuthenticationRequired() {
    assertCreateRefusedAsUnauthenticated(
        FunctionalTestJwtSupport.tokenWithoutSubject(List.of("hubops")),
        "{\"callback\": \"https://ime.example.com/listener/functional-hub-no-sub-query\","
            + " \"query\": 42}");
  }

  @Test
  void blankSubWithAnInvalidBodyIsRefusedWithAuthenticationRequired() {
    assertCreateRefusedAsUnauthenticated(
        FunctionalTestJwtSupport.token(List.of("hubops"), "   "),
        "{\"callback\": \"http://ime.example.com/listener/functional-hub-blank-sub\","
            + " \"query\": \"\"}");
  }

  @Test
  void noSubAndNoHubRoleIsUnauthenticatedNotForbidden() {
    long subscriptionsBefore = subscriptionRepository.count();

    ResponseEntity<String> response =
        restTemplate.exchange(
            url(HUB_BASE),
            HttpMethod.POST,
            withAuth(
                FunctionalTestJwtSupport.tokenWithoutSubject(List.of("busops")),
                "{\"callback\": \"http://ime.example.com/listener/functional-hub-no-role\","
                    + " \"query\": \"\"}"),
            String.class);

    assertStatus(response, HttpStatus.UNAUTHORIZED);
    assertThat(readTree(response.getBody()).path("reason").asText())
        .isEqualTo("AUTHENTICATION_REQUIRED");
    assertThat(subscriptionRepository.count())
        .as("nothing is stored for the refused create")
        .isEqualTo(subscriptionsBefore);
  }

  // A sub with a visible character beside White_Space is usable and is stored exactly as received.
  @Test
  void subWithVisibleCharacterBesideWhiteSpaceIsAcceptedAndStoredUntrimmed() {
    String padded = " a ";
    String paddedToken = hubops(padded);
    ResponseEntity<String> created = createSubscription(paddedToken, "functional-hub-padded-sub");
    String id = subscriptionId(created);
    try {
      assertStatus(get(paddedToken, id), HttpStatus.OK);
      assertStatus(get(hubops("a"), id), HttpStatus.NOT_FOUND);
    } finally {
      deleteSubscription(paddedToken, created);
    }
  }

  private void assertCreateRefusedAsUnauthenticated(String token, String body) {
    long subscriptionsBefore = subscriptionRepository.count();

    ResponseEntity<String> response =
        restTemplate.exchange(url(HUB_BASE), HttpMethod.POST, withAuth(token, body), String.class);

    assertStatus(response, HttpStatus.UNAUTHORIZED);
    assertThat(readTree(response.getBody()).path("reason").asText())
        .isEqualTo("AUTHENTICATION_REQUIRED");
    assertThat(subscriptionRepository.count())
        .as("nothing is stored for the refused create")
        .isEqualTo(subscriptionsBefore);
  }

  // A soft-deleted subscription is 404 for every caller, its former owner and devops included.
  @Test
  void softDeletedSubscriptionIsNotFoundForEveryCaller() {
    String tokenA = hubops(OWNER_A);
    String tokenB = hubops(OWNER_B);
    String devops = FunctionalTestJwtSupport.devopsToken();
    ResponseEntity<String> created = createSubscription(tokenA, "functional-hub-owner-deleted");
    String id = subscriptionId(created);
    String etag = created.getHeaders().getETag();
    assertStatus(delete(tokenA, id, etag), HttpStatus.NO_CONTENT);

    for (String token : List.of(tokenA, tokenB, devops)) {
      assertStatus(get(token, id), HttpStatus.NOT_FOUND);
      assertStatus(delete(token, id, etag), HttpStatus.NOT_FOUND);
      assertStatus(delete(token, id, null), HttpStatus.NOT_FOUND);
    }
  }

  // The owner is compared exactly as received: no case folding, trimming or normalisation.
  @Test
  void ownerIsComparedExactlyAsReceived() {
    String upper = hubops("Alice-Exact-Case");
    String lower = hubops("alice-exact-case");
    ResponseEntity<String> created = createSubscription(upper, "functional-hub-owner-case");
    String id = subscriptionId(created);
    try {
      assertStatus(get(lower, id), HttpStatus.NOT_FOUND);
      assertStatus(delete(lower, id, created.getHeaders().getETag()), HttpStatus.NOT_FOUND);
      assertStatus(get(upper, id), HttpStatus.OK);
    } finally {
      assertStatus(delete(upper, id, created.getHeaders().getETag()), HttpStatus.NO_CONTENT);
    }
  }

  // The owner column is unbounded: a long but valid sub must round-trip, not fail the create.
  @Test
  void ownerWithMoreThan255CharactersIsStoredAndMatched() {
    String longSub = "long-sub-" + "x".repeat(300);
    String token = hubops(longSub);
    ResponseEntity<String> created = createSubscription(token, "functional-hub-owner-long");
    String id = subscriptionId(created);
    try {
      assertStatus(get(token, id), HttpStatus.OK);
      assertStatus(get(hubops(longSub.substring(0, 255)), id), HttpStatus.NOT_FOUND);
    } finally {
      assertStatus(delete(token, id, created.getHeaders().getETag()), HttpStatus.NO_CONTENT);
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
    assertStatus(created, HttpStatus.CREATED);
    return created;
  }

  private String subscriptionId(ResponseEntity<String> created) {
    return readTree(created.getBody()).path("id").asText();
  }

  private ResponseEntity<String> get(String token, String id) {
    return restTemplate.exchange(
        url(HUB_BASE + "/" + id), HttpMethod.GET, withAuth(token), String.class);
  }

  private ResponseEntity<String> delete(String token, String id, String ifMatch) {
    return restTemplate.exchange(
        url(HUB_BASE + "/" + id),
        HttpMethod.DELETE,
        withAuthAndIfMatch(token, ifMatch),
        String.class);
  }

  private static final String CORRELATION_ID_HEADER = "X-Correlation-Id";

  private static String comparableHeaders(ResponseEntity<String> response, String id) {
    HttpHeaders headers = new HttpHeaders();
    response.getHeaders().forEach(headers::addAll);
    headers.remove(CORRELATION_ID_HEADER);
    // Date is stamped per response, so two responses can fall in different seconds.
    headers.remove(HttpHeaders.DATE);
    return headers.toString().replace(id, "<id>");
  }

  /** Same status, headers and body once each response's own id is masked out of the message. */
  private static void assertSameResponse(
      ResponseEntity<String> actual,
      String actualId,
      ResponseEntity<String> expected,
      String expectedId) {
    assertThat(actual.getStatusCode()).isEqualTo(expected.getStatusCode());
    // X-Correlation-Id is minted per request, so it must be present on both but is not compared.
    assertThat(actual.getHeaders().getFirst(CORRELATION_ID_HEADER)).isNotBlank();
    assertThat(expected.getHeaders().getFirst(CORRELATION_ID_HEADER)).isNotBlank();
    assertThat(comparableHeaders(actual, actualId))
        .isEqualTo(comparableHeaders(expected, expectedId));
    assertThat(actual.getBody().replace(actualId, "<id>"))
        .isEqualTo(expected.getBody().replace(expectedId, "<id>"));
  }

  private static void assertStatus(ResponseEntity<String> response, HttpStatus expected) {
    assertThat(response.getStatusCode())
        .as("hub response status, body: %s", response.getBody())
        .isEqualTo(expected);
  }

  private List<IdMsAuditRecord> auditRowsFor(String operation, String resourceId) {
    return auditRepository.findAll().stream()
        .filter(row -> operation.equals(row.getOperation()))
        .filter(row -> resourceId.equals(row.getResourceId()))
        .toList();
  }

  private void deleteSubscription(String token, ResponseEntity<String> created) {
    String subscriptionId = readTree(created.getBody()).path("id").asText();
    ResponseEntity<String> deleted =
        restTemplate.exchange(
            url(HUB_BASE + "/" + subscriptionId),
            HttpMethod.DELETE,
            withAuthAndIfMatch(token, created.getHeaders().getETag()),
            String.class);
    assertStatus(deleted, HttpStatus.NO_CONTENT);
  }
}

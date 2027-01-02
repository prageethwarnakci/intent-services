package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.functional.support.HubOwnerTestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.web.servlet.MvcResult;

/**
 * D6 part 2: the creator is the token {@code sub}, stored exactly as received on the subscription
 * and never returned in a response, a webhook payload or a log (ic-ms specification section 26.1;
 * IC-AC-029).
 */
@ExtendWith(OutputCaptureExtension.class)
class HubSubscriptionOwnerTest extends HubOwnerTestSupport {

  @Autowired private IntentWebhookEventService webhookEventService;
  @Autowired private WebhookDeliveryOutboxRecordRepository outboxRepository;

  @ParameterizedTest
  @EnumSource(Family.class)
  void createStoresTheTokenSubAsTheOwnerExactly(Family family) throws Exception {
    Created created = createAs(family, FunctionalTestJwtSupport.hubopsToken("alice"));

    assertThat(storedOwner(created.id())).isEqualTo("alice");
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void aSubWithSurroundingSpacesIsStoredExactlyAsReceived(Family family) throws Exception {
    Created created = createAs(family, FunctionalTestJwtSupport.hubopsToken(" a-b "));

    assertThat(storedOwner(created.id())).isEqualTo(" a-b ");
  }

  @Test
  void aDevopsCreatorsSubIsStoredToo() throws Exception {
    Created created = createAs(Family.DOMAIN, FunctionalTestJwtSupport.devopsToken("ops-user"));

    assertThat(storedOwner(created.id())).isEqualTo("ops-user");
  }

  @Test
  void aRequestBodyCannotSetTheOwner() throws Exception {
    MvcResult result =
        mockMvc
            .perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(DOMAIN_HUB)
                    .header(
                        "Authorization", "Bearer " + FunctionalTestJwtSupport.hubopsToken("alice"))
                    .contentType("application/json")
                    .accept("application/json")
                    .content(
                        """
                        {"callback":"https://ime.example.com/listener/intent/events",
                         "query":"eventType=IntentCreateEvent",
                         "owner":"mallory","ownerIdentity":"mallory","creator":"mallory",
                         "@type":"EventSubscription"}
                        """))
            .andReturn();

    assertThat(result.getResponse().getStatus()).isEqualTo(201);
    assertThat(storedOwner(json(result).path("id").asText())).isEqualTo("alice");
  }

  // --- the owner never leaves the service ---

  @ParameterizedTest
  @EnumSource(Family.class)
  void createResponseDoesNotContainTheOwner(Family family) throws Exception {
    String sub = unique("owner-canary");
    MvcResult result = createRaw(family, FunctionalTestJwtSupport.hubopsToken(sub)).andReturn();

    assertThat(result.getResponse().getStatus()).isEqualTo(201);
    assertThat(result.getResponse().getContentAsString()).doesNotContain(sub);
    assertThat(json(result).fieldNames())
        .toIterable()
        .containsExactlyInAnyOrder("id", "callback", "query", "@type", "_links");
    assertNoOwnerHeader(result, sub);
  }

  @Test
  void retrieveResponseDoesNotContainTheOwner() throws Exception {
    String sub = unique("owner-canary");
    Created created = createAs(Family.DOMAIN, FunctionalTestJwtSupport.hubopsToken(sub));

    MvcResult result = retrieve(created.id(), FunctionalTestJwtSupport.hubopsToken(sub));

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(result.getResponse().getContentAsString()).doesNotContain(sub);
    assertThat(json(result).fieldNames())
        .toIterable()
        .containsExactlyInAnyOrder("id", "callback", "query", "@type", "_links");
    assertNoOwnerHeader(result, sub);
  }

  @Test
  void aNotFoundResponseDoesNotRevealTheOwnerOrTheCaller() throws Exception {
    String ownerSub = unique("owner-canary");
    String callerSub = unique("caller-canary");
    Created created = createAs(Family.DOMAIN, FunctionalTestJwtSupport.hubopsToken(ownerSub));

    MvcResult result = retrieve(created.id(), FunctionalTestJwtSupport.hubopsToken(callerSub));

    assertThat(result.getResponse().getStatus()).isEqualTo(404);
    assertThat(result.getResponse().getContentAsString())
        .doesNotContain(ownerSub)
        .doesNotContain(callerSub);
  }

  @Test
  void theSubIsNotWrittenToTheLogOnCreateRetrieveOrDelete(CapturedOutput output) throws Exception {
    String sub = unique("log-canary-sub");
    String other = unique("log-canary-other");
    String token = FunctionalTestJwtSupport.hubopsToken(sub);

    Created created = createAs(Family.DOMAIN, token);
    retrieve(created.id(), token);
    retrieve(created.id(), FunctionalTestJwtSupport.hubopsToken(other));
    delete(
        Family.DOMAIN, created.id(), created.etag(), FunctionalTestJwtSupport.hubopsToken(other));
    delete(Family.DOMAIN, created.id(), created.etag(), token);

    assertThat(output.getAll()).doesNotContain(sub).doesNotContain(other);
  }

  @Test
  void theSubIsNotWrittenToTheLogWhenACreateIsRefusedOrAnOwnerlessRowIsDenied(CapturedOutput output)
      throws Exception {
    String sub = unique("log-canary-denied");
    String legacy = insertLegacySubscription();

    createRaw(
        Family.DOMAIN, FunctionalTestJwtSupport.tokenForSubject(java.util.List.of("busops"), sub));
    retrieve(legacy, FunctionalTestJwtSupport.hubopsToken(sub));
    delete(Family.STRICT, legacy, legacyEtag(legacy), FunctionalTestJwtSupport.hubopsToken(sub));

    assertThat(output.getAll()).doesNotContain(sub);
  }

  @Test
  void theOwnerIsNotInTheWebhookPayloadForAMatchingSubscription() throws Exception {
    String sub = unique("webhook-canary");
    Created created = createAs(Family.DOMAIN, FunctionalTestJwtSupport.hubopsToken(sub));

    webhookEventService.recordIntentCreateEvent(
        new IntentRecord(
            unique("INT"),
            IntentLifecycleStatus.ACKNOWLEDGED,
            false,
            "Intent request accepted for semantic validation and fulfilment.",
            "ispec-hss-001",
            "{\"id\":\"INT-OWNER-1\",\"lifecycleStatus\":\"Acknowledged\"}"));

    var deliveries =
        outboxRepository.findAll().stream()
            .filter(outbox -> created.id().equals(outbox.getSubscriptionId()))
            .toList();
    assertThat(deliveries).as("the matching subscription received the event").isNotEmpty();
    deliveries.forEach(outbox -> assertThat(outbox.getPayloadBody()).doesNotContain(sub));
  }

  @Test
  void anOwnerlessSubscriptionStillReceivesWebhookNotifications() throws Exception {
    String id = insertLegacySubscription();

    webhookEventService.recordIntentCreateEvent(
        new IntentRecord(
            unique("INT"),
            IntentLifecycleStatus.ACKNOWLEDGED,
            false,
            "Intent request accepted for semantic validation and fulfilment.",
            "ispec-hss-001",
            "{\"id\":\"INT-OWNER-2\",\"lifecycleStatus\":\"Acknowledged\"}"));

    assertThat(outboxRepository.findAll())
        .anyMatch(outbox -> id.equals(outbox.getSubscriptionId()));
  }

  private static void assertNoOwnerHeader(MvcResult result, String sub) {
    for (String name : result.getResponse().getHeaderNames()) {
      assertThat(result.getResponse().getHeaders(name))
          .as("header " + name)
          .noneMatch(value -> value.contains(sub));
    }
  }
}

package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.client.ActiveSpecificationLookupResult;
import com.intentplatform.intentcontrollerms.client.IdMsSpecificationLookupClient;
import com.intentplatform.intentcontrollerms.error.InvalidStateTransitionException;
import com.intentplatform.intentcontrollerms.error.PreconditionFailedException;
import com.intentplatform.intentcontrollerms.error.PreconditionRequiredException;
import com.intentplatform.intentcontrollerms.persistence.IntentLifecycleService.LifecycleResult;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * RED tests (decision C): a repeat DELETE of an already Terminated Intent with a matching If-Match
 * is a 409 INVALID_STATE_TRANSITION / INTENT_ALREADY_TERMINATED and changes nothing; If-Match is
 * checked first, so a missing or stale If-Match keeps 428 / 412.
 */
@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icrepeattermination;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RepeatTerminationTest {

  private static final String SPEC_ID = "ispec-hss-001";
  private static final String EXPRESSION_IRI =
      "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0";

  @Autowired private IntentSubmissionService submissionService;
  @Autowired private IntentLifecycleService lifecycleService;
  @Autowired private IntentRecordRepository intentRepository;
  @Autowired private IntentVersionRecordRepository versionRepository;
  @Autowired private InternalEventOutboxRecordRepository internalOutboxRepository;
  @Autowired private WebhookDeliveryOutboxRecordRepository webhookOutboxRepository;
  @Autowired private EventSubscriptionRecordRepository subscriptionRepository;
  @Autowired private ObjectMapper objectMapper;
  @MockitoBean private IdMsSpecificationLookupClient idMsSpecificationLookupClient;

  @BeforeEach
  void stubActiveSpecification() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(new ActiveSpecificationLookupResult(SPEC_ID, "1.20", "ACTIVE", EXPRESSION_IRI));
  }

  private ObjectNode request(boolean submit) {
    ObjectNode request = objectMapper.createObjectNode();
    request.put("name", "Repeat termination Intent");
    request.put("submit", submit);
    if (!submit) {
      request.put("@type", "Intent");
      request.put("@baseType", "Entity");
      return request;
    }
    ObjectNode intentSpecification = objectMapper.createObjectNode();
    intentSpecification.put("id", SPEC_ID);
    intentSpecification.put("specKey", "hospital-surgical-slice-spec");
    request.set("intentSpecification", intentSpecification);
    ObjectNode expression = objectMapper.createObjectNode();
    expression.put("@type", "JsonLdExpression");
    expression.put("iri", EXPRESSION_IRI);
    ObjectNode expressionValue = objectMapper.createObjectNode();
    expressionValue.set("context", objectMapper.createObjectNode());
    expression.set("expressionValue", expressionValue);
    request.set("expression", expression);
    return request;
  }

  private String create(boolean submit) {
    return submissionService.createIntent(request(submit)).path("id").asText();
  }

  private String etagOf(String id) {
    return intentRepository.findById(id).orElseThrow().getEtag();
  }

  private void subscribeToDeleteEvents(String subscriptionId) {
    subscriptionRepository.save(
        new EventSubscriptionRecord(
            subscriptionId,
            "https://consumer.example.com/listener/" + subscriptionId,
            "eventType=IntentDeleteEvent",
            EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB));
  }

  private long deleteEventRows(String subscriptionId) {
    return webhookOutboxRepository.findAll().stream()
        .filter(row -> subscriptionId.equals(row.getSubscriptionId()))
        .filter(row -> "IntentDeleteEvent".equals(row.getEventType()))
        .count();
  }

  private Set<String> internalOutboxIds(String intentId) {
    return internalOutboxRepository.findAll().stream()
        .filter(row -> intentId.equals(row.getAggregateId()))
        .map(InternalEventOutboxRecord::getRecordId)
        .collect(Collectors.toSet());
  }

  private List<String> versionSnapshot(String intentId) {
    return versionRepository.findByIntentIdOrderByCreatedAtDesc(intentId).stream()
        .map(
            v ->
                v.getRecordId()
                    + "|"
                    + v.getVersion()
                    + "|"
                    + v.getVersionLifecycleStatus()
                    + "|"
                    + v.getTerminatedAt())
        .toList();
  }

  @Test
  void repeatTerminateWithMatchingIfMatchIsRejectedAsAlreadyTerminatedAndChangesNothing() {
    String id = create(true);
    String subscription = "sub-repeat-" + id;
    subscribeToDeleteEvents(subscription);
    LifecycleResult first = lifecycleService.terminateIntent(id, etagOf(id));

    IntentRecord before = intentRepository.findById(id).orElseThrow();
    String etagBefore = before.getEtag();
    String bodyBefore = before.getResourceBody();
    var terminatedAtBefore = before.getTerminatedAt();
    var statusChangeBefore = before.getStatusChangeDate();
    List<String> versionsBefore = versionSnapshot(id);
    Set<String> outboxBefore = internalOutboxIds(id);
    assertThat(first.etag()).isEqualTo(etagBefore);
    assertThat(deleteEventRows(subscription)).isEqualTo(1);

    assertThatThrownBy(() -> lifecycleService.terminateIntent(id, etagBefore))
        .isInstanceOfSatisfying(
            InvalidStateTransitionException.class,
            e -> assertThat(e.getReason()).isEqualTo("INTENT_ALREADY_TERMINATED"));

    IntentRecord after = intentRepository.findById(id).orElseThrow();
    assertThat(after.getEtag()).isEqualTo(etagBefore);
    assertThat(after.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.TERMINATED);
    assertThat(after.getResourceBody()).isEqualTo(bodyBefore);
    assertThat(after.getTerminatedAt()).isEqualTo(terminatedAtBefore);
    assertThat(after.getStatusChangeDate()).isEqualTo(statusChangeBefore);
    assertThat(versionSnapshot(id)).isEqualTo(versionsBefore);
    assertThat(internalOutboxIds(id)).isEqualTo(outboxBefore);
    assertThat(deleteEventRows(subscription)).isEqualTo(1);
  }

  @Test
  void repeatTerminateWithMissingIfMatchKeepsPreconditionRequired() {
    // CONTROL for precedence: If-Match is checked before the already-Terminated state.
    String id = create(true);
    lifecycleService.terminateIntent(id, etagOf(id));

    assertThatThrownBy(() -> lifecycleService.terminateIntent(id, null))
        .isInstanceOf(PreconditionRequiredException.class);
  }

  @Test
  void repeatTerminateWithStaleIfMatchKeepsPreconditionFailed() {
    // CONTROL for precedence: stale If-Match on a Terminated Intent is 412, not 409.
    String id = create(true);
    String staleEtag = etagOf(id);
    lifecycleService.terminateIntent(id, staleEtag);

    assertThatThrownBy(() -> lifecycleService.terminateIntent(id, staleEtag))
        .isInstanceOf(PreconditionFailedException.class);
  }

  @Test
  void controlFirstTerminateOfAcknowledgedIntentStillSucceeds() {
    String id = create(true);

    LifecycleResult result = lifecycleService.terminateIntent(id, etagOf(id));

    assertThat(result.body().path("lifecycleStatus").asText()).isEqualTo("Terminated");
  }

  @Test
  void controlFirstTerminateOfDraftIntentStillSucceeds() {
    String id = create(false);

    LifecycleResult result = lifecycleService.terminateIntent(id, etagOf(id));

    assertThat(result.body().path("lifecycleStatus").asText()).isEqualTo("Terminated");
  }
}

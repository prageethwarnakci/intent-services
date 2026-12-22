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
import com.intentplatform.intentcontrollerms.error.ResourceNotFoundException;
import com.intentplatform.intentcontrollerms.error.ValidationFailedException;
import com.intentplatform.intentcontrollerms.persistence.IntentLifecycleService.LifecycleResult;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iclifecycleservice;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentLifecycleServiceTest {

  private static final String SPEC_ID = "ispec-hss-001";
  private static final String EXPRESSION_IRI =
      "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0";

  @Autowired private IntentSubmissionService submissionService;
  @Autowired private IntentLifecycleService lifecycleService;
  @Autowired private IntentRecordRepository intentRepository;
  @Autowired private IntentVersionRecordRepository versionRepository;
  @Autowired private InternalEventOutboxRecordRepository internalEventOutboxRepository;
  @Autowired private EventSubscriptionRecordRepository subscriptionRepository;
  @Autowired private WebhookDeliveryOutboxRecordRepository webhookOutboxRepository;
  @Autowired private ObjectMapper objectMapper;
  @MockitoBean private IdMsSpecificationLookupClient idMsSpecificationLookupClient;

  private ObjectNode draftRequest() {
    ObjectNode request = objectMapper.createObjectNode();
    request.put("name", "Sydney Hospital Surgical Connection Intent");
    request.put("submit", false);
    request.put("@type", "Intent");
    request.put("@baseType", "Entity");
    return request;
  }

  private ObjectNode admissionRequest() {
    ObjectNode request = objectMapper.createObjectNode();
    request.put("name", "Sydney Hospital Surgical Connection Intent");
    request.put("submit", true);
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

  private ActiveSpecificationLookupResult activeSpecification() {
    return new ActiveSpecificationLookupResult(SPEC_ID, "1.20", "ACTIVE", EXPRESSION_IRI);
  }

  private String createDraftAndReturnId() {
    ObjectNode response = submissionService.createIntent(draftRequest());
    return response.path("id").asText();
  }

  private String createDraftAndReturnEtag(String id) {
    return intentRepository.findById(id).orElseThrow().getEtag();
  }

  @Test
  void replaceIntentWithoutSubmitUpdatesResourceAndKeepsDraftStatus() {
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);

    ObjectNode request = draftRequest();
    request.put("name", "Updated Sydney Hospital Surgical Connection Intent");

    LifecycleResult result = lifecycleService.replaceIntent(id, etag, request);

    assertThat(result.body().path("lifecycleStatus").asText()).isEqualTo("Draft");
    assertThat(result.body().path("name").asText())
        .isEqualTo("Updated Sydney Hospital Surgical Connection Intent");
    assertThat(result.body().path("statusReason").asText())
        .isEqualTo("Draft intent updated and not submitted for admission.");
    assertThat(result.etag()).isNotEqualTo(etag);
    assertThat(result.body().path("_links").path("self").path("href").asText())
        .isEqualTo("/intentManagement/v5/intent/" + id);
    assertThat(result.body().path("_links").path("partialUpdate").path("method").asText())
        .isEqualTo("PATCH");

    IntentRecord saved = intentRepository.findById(id).orElseThrow();
    assertThat(saved.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.DRAFT);
    assertThat(saved.getEtag()).isEqualTo(result.etag());
  }

  /** IC-AC-022: PUT with submit true from Draft writes exactly one IntentValidatedEvent. */
  @Test
  void replaceIntentWithSubmitTrueWritesExactlyOneIntentValidatedEvent() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification());
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);

    lifecycleService.replaceIntent(id, etag, admissionRequest());

    assertThat(validatedEventCountFor(id)).isEqualTo(1);
  }

  /** IC-AC-022: PATCH with submit true from Draft writes exactly one IntentValidatedEvent. */
  @Test
  void patchIntentWithSubmitTrueWritesExactlyOneIntentValidatedEvent() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification());
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);

    lifecycleService.patchIntent(id, etag, admissionRequest());

    assertThat(validatedEventCountFor(id)).isEqualTo(1);
  }

  /** IC-AC-022: PUT with submit true from Draft admits exactly one version row. */
  @Test
  void replaceIntentWithSubmitTrueAdmitsExactlyOneVersionRow() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification());
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);
    assertThat(versionRepository.findByIntentIdOrderByCreatedAtDesc(id)).isEmpty();

    lifecycleService.replaceIntent(id, etag, admissionRequest());

    assertThat(versionRepository.findByIntentIdOrderByCreatedAtDesc(id)).hasSize(1);
  }

  /** IC-AC-022: PATCH with submit true from Draft admits exactly one version row. */
  @Test
  void patchIntentWithSubmitTrueAdmitsExactlyOneVersionRow() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification());
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);
    assertThat(versionRepository.findByIntentIdOrderByCreatedAtDesc(id)).isEmpty();

    lifecycleService.patchIntent(id, etag, admissionRequest());

    assertThat(versionRepository.findByIntentIdOrderByCreatedAtDesc(id)).hasSize(1);
  }

  /** IC-AC-022 negative: a PUT without submit true admits no version row. */
  @Test
  void replaceIntentWithoutSubmitAdmitsNoVersionRow() {
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);

    lifecycleService.replaceIntent(id, etag, draftRequest());

    assertThat(versionRepository.findByIntentIdOrderByCreatedAtDesc(id)).isEmpty();
  }

  private long validatedEventCountFor(String intentId) {
    return internalEventOutboxRepository.findAll().stream()
        .filter(record -> intentId.equals(record.getAggregateId()))
        .filter(record -> "IntentValidatedEvent".equals(record.getEventType()))
        .count();
  }

  @Test
  void replaceIntentWithSubmitTrueAdmitsDraftAndPublishesVersion() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification());
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);

    LifecycleResult result = lifecycleService.replaceIntent(id, etag, admissionRequest());

    assertThat(result.body().path("lifecycleStatus").asText()).isEqualTo("Acknowledged");
    assertThat(result.body().path("version").asText()).isEqualTo("v1");

    IntentRecord saved = intentRepository.findById(id).orElseThrow();
    assertThat(saved.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.ACKNOWLEDGED);
    assertThat(versionRepository.findByIntentIdAndVersion(id, "v1")).isPresent();
  }

  /** IC-AC-021 negative: a PATCH without submit true admits no version row. */
  @Test
  void patchIntentWithoutSubmitAdmitsNoVersionRow() {
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);

    lifecycleService.patchIntent(
        id, etag, objectMapper.createObjectNode().put("name", "Patched name"));

    assertThat(versionRepository.findByIntentIdOrderByCreatedAtDesc(id)).isEmpty();
  }

  /** IC-AC-021 negative: a PUT without submit true writes no IntentValidatedEvent. */
  @Test
  void replaceIntentWithoutSubmitWritesNoIntentValidatedEvent() {
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);

    lifecycleService.replaceIntent(id, etag, draftRequest());

    assertThat(validatedEventCountFor(id)).isZero();
  }

  /** IC-AC-021 negative: a PATCH without submit true writes no IntentValidatedEvent. */
  @Test
  void patchIntentWithoutSubmitWritesNoIntentValidatedEvent() {
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);

    lifecycleService.patchIntent(
        id, etag, objectMapper.createObjectNode().put("name", "Patched name"));

    assertThat(validatedEventCountFor(id)).isZero();
  }

  private ActiveSpecificationLookupResult mismatchedSpecification() {
    return new ActiveSpecificationLookupResult(
        SPEC_ID, "1.20", "ACTIVE", "https://ime.example.com.au/tio/some-other-slice/v1.0");
  }

  /**
   * IC-AC-028: a PUT submit from Draft whose expression.iri does not match the specification is
   * rejected with EXPRESSION_IRI_MISMATCH and admits nothing: the Intent stays Draft with the same
   * ETag, no version row and no IntentValidatedEvent.
   */
  @Test
  void replaceDraftWithSubmitTrueAndMismatchedIriAdmitsNothing() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(mismatchedSpecification());
    String id = createDraftAndReturnId();
    IntentRecord before = intentRepository.findById(id).orElseThrow();
    String etag = before.getEtag();
    String body = before.getResourceBody();

    assertThatThrownBy(() -> lifecycleService.replaceIntent(id, etag, admissionRequest()))
        .isInstanceOf(ValidationFailedException.class)
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("EXPRESSION_IRI_MISMATCH"));

    assertDraftUnchangedAndNothingAdmitted(id, etag, body);
  }

  /** IC-AC-028: the PATCH submit-from-Draft counterpart of the PUT test above. */
  @Test
  void patchDraftWithSubmitTrueAndMismatchedIriAdmitsNothing() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(mismatchedSpecification());
    String id = createDraftAndReturnId();
    IntentRecord before = intentRepository.findById(id).orElseThrow();
    String etag = before.getEtag();
    String body = before.getResourceBody();

    assertThatThrownBy(() -> lifecycleService.patchIntent(id, etag, admissionRequest()))
        .isInstanceOf(ValidationFailedException.class)
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("EXPRESSION_IRI_MISMATCH"));

    assertDraftUnchangedAndNothingAdmitted(id, etag, body);
  }

  private void assertDraftUnchangedAndNothingAdmitted(String id, String etag, String body) {
    IntentRecord after = intentRepository.findById(id).orElseThrow();
    assertThat(after.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.DRAFT);
    assertThat(after.getEtag()).isEqualTo(etag);
    assertThat(after.getResourceBody()).isEqualTo(body);
    assertThat(versionRepository.findByIntentIdOrderByCreatedAtDesc(id)).isEmpty();
    assertThat(validatedEventCountFor(id)).isZero();
  }

  private long internalOutboxCountFor(String intentId) {
    return internalEventOutboxRepository.findAll().stream()
        .filter(record -> intentId.equals(record.getAggregateId()))
        .count();
  }

  /** IC-AC-027: DELETE of a Draft Intent writes no internal outbox event. */
  @Test
  void terminateDraftIntentWritesNoInternalOutboxEvent() {
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);
    long before = internalOutboxCountFor(id);

    lifecycleService.terminateIntent(id, etag);

    assertThat(internalOutboxCountFor(id)).isEqualTo(before);
    assertThat(intentRepository.findById(id).orElseThrow().getLifecycleStatus())
        .isEqualTo(IntentLifecycleStatus.TERMINATED);
  }

  /**
   * IC-AC-027: DELETE of an Acknowledged Intent writes no internal outbox event. The row written by
   * admission is the only one (positive control that the count is meaningful).
   */
  @Test
  void terminateAcknowledgedIntentWritesNoInternalOutboxEvent() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification());
    String id = submissionService.createIntent(admissionRequest()).path("id").asText();
    String etag = createDraftAndReturnEtag(id);
    long before = internalOutboxCountFor(id);
    assertThat(before).isEqualTo(1);

    lifecycleService.terminateIntent(id, etag);

    assertThat(internalOutboxCountFor(id)).isEqualTo(before);
    assertThat(intentRepository.findById(id).orElseThrow().getLifecycleStatus())
        .isEqualTo(IntentLifecycleStatus.TERMINATED);
  }

  /**
   * IC-AC-027: DELETE queues exactly one IntentDeleteEvent webhook row for a match-all subscriber
   * and no IntentStatusChangeEvent row.
   */
  @Test
  void terminateIntentQueuesExactlyOneIntentDeleteEventForAMatchAllSubscriber() {
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);
    String subscriptionId = "sub-ic-ac-027-" + id;
    EventSubscriptionRecord subscription =
        subscriptionRepository.save(
            new EventSubscriptionRecord(
                subscriptionId,
                "https://consumer.example.com/listener/intent/events",
                "",
                EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB));
    try {
      lifecycleService.terminateIntent(id, etag);

      List<WebhookDeliveryOutboxRecord> rows =
          webhookOutboxRepository.findAll().stream()
              .filter(record -> subscriptionId.equals(record.getSubscriptionId()))
              .toList();
      assertThat(rows).hasSize(1);
      assertThat(rows.get(0).getEventType()).isEqualTo("IntentDeleteEvent");
      assertThat(rows.get(0).getPayloadBody()).contains("\"id\":\"" + id + "\"");
      assertThat(rows).noneMatch(record -> "IntentStatusChangeEvent".equals(record.getEventType()));
    } finally {
      webhookOutboxRepository.findAll().stream()
          .filter(record -> subscriptionId.equals(record.getSubscriptionId()))
          .forEach(webhookOutboxRepository::delete);
      subscriptionRepository.delete(subscription);
    }
  }

  /** IC-AC-027 negative: a subscriber filtering on another event type gets no row from DELETE. */
  @Test
  void terminateIntentQueuesNoWebhookRowForASubscriberFilteringOnAnotherEventType() {
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);
    String subscriptionId = "sub-ic-ac-027-other-" + id;
    EventSubscriptionRecord subscription =
        subscriptionRepository.save(
            new EventSubscriptionRecord(
                subscriptionId,
                "https://consumer.example.com/listener/intent/events",
                "eventType=IntentCreateEvent",
                EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB));
    try {
      lifecycleService.terminateIntent(id, etag);

      assertThat(webhookOutboxRepository.findAll())
          .noneMatch(record -> subscriptionId.equals(record.getSubscriptionId()));
    } finally {
      subscriptionRepository.delete(subscription);
    }
  }

  @Test
  void replaceIntentRejectsMissingIfMatchWithPreconditionRequired() {
    String id = createDraftAndReturnId();

    assertThatThrownBy(() -> lifecycleService.replaceIntent(id, null, draftRequest()))
        .isInstanceOf(PreconditionRequiredException.class);
  }

  @Test
  void replaceIntentRejectsMismatchedEtagWithPreconditionFailed() {
    String id = createDraftAndReturnId();

    assertThatThrownBy(
            () -> lifecycleService.replaceIntent(id, "intent-" + id + "-v99", draftRequest()))
        .isInstanceOf(PreconditionFailedException.class);
  }

  @Test
  void replaceIntentRejectsUnknownIdWithResourceNotFound() {
    assertThatThrownBy(
            () ->
                lifecycleService.replaceIntent("INT-DOES-NOT-EXIST", "irrelevant", draftRequest()))
        .isInstanceOf(ResourceNotFoundException.class);
  }

  @Test
  void replaceIntentRejectsNonDraftIntentWithInvalidStateTransition() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification());
    ObjectNode created = submissionService.createIntent(admissionRequest());
    String id = created.path("id").asText();
    String etag = intentRepository.findById(id).orElseThrow().getEtag();

    assertThatThrownBy(() -> lifecycleService.replaceIntent(id, etag, draftRequest()))
        .isInstanceOf(InvalidStateTransitionException.class)
        .satisfies(
            ex ->
                assertThat(((InvalidStateTransitionException) ex).getReason())
                    .isEqualTo("INTENT_NOT_DRAFT"));
  }

  @Test
  void replaceIntentRejectsBodyIdThatDoesNotMatchPathId() {
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);
    ObjectNode request = draftRequest();
    request.put("id", "INT-SOME-OTHER-ID");

    assertThatThrownBy(() -> lifecycleService.replaceIntent(id, etag, request))
        .isInstanceOf(com.intentplatform.intentcontrollerms.error.ServiceException.class);
  }

  @Test
  void terminateIntentSetsTerminatedStatusAndAdvancesEtag() {
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);

    LifecycleResult result = lifecycleService.terminateIntent(id, etag);

    assertThat(result.body().path("lifecycleStatus").asText()).isEqualTo("Terminated");
    assertThat(result.body().path("statusReason").asText())
        .isEqualTo("Intent termination requested and accepted.");
    assertThat(result.etag()).isNotEqualTo(etag);

    IntentRecord saved = intentRepository.findById(id).orElseThrow();
    assertThat(saved.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.TERMINATED);
    assertThat(saved.getTerminatedAt()).isNotNull();
  }

  @Test
  void terminateIntentCascadesTerminationToTheActiveVersion() {
    String id = createDraftAndReturnId();
    IntentRecord intent = intentRepository.findById(id).orElseThrow();
    IntentVersionRecord version =
        versionRepository.save(
            new IntentVersionRecord(
                id, "v1", IntentVersionLifecycleStatus.ACTIVE, SPEC_ID, "{\"version\":\"v1\"}"));
    intent.setProjectedVersion(version.getVersion());
    intentRepository.save(intent);
    String etag = intent.getEtag();

    lifecycleService.terminateIntent(id, etag);

    IntentVersionRecord savedVersion =
        versionRepository.findByIntentIdAndVersion(id, "v1").orElseThrow();
    assertThat(savedVersion.getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.TERMINATED);
    assertThat(savedVersion.getTerminatedAt()).isNotNull();
  }

  @Test
  void concurrentTerminateRequestsWithTheSameIfMatchOnlyOneSucceeds() throws Exception {
    // CR-012: under tight scheduling, both requests read the record before either commits, so
    // both pass the in-memory etag check identically -- the etag comparison alone can't prevent a
    // lost update, and the JPA @Version column makes the eventual UPDATE itself conditional on the
    // row being unchanged since it was read, surfacing as ObjectOptimisticLockingFailureException.
    // Under looser scheduling (reproducible under full-suite load) a loser can instead not even
    // reach that point: it reads the record only after the winner has already committed, sees the
    // already-advanced etag, and fails the ordinary business-level PreconditionFailedException
    // check instead. Both are legitimate rejections of the same underlying race -- the invariant
    // that actually matters is exactly one success and the final state being terminated exactly
    // once, not which specific one of two correct code paths a given loser happened to take.
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);
    int concurrency = 8;
    ExecutorService executor = Executors.newFixedThreadPool(concurrency);
    CountDownLatch ready = new CountDownLatch(concurrency);
    CountDownLatch start = new CountDownLatch(1);
    List<Throwable> failures = new ArrayList<>();
    int successes = 0;

    try {
      List<Future<?>> futures =
          IntStream.range(0, concurrency)
              .<Future<?>>mapToObj(
                  ignored ->
                      executor.submit(
                          () -> {
                            ready.countDown();
                            start.await();
                            lifecycleService.terminateIntent(id, etag);
                            return null;
                          }))
              .toList();
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        try {
          future.get(10, TimeUnit.SECONDS);
          successes++;
        } catch (ExecutionException executionException) {
          failures.add(executionException.getCause());
        }
      }
    } finally {
      executor.shutdown();
    }

    assertThat(successes).isEqualTo(1);
    assertThat(failures).hasSize(concurrency - 1);
    assertThat(failures)
        .allSatisfy(
            failure ->
                assertThat(failure)
                    .isInstanceOfAny(
                        org.springframework.orm.ObjectOptimisticLockingFailureException.class,
                        PreconditionFailedException.class));
    assertThat(intentRepository.findById(id).orElseThrow().getLifecycleStatus())
        .isEqualTo(IntentLifecycleStatus.TERMINATED);
  }

  @Test
  void terminateIntentRejectsMissingIfMatchWithPreconditionRequired() {
    String id = createDraftAndReturnId();

    assertThatThrownBy(() -> lifecycleService.terminateIntent(id, null))
        .isInstanceOf(PreconditionRequiredException.class);
  }

  @Test
  void terminateIntentRejectsMismatchedEtagWithPreconditionFailed() {
    String id = createDraftAndReturnId();

    assertThatThrownBy(() -> lifecycleService.terminateIntent(id, "intent-" + id + "-v99"))
        .isInstanceOf(PreconditionFailedException.class);
  }

  @Test
  void terminateIntentRejectsUnknownIdWithResourceNotFound() {
    assertThatThrownBy(() -> lifecycleService.terminateIntent("INT-DOES-NOT-EXIST", "irrelevant"))
        .isInstanceOf(ResourceNotFoundException.class);
  }

  @Test
  void patchIntentMergesSuppliedFieldsAndPreservesTheRest() {
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);
    ObjectNode patch = objectMapper.createObjectNode();
    patch.put("name", "Patched Sydney Hospital Surgical Connection Intent");

    LifecycleResult result = lifecycleService.patchIntent(id, etag, patch);

    assertThat(result.body().path("lifecycleStatus").asText()).isEqualTo("Draft");
    assertThat(result.body().path("name").asText())
        .isEqualTo("Patched Sydney Hospital Surgical Connection Intent");
    assertThat(result.body().path("statusReason").asText())
        .isEqualTo("Draft intent patched and not submitted for admission.");
    assertThat(result.body().path("_links").path("self").path("href").asText())
        .isEqualTo("/intentManagement/v5/intent/" + id);
    assertThat(result.etag()).isNotEqualTo(etag);
  }

  @Test
  void patchIntentWithNullValueRemovesTheField() {
    String id = createDraftAndReturnId();
    ObjectNode withDescription = draftRequest();
    withDescription.put("description", "Original description");
    LifecycleResult afterAdd =
        lifecycleService.replaceIntent(id, createDraftAndReturnEtag(id), withDescription);
    assertThat(afterAdd.body().path("description").asText()).isEqualTo("Original description");

    ObjectNode patch = objectMapper.createObjectNode();
    patch.set("description", null);

    LifecycleResult result = lifecycleService.patchIntent(id, afterAdd.etag(), patch);

    assertThat(result.body().has("description")).isFalse();
  }

  @Test
  void patchIntentWithSubmitTrueAdmitsDraftUsingMergedFields() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification());
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);
    ObjectNode patch = admissionRequest();

    LifecycleResult result = lifecycleService.patchIntent(id, etag, patch);

    assertThat(result.body().path("lifecycleStatus").asText()).isEqualTo("Acknowledged");
    assertThat(result.body().path("version").asText()).isEqualTo("v1");
    IntentRecord saved = intentRepository.findById(id).orElseThrow();
    assertThat(saved.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.ACKNOWLEDGED);
    assertThat(versionRepository.findByIntentIdAndVersion(id, "v1")).isPresent();
  }

  @Test
  void patchIntentRejectsMissingIfMatchWithPreconditionRequired() {
    String id = createDraftAndReturnId();

    assertThatThrownBy(
            () -> lifecycleService.patchIntent(id, null, objectMapper.createObjectNode()))
        .isInstanceOf(PreconditionRequiredException.class);
  }

  @Test
  void patchIntentRejectsMismatchedEtagWithPreconditionFailed() {
    String id = createDraftAndReturnId();

    assertThatThrownBy(
            () ->
                lifecycleService.patchIntent(
                    id, "intent-" + id + "-v99", objectMapper.createObjectNode()))
        .isInstanceOf(PreconditionFailedException.class);
  }

  @Test
  void patchIntentRejectsUnknownIdWithResourceNotFound() {
    assertThatThrownBy(
            () ->
                lifecycleService.patchIntent(
                    "INT-DOES-NOT-EXIST", "irrelevant", objectMapper.createObjectNode()))
        .isInstanceOf(ResourceNotFoundException.class);
  }

  @Test
  void patchIntentRejectsNonDraftIntentWithInvalidStateTransition() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification());
    ObjectNode created = submissionService.createIntent(admissionRequest());
    String id = created.path("id").asText();
    String etag = intentRepository.findById(id).orElseThrow().getEtag();
    ObjectNode patch = objectMapper.createObjectNode().put("name", "New name");

    assertThatThrownBy(() -> lifecycleService.patchIntent(id, etag, patch))
        .isInstanceOf(InvalidStateTransitionException.class)
        .satisfies(
            ex ->
                assertThat(((InvalidStateTransitionException) ex).getReason())
                    .isEqualTo("INTENT_NOT_DRAFT"));
  }

  @Test
  void patchIntentRejectsForbiddenIdField() {
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);
    ObjectNode patch = objectMapper.createObjectNode().put("id", "INT-SOME-OTHER-ID");

    assertThatThrownBy(() -> lifecycleService.patchIntent(id, etag, patch))
        .isInstanceOf(com.intentplatform.intentcontrollerms.error.ServiceException.class);
  }

  @Test
  void patchIntentRejectsForbiddenLifecycleStatusField() {
    String id = createDraftAndReturnId();
    String etag = createDraftAndReturnEtag(id);
    ObjectNode patch = objectMapper.createObjectNode().put("lifecycleStatus", "Active");

    assertThatThrownBy(() -> lifecycleService.patchIntent(id, etag, patch))
        .isInstanceOf(com.intentplatform.intentcontrollerms.error.ServiceException.class);
  }
}

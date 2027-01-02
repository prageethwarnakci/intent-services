package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.client.ActiveSpecificationLookupResult;
import com.intentplatform.intentcontrollerms.client.IdMsSpecificationLookupClient;
import com.intentplatform.intentcontrollerms.client.IdMsSpecificationLookupUnavailableException;
import com.intentplatform.intentcontrollerms.client.IdMsSpecificationNotFoundException;
import com.intentplatform.intentcontrollerms.error.ServiceException;
import com.intentplatform.intentcontrollerms.error.ValidationFailedException;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icsubmissionservice;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentSubmissionServiceTest {

  private static final String SPEC_ID = "ispec-hss-001";
  private static final String EXPRESSION_IRI =
      "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0";

  @Autowired private IntentSubmissionService service;
  @Autowired private IntentRecordRepository intentRepository;
  @Autowired private IntentVersionRecordRepository versionRepository;
  @Autowired private InternalEventOutboxRecordRepository internalEventOutboxRepository;
  @Autowired private ObjectMapper objectMapper;
  @MockitoBean private IdMsSpecificationLookupClient idMsSpecificationLookupClient;

  private ObjectNode draftRequest() {
    ObjectNode request = objectMapper.createObjectNode();
    request.put("name", "Sydney Hospital Surgical Connection Intent");
    request.put(
        "humanExpression", "I need a surgical connection in Sydney Hospital with latency <= 10ms.");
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

  private ActiveSpecificationLookupResult activeSpecification(String iri) {
    return new ActiveSpecificationLookupResult(SPEC_ID, "1.20", "ACTIVE", iri);
  }

  /**
   * CR-002 / D5: an ACTIVE lookup result without a usable version must not admit the Intent or
   * publish IntentValidatedEvent; IC MS fails closed through the lookup-unavailable path (mapped to
   * 503 SERVICE_UNAVAILABLE / INTENT_SPECIFICATION_LOOKUP_UNAVAILABLE by GlobalExceptionHandler).
   */
  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"", "   "})
  void createIntentWithActiveSpecificationLackingAVersionFailsClosedAndPersistsNothing(
      String version) {
    long intents = intentRepository.count();
    long versions = versionRepository.count();
    long outbox = internalEventOutboxRepository.count();
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(
            new ActiveSpecificationLookupResult(SPEC_ID, version, "ACTIVE", EXPRESSION_IRI));

    assertThatThrownBy(() -> service.createIntent(admissionRequest()))
        .isInstanceOf(IdMsSpecificationLookupUnavailableException.class);

    assertThat(intentRepository.count()).isEqualTo(intents);
    assertThat(versionRepository.count()).isEqualTo(versions);
    assertThat(internalEventOutboxRepository.count()).isEqualTo(outbox);
  }

  private static Arguments invalidCase(
      String name,
      Consumer<ObjectNode> mutation,
      String specStatus,
      String specIri,
      String expectedReason) {
    return Arguments.of(name, mutation, specStatus, specIri, expectedReason);
  }

  static Stream<Arguments> invalidSubmittedCreates() {
    Consumer<ObjectNode> unchanged = request -> {};
    return Stream.of(
        invalidCase(
            "missing intentSpecification.id",
            request -> ((ObjectNode) request.path("intentSpecification")).remove("id"),
            "ACTIVE",
            EXPRESSION_IRI,
            "INTENT_SPECIFICATION_ID_REQUIRED"),
        invalidCase(
            "missing expression",
            request -> request.remove("expression"),
            "ACTIVE",
            EXPRESSION_IRI,
            "EXPRESSION_IRI_REQUIRED"),
        invalidCase(
            "missing expressionValue.context",
            request ->
                ((ObjectNode) request.path("expression").path("expressionValue")).remove("context"),
            "ACTIVE",
            EXPRESSION_IRI,
            "EXPRESSION_CONTEXT_REQUIRED"),
        invalidCase(
            "specification not ACTIVE",
            unchanged,
            "RETIRED",
            EXPRESSION_IRI,
            "INTENT_SPECIFICATION_NOT_ACTIVE"),
        invalidCase(
            "expression IRI mismatch",
            unchanged,
            "ACTIVE",
            "https://ime.example.com.au/tio/some-other-slice/v1.0",
            "EXPRESSION_IRI_MISMATCH"));
  }

  /**
   * IC-AC-004: a request rejected by admission validation admits no Intent, no runtime version and
   * publishes no IntentValidatedEvent. Positive: the rejection carries the expected reason.
   * Negative: nothing was persisted.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidSubmittedCreates")
  void invalidSubmittedCreateAdmitsNoIntentNoVersionAndNoEvent(
      String caseName,
      Consumer<ObjectNode> mutation,
      String specStatus,
      String specIri,
      String expectedReason) {
    long intents = intentRepository.count();
    long versions = versionRepository.count();
    long outbox = internalEventOutboxRepository.count();
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(new ActiveSpecificationLookupResult(SPEC_ID, "1.20", specStatus, specIri));
    ObjectNode request = admissionRequest();
    mutation.accept(request);

    assertThatThrownBy(() -> service.createIntent(request))
        .isInstanceOf(ValidationFailedException.class)
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason()).isEqualTo(expectedReason));

    assertThat(intentRepository.count()).isEqualTo(intents);
    assertThat(versionRepository.count()).isEqualTo(versions);
    assertThat(internalEventOutboxRepository.count()).isEqualTo(outbox);
  }

  /**
   * IC-AC-028: a submitted create whose expression.iri does not match the resolved specification
   * admits nothing: no Intent, no version, no outbox row.
   */
  @Test
  void mismatchedExpressionIriAdmitsNothing() {
    long intents = intentRepository.count();
    long versions = versionRepository.count();
    long outbox = internalEventOutboxRepository.count();
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification("https://ime.example.com.au/tio/some-other-slice/v1.0"));

    assertThatThrownBy(() -> service.createIntent(admissionRequest()))
        .isInstanceOf(ValidationFailedException.class)
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("EXPRESSION_IRI_MISMATCH"));

    assertThat(intentRepository.count()).isEqualTo(intents);
    assertThat(versionRepository.count()).isEqualTo(versions);
    assertThat(internalEventOutboxRepository.count()).isEqualTo(outbox);
  }

  @Test
  void createIntentAsDraftDoesNotRequireIntentSpecificationOrExpression() {
    ObjectNode response = service.createIntent(draftRequest());

    assertThat(response.path("lifecycleStatus").asText()).isEqualTo("Draft");
    assertThat(response.path("submit").asBoolean()).isFalse();
    assertThat(response.path("statusReason").asText())
        .isEqualTo("Intent saved as draft and not submitted for admission.");
    assertThat(response.has("_links")).isFalse();

    String id = response.path("id").asText();
    IntentRecord saved = intentRepository.findById(id).orElseThrow();
    assertThat(saved.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.DRAFT);
    assertThat(versionRepository.findByIntentIdOrderByCreatedAtDesc(id)).isEmpty();
    verifyNoInteractions(idMsSpecificationLookupClient);
  }

  @Test
  void createIntentWithSubmitTrueRequiresIntentSpecificationId() {
    ObjectNode request = admissionRequest();
    ((ObjectNode) request.path("intentSpecification")).remove("id");

    assertThatThrownBy(() -> service.createIntent(request))
        .isInstanceOf(ValidationFailedException.class)
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("INTENT_SPECIFICATION_ID_REQUIRED"));
    verifyNoInteractions(idMsSpecificationLookupClient);
  }

  @Test
  void createIntentWithSubmitTrueRequiresExpressionIri() {
    ObjectNode request = admissionRequest();
    request.remove("expression");

    assertThatThrownBy(() -> service.createIntent(request))
        .isInstanceOf(ValidationFailedException.class)
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("EXPRESSION_IRI_REQUIRED"));
    verifyNoInteractions(idMsSpecificationLookupClient);
  }

  @Test
  void createIntentWithSubmitTrueAndValidFieldsPersistsAcknowledgedIntentAndVersion() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification(EXPRESSION_IRI));

    ObjectNode response = service.createIntent(admissionRequest());

    assertThat(response.path("lifecycleStatus").asText()).isEqualTo("Acknowledged");
    assertThat(response.path("version").asText()).isEqualTo("v1");
    assertThat(response.path("statusReason").asText())
        .isEqualTo("Intent request accepted for semantic validation and fulfilment.");
    assertThat(response.path("_links").path("self").path("href").asText())
        .isEqualTo("/intentManagement/v5/intent/" + response.path("id").asText());
    assertThat(response.path("_links").path("intentReport").path("href").asText())
        .isEqualTo("/intentManagement/v5/intent/" + response.path("id").asText() + "/intentReport");
    assertThat(response.path("_links").path("partialUpdate").path("method").asText())
        .isEqualTo("PATCH");

    String id = response.path("id").asText();
    IntentRecord savedIntent = intentRepository.findById(id).orElseThrow();
    assertThat(savedIntent.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.ACKNOWLEDGED);
    assertThat(savedIntent.getIntentSpecificationId()).isEqualTo(SPEC_ID);

    IntentVersionRecord savedVersion =
        versionRepository.findByIntentIdAndVersion(id, "v1").orElseThrow();
    assertThat(savedVersion.getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.ACKNOWLEDGED);

    InternalEventOutboxRecord outboxRecord =
        internalEventOutboxRepository.findAll().stream()
            .filter(record -> id.equals(record.getAggregateId()))
            .findFirst()
            .orElseThrow();
    assertThat(outboxRecord.getEventType()).isEqualTo("IntentValidatedEvent");
    assertThat(outboxRecord.getPublishStatus()).isEqualTo(InternalEventOutboxStatus.PENDING);
    assertThat(outboxRecord.getPayloadBody())
        .contains(id)
        .contains(SPEC_ID)
        .contains(EXPRESSION_IRI);
  }

  /**
   * IC-AC-006 / ADR-003: two identical POST /intent requests create two separate runtime intents;
   * admission is not deduplicated.
   */
  @Test
  void twoIdenticalSubmittedCreatesProduceTwoSeparateIntentsWithoutDeduplication() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification(EXPRESSION_IRI));

    ObjectNode first = service.createIntent(admissionRequest());
    ObjectNode second = service.createIntent(admissionRequest());

    String firstId = first.path("id").asText();
    String secondId = second.path("id").asText();
    assertThat(firstId).isNotBlank();
    assertThat(secondId).isNotBlank().isNotEqualTo(firstId);
    assertThat(second.path("lifecycleStatus").asText()).isEqualTo("Acknowledged");
    assertThat(intentRepository.findById(firstId)).isPresent();
    assertThat(intentRepository.findById(secondId)).isPresent();
    assertThat(versionRepository.findByIntentIdOrderByCreatedAtDesc(firstId)).hasSize(1);
    assertThat(versionRepository.findByIntentIdOrderByCreatedAtDesc(secondId)).hasSize(1);
    assertThat(validatedEventCountFor(firstId)).isEqualTo(1);
    assertThat(validatedEventCountFor(secondId)).isEqualTo(1);
  }

  /**
   * IC-AC-006 negative: identical Draft creates are likewise not deduplicated, and admit no version
   * or IntentValidatedEvent since nothing was submitted.
   */
  @Test
  void twoIdenticalDraftCreatesProduceTwoSeparateDraftsWithNoVersionsOrEvents() {
    ObjectNode first = service.createIntent(draftRequest());
    ObjectNode second = service.createIntent(draftRequest());

    String firstId = first.path("id").asText();
    String secondId = second.path("id").asText();
    assertThat(secondId).isNotBlank().isNotEqualTo(firstId);
    assertThat(intentRepository.findById(firstId)).isPresent();
    assertThat(intentRepository.findById(secondId)).isPresent();
    assertThat(versionRepository.findByIntentIdOrderByCreatedAtDesc(firstId)).isEmpty();
    assertThat(versionRepository.findByIntentIdOrderByCreatedAtDesc(secondId)).isEmpty();
    assertThat(validatedEventCountFor(firstId)).isZero();
    assertThat(validatedEventCountFor(secondId)).isZero();
  }

  private long validatedEventCountFor(String intentId) {
    return internalEventOutboxRepository.findAll().stream()
        .filter(record -> intentId.equals(record.getAggregateId()))
        .filter(record -> "IntentValidatedEvent".equals(record.getEventType()))
        .count();
  }

  /**
   * D5 / Intent Event Specification 6.5: the IntentValidatedEvent body carries the ACTIVE ID MS
   * specification version looked up by IC MS, never a client-sent value.
   */
  @Test
  void intentValidatedEventBodyCarriesTheLookedUpSpecificationVersion() throws Exception {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification(EXPRESSION_IRI));
    ObjectNode request = admissionRequest();
    ((ObjectNode) request.path("intentSpecification")).put("version", "9.99");

    String id = service.createIntent(request).path("id").asText();

    JsonNode envelope = outboxEnvelopeFor(id);
    assertThat(envelope.fieldNames()).toIterable().containsExactly("body");
    JsonNode body = envelope.path("body");
    assertThat(body.path("intentSpecification").path("version").asText()).isEqualTo("1.20");
    assertThat(body.path("references").path("intentSpecification").path("version").asText())
        .isEqualTo("1.20");
  }

  /** D5: a request that carries no specification version still yields the looked-up version. */
  @Test
  void intentValidatedEventBodyCarriesTheLookedUpVersionWhenClientSendsNone() throws Exception {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification(EXPRESSION_IRI));

    String id = service.createIntent(admissionRequest()).path("id").asText();

    JsonNode body = outboxEnvelopeFor(id).path("body");
    assertThat(body.path("intentSpecification").path("version").asText()).isEqualTo("1.20");
    assertThat(body.path("references").path("intentSpecification").path("version").asText())
        .isEqualTo("1.20");
  }

  /** D5 / Intent Event Specification 6.5: canonical key structure, no envelope fields or window. */
  @Test
  void intentValidatedEventBodyMatchesTheCanonicalStructure() throws Exception {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification(EXPRESSION_IRI));

    String id = service.createIntent(admissionRequest()).path("id").asText();

    JsonNode body = outboxEnvelopeFor(id).path("body");
    assertThat(body.fieldNames())
        .toIterable()
        .containsExactlyInAnyOrder(
            "intentId",
            "intentVersion",
            "lifecycleStatus",
            "statusReason",
            "intentSpecification",
            "expression",
            "references");
    assertThat(body.path("intentSpecification").fieldNames())
        .toIterable()
        .containsExactlyInAnyOrder("id", "specKey", "version");
    assertThat(body.path("expression").fieldNames())
        .toIterable()
        .containsExactlyInAnyOrder("iri", "context");
    assertThat(body.path("references").fieldNames())
        .toIterable()
        .containsExactlyInAnyOrder("correlationId", "intent", "intentSpecification");
    assertThat(body.path("references").path("intentSpecification").fieldNames())
        .toIterable()
        .containsExactlyInAnyOrder("id", "specKey", "version", "href");
    assertThat(body.path("references").path("intentSpecification").path("href").asText())
        .isEqualTo("/intentManagement/v5/intentSpecification/" + SPEC_ID + "?version=1.20");
    assertThat(body.has("eventId")).isFalse();
    assertThat(body.has("eventType")).isFalse();
    assertThat(body.has("source")).isFalse();
    assertThat(body.has("eventTime")).isFalse();
    assertThat(body.has("timeWindow")).isFalse();
  }

  private JsonNode outboxEnvelopeFor(String intentId) throws Exception {
    InternalEventOutboxRecord outboxRecord =
        internalEventOutboxRepository.findAll().stream()
            .filter(record -> intentId.equals(record.getAggregateId()))
            .findFirst()
            .orElseThrow();
    return objectMapper.readTree(outboxRecord.getPayloadBody());
  }

  @Test
  void createIntentRejectsWhenSpecificationIsNotActive() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(
            new ActiveSpecificationLookupResult(SPEC_ID, "1.20", "RETIRED", EXPRESSION_IRI));

    assertThatThrownBy(() -> service.createIntent(admissionRequest()))
        .isInstanceOf(ValidationFailedException.class)
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("INTENT_SPECIFICATION_NOT_ACTIVE"));
  }

  @Test
  void createIntentRejectsWhenSpecificationIsNotFound() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenThrow(new IdMsSpecificationNotFoundException("not found"));

    assertThatThrownBy(() -> service.createIntent(admissionRequest()))
        .isInstanceOf(ValidationFailedException.class)
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("INTENT_SPECIFICATION_NOT_ACTIVE"));
  }

  @Test
  void createIntentRejectsMismatchedExpressionIri() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification("https://ime.example.com.au/tio/some-other-slice/v1.0"));

    assertThatThrownBy(() -> service.createIntent(admissionRequest()))
        .isInstanceOf(ValidationFailedException.class)
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("EXPRESSION_IRI_MISMATCH"));
  }

  @Test
  void createIntentRejectsWhenResolvedSpecificationHasNoExpressionIri() {
    // Task 9 (IC MS PR #31 review finding 9): a null specification expressionSpecification.iri
    // must not silently bypass the consistency check for a caller-supplied expression.iri.
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification(null));

    assertThatThrownBy(() -> service.createIntent(admissionRequest()))
        .isInstanceOf(ValidationFailedException.class)
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("EXPRESSION_IRI_MISMATCH"));
  }

  @Test
  void createIntentPropagatesLookupUnavailableWithoutWrapping() {
    IdMsSpecificationLookupUnavailableException unavailable =
        new IdMsSpecificationLookupUnavailableException(
            "unavailable", new RuntimeException("boom"));
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID)).thenThrow(unavailable);

    assertThatThrownBy(() -> service.createIntent(admissionRequest())).isSameAs(unavailable);
  }

  @Test
  void createIntentTreatsOmittedSubmitAsSubmitTrue() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(activeSpecification(EXPRESSION_IRI));
    ObjectNode request = admissionRequest();
    request.remove("submit");

    ObjectNode response = service.createIntent(request);

    assertThat(response.path("submit").asBoolean()).isTrue();
    assertThat(response.path("lifecycleStatus").asText()).isEqualTo("Acknowledged");
  }

  @Test
  void createIntentDefaultsIsBundleToFalseWhenOmitted() {
    ObjectNode response = service.createIntent(draftRequest());

    assertThat(response.path("isBundle").asBoolean()).isFalse();
  }

  @Test
  void createIntentPreservesSuppliedIsBundleTrue() {
    ObjectNode request = draftRequest();
    request.put("isBundle", true);

    ObjectNode response = service.createIntent(request);

    assertThat(response.path("isBundle").asBoolean()).isTrue();
  }

  @Test
  void createIntentRejectsServerManagedLifecycleStatusSuppliedByCaller() {
    ObjectNode request = draftRequest();
    request.put("lifecycleStatus", "Active");

    assertThatThrownBy(() -> service.createIntent(request)).isInstanceOf(ServiceException.class);
  }
}

package com.intentplatform.intentcontrollerms.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.error.ServiceException;
import com.intentplatform.intentcontrollerms.web.CorrelationIdFilter;
import java.time.Instant;
import java.util.Iterator;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Builds TMF-aligned external Intent event notifications and enqueues matching hub subscriber
 * deliveries in the local webhook delivery outbox, per ic-ms/ic_ms_specification.md sections 12 and
 * 17-20. This is the external webhook delivery path, separate from the internal Kafka publication
 * handled by {@link IntentEventPublisher}.
 */
@Service
@Transactional
public class IntentWebhookEventService {

  private static final String ROUTE_PREFIX = "/intentManagement/v5/intent";
  private static final String REPORTING_SYSTEM_ID = "intent-controller-ms";
  private static final String REPORTING_SYSTEM_NAME = "Intent Controller MS";

  private static final Set<String> MANAGED_FIELDS =
      Set.of(
          "id",
          "href",
          "version",
          "lifecycleStatus",
          "statusReason",
          "statusChangeDate",
          "submit",
          "_links",
          "@type",
          "@baseType");

  private final EventSubscriptionRecordRepository subscriptionRepository;
  private final WebhookDeliveryOutboxRecordRepository outboxRepository;
  private final ObjectMapper objectMapper;

  public IntentWebhookEventService(
      EventSubscriptionRecordRepository subscriptionRepository,
      WebhookDeliveryOutboxRecordRepository outboxRepository,
      ObjectMapper objectMapper) {
    this.subscriptionRepository = subscriptionRepository;
    this.outboxRepository = outboxRepository;
    this.objectMapper = objectMapper;
  }

  public void recordIntentCreateEvent(IntentRecord intent) {
    enqueueMatchingOutbox("IntentCreateEvent", "Intent created.", "Intent created.", intent, null);
  }

  public void recordIntentAttributeValueChangeEvent(
      IntentRecord intent, ObjectNode previousBody, ObjectNode currentBody) {
    ObjectNode enrichments = objectMapper.createObjectNode();
    enrichments.set("changedAttributes", buildChangedAttributes(previousBody, currentBody));
    enqueueMatchingOutbox(
        "IntentAttributeValueChangeEvent",
        "Intent projected attributes changed.",
        "Intent attributes changed.",
        intent,
        enrichments);
  }

  public void recordIntentStatusChangeEvent(IntentRecord intent) {
    enqueueMatchingOutbox(
        "IntentStatusChangeEvent",
        "Intent lifecycle status changed.",
        "Intent status changed.",
        intent,
        null);
  }

  public void recordIntentDeleteEvent(IntentRecord intent) {
    enqueueMatchingOutbox(
        "IntentDeleteEvent", "Intent termination accepted.", "Intent terminated.", intent, null);
  }

  /**
   * CR-016: {@code IntentReportCreateEvent} is already in the subscription vocabulary ({@link
   * HubSubscriptionService}'s {@code SUPPORTED_EVENT_TYPES}), but nothing ever enqueued it --
   * {@link IntentProjectionService#recordAssuranceReport} persisted the {@link IntentReportRecord}
   * and stopped there, so subscribers filtering on report events never received a webhook no matter
   * how many reports were created. Every report this service currently produces is a brand new row
   * (see {@code recordAssuranceReport}'s javadoc: one report per assurance event, never an update
   * to an existing one), so only the create event applies here; there is no report-update path yet
   * to warrant {@code IntentReportAttributeValueChangeEvent}.
   */
  public void recordIntentReportCreateEvent(IntentReportRecord report) {
    subscriptionRepository.findAll().stream()
        .filter(subscription -> subscription.getDeletedAt() == null)
        .filter(
            subscription ->
                matchesEventType(subscription.getQueryExpression(), "IntentReportCreateEvent"))
        .forEach(
            subscription -> {
              ObjectNode payload =
                  buildEnvelope(
                      "IntentReportCreateEvent",
                      "IntentReport created.",
                      "IntentReport created.",
                      "intentReport",
                      reportSnapshot(report),
                      null);
              String correlationId = payload.path("correlationId").asText("unknown");
              WebhookDeliveryOutboxRecord outbox =
                  new WebhookDeliveryOutboxRecord(
                      subscription.getSubscriptionId(),
                      payload.path("eventId").asText(),
                      "IntentReportCreateEvent",
                      subscription.getCallbackUrl(),
                      correlationId,
                      writeBody(payload));
              outboxRepository.save(outbox);
            });
  }

  private void enqueueMatchingOutbox(
      String eventType,
      String description,
      String title,
      IntentRecord intent,
      ObjectNode enrichments) {
    subscriptionRepository.findAll().stream()
        .filter(subscription -> subscription.getDeletedAt() == null)
        .filter(subscription -> matchesEventType(subscription.getQueryExpression(), eventType))
        .forEach(
            subscription -> {
              ObjectNode payload =
                  buildEnvelope(
                      eventType,
                      description,
                      title,
                      "intent",
                      snapshotFor(intent, eventType),
                      enrichments);
              String correlationId = payload.path("correlationId").asText("unknown");
              WebhookDeliveryOutboxRecord outbox =
                  new WebhookDeliveryOutboxRecord(
                      subscription.getSubscriptionId(),
                      payload.path("eventId").asText(),
                      eventType,
                      subscription.getCallbackUrl(),
                      correlationId,
                      writeBody(payload));
              outboxRepository.save(outbox);
            });
  }

  private boolean matchesEventType(String queryExpression, String eventType) {
    if (queryExpression == null || queryExpression.isBlank()) {
      return true;
    }
    return queryExpression.trim().equals("eventType=" + eventType);
  }

  private ObjectNode buildEnvelope(
      String eventType,
      String description,
      String title,
      String resourceKey,
      ObjectNode resourceSnapshot,
      ObjectNode enrichments) {
    Instant now = Instant.now();
    String eventId = "evt-" + eventType + "-" + UUID.randomUUID().toString().substring(0, 8);
    String correlationId = firstNonBlank(MDC.get(CorrelationIdFilter.MDC_KEY), eventId);

    ObjectNode envelope = objectMapper.createObjectNode();
    envelope.put("eventId", eventId);
    envelope.put("eventTime", now.toString());
    envelope.put("timeOccurred", now.toString());
    envelope.put("eventType", eventType);
    envelope.put("correlationId", correlationId);
    envelope.put("description", description);
    envelope.put("priority", "Normal");
    envelope.put("title", title);

    ObjectNode event = objectMapper.createObjectNode();
    event.set(resourceKey, resourceSnapshot);
    if (enrichments != null) {
      enrichments.properties().forEach(entry -> event.set(entry.getKey(), entry.getValue()));
    }
    envelope.set("event", event);

    envelope.set("reportingSystem", systemRef());
    envelope.set("source", systemRef());
    envelope.put("@type", eventType);
    return envelope;
  }

  private ObjectNode systemRef() {
    ObjectNode system = objectMapper.createObjectNode();
    system.put("id", REPORTING_SYSTEM_ID);
    system.put("name", REPORTING_SYSTEM_NAME);
    return system;
  }

  private String firstNonBlank(String primary, String fallback) {
    return primary == null || primary.isBlank() ? fallback : primary;
  }

  private ObjectNode snapshotFor(IntentRecord intent, String eventType) {
    ObjectNode resourceBody = parseBody(intent.getResourceBody());
    ObjectNode snapshot = objectMapper.createObjectNode();
    snapshot.put("id", intent.getId());
    snapshot.put("href", ROUTE_PREFIX + "/" + intent.getId());
    if (resourceBody.has("name")) {
      snapshot.put("name", resourceBody.path("name").asText());
    }
    if (resourceBody.has("version")) {
      snapshot.put("version", resourceBody.path("version").asText());
    }
    snapshot.put("lifecycleStatus", intent.getLifecycleStatus().externalValue());
    snapshot.put("@type", "Intent");
    snapshot.put("@baseType", "Entity");
    if ("IntentCreateEvent".equals(eventType) && intent.getIntentSpecificationId() != null) {
      snapshot.set("intentSpecification", intentSpecificationRef(intent, resourceBody));
    }
    return snapshot;
  }

  /**
   * CR-017: this is a distinct, slimmer shape from {@code IntentReportQueryService#toResponse}'s
   * read-API wrapper, not the same one -- ic-ms/ic_ms_specification.md section 22's authoritative
   * {@code IntentReportCreateEvent} example puts {@code version}/{@code lifecycleStatus} directly
   * on {@code event.intentReport}, alongside {@code id}/{@code href}/{@code intent}/{@code
   * @type}/{@code @baseType}; there is no {@code creationDate}, {@code name}, or nested {@code
   * expression.expressionValue} wrapper in the event snapshot, and the {@code intent} reference
   * carries only {@code id} (no {@code href}). CR-016 originally reused the read-API wrapper
   * verbatim here, which was wrong for the event contract even though it matched the read API.
   */
  private ObjectNode reportSnapshot(IntentReportRecord report) {
    ObjectNode reportBody = parseBody(report.getReportBody());

    ObjectNode snapshot = objectMapper.createObjectNode();
    snapshot.put("id", report.getId());
    snapshot.put(
        "href", ROUTE_PREFIX + "/" + report.getIntentId() + "/intentReport/" + report.getId());

    ObjectNode intentRef = objectMapper.createObjectNode();
    intentRef.put("id", report.getIntentId());
    snapshot.set("intent", intentRef);

    if (reportBody.has("version")) {
      snapshot.put("version", reportBody.path("version").asText());
    }
    if (reportBody.has("lifecycleStatus")) {
      snapshot.put("lifecycleStatus", reportBody.path("lifecycleStatus").asText());
    }

    snapshot.put("@type", "IntentReport");
    snapshot.put("@baseType", "Entity");
    return snapshot;
  }

  private ObjectNode intentSpecificationRef(IntentRecord intent, ObjectNode resourceBody) {
    ObjectNode specRef = objectMapper.createObjectNode();
    specRef.put("id", intent.getIntentSpecificationId());
    String specKey = resourceBody.path("intentSpecification").path("specKey").asText(null);
    if (specKey != null && !specKey.isBlank()) {
      specRef.put("specKey", specKey);
    }
    return specRef;
  }

  private ArrayNode buildChangedAttributes(ObjectNode previousBody, ObjectNode currentBody) {
    ArrayNode changedAttributes = objectMapper.createArrayNode();
    if (previousBody == null || currentBody == null) {
      return changedAttributes;
    }
    Iterator<String> fieldNames = currentBody.fieldNames();
    while (fieldNames.hasNext()) {
      String fieldName = fieldNames.next();
      if (MANAGED_FIELDS.contains(fieldName)) {
        continue;
      }
      if (!Objects.equals(previousBody.get(fieldName), currentBody.get(fieldName))) {
        ObjectNode changedAttribute = objectMapper.createObjectNode();
        changedAttribute.put("name", fieldName);
        if (previousBody.has(fieldName)) {
          changedAttribute.set("oldValue", previousBody.get(fieldName).deepCopy());
        }
        if (currentBody.has(fieldName)) {
          changedAttribute.set("newValue", currentBody.get(fieldName).deepCopy());
        }
        changedAttributes.add(changedAttribute);
      }
    }
    return changedAttributes;
  }

  private ObjectNode parseBody(String resourceBody) {
    try {
      return (ObjectNode) objectMapper.readTree(resourceBody);
    } catch (Exception exception) {
      return objectMapper.createObjectNode();
    }
  }

  private String writeBody(ObjectNode body) {
    try {
      return objectMapper.writeValueAsString(body);
    } catch (Exception exception) {
      throw new ServiceException("Unable to serialize webhook payload");
    }
  }
}

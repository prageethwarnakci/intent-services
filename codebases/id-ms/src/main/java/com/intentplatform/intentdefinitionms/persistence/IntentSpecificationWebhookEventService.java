package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.web.CorrelationIdFilter;
import java.time.Instant;
import java.util.Iterator;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional
public class IntentSpecificationWebhookEventService {

  private final IntentSpecificationSubscriptionRepository subscriptionRepository;
  private final WebhookDeliveryOutboxRepository outboxRepository;
  private final IdMsMetricsService metricsService;
  private final ObjectMapper objectMapper;

  public IntentSpecificationWebhookEventService(
      IntentSpecificationSubscriptionRepository subscriptionRepository,
      WebhookDeliveryOutboxRepository outboxRepository,
      IdMsMetricsService metricsService,
      ObjectMapper objectMapper) {
    this.subscriptionRepository = subscriptionRepository;
    this.outboxRepository = outboxRepository;
    this.metricsService = metricsService;
    this.objectMapper = objectMapper;
  }

  public void recordCreateEvent(IntentSpecificationRecord record) {
    enqueueMatchingOutbox(
        "IntentSpecificationCreateEvent",
        "IntentSpecification created.",
        record,
        "IntentSpecification created.",
        null);
  }

  public void recordAttributeChangeEvent(IntentSpecificationRecord record) {
    enqueueMatchingOutbox(
        "IntentSpecificationAttributeValueChangeEvent",
        "IntentSpecification attribute values changed.",
        record,
        "IntentSpecification attribute values changed.",
        null);
  }

  public void recordAttributeChangeEvent(
      IntentSpecificationRecord record, ObjectNode previousBody, ObjectNode currentBody) {
    ObjectNode enrichments = objectMapper.createObjectNode();
    enrichments.set("changedAttributes", buildChangedAttributes(previousBody, currentBody));
    enqueueMatchingOutbox(
        "IntentSpecificationAttributeValueChangeEvent",
        "IntentSpecification attribute values changed.",
        record,
        "IntentSpecification attribute values changed.",
        enrichments);
  }

  public void recordStatusChangeEvent(IntentSpecificationRecord record) {
    enqueueMatchingOutbox(
        "IntentSpecificationStatusChangeEvent",
        "IntentSpecification lifecycle status changed.",
        record,
        "IntentSpecification status changed.",
        null);
  }

  public void recordDeleteEvent(IntentSpecificationRecord record) {
    enqueueMatchingOutbox(
        "IntentSpecificationDeleteEvent",
        "IntentSpecification deleted.",
        record,
        "IntentSpecification deleted.",
        null);
  }

  private void enqueueMatchingOutbox(
      String eventType,
      String description,
      IntentSpecificationRecord record,
      String title,
      ObjectNode eventEnrichments) {
    subscriptionRepository.findAll().stream()
        .filter(subscription -> subscription.getDeletedAt() == null)
        .filter(subscription -> matchesEventType(subscription.getQueryExpression(), eventType))
        .forEach(
            subscription -> {
              ObjectNode payload =
                  buildEnvelope(
                      eventType, description, title, snapshotFor(record), eventEnrichments);
              String correlationId = payload.path("correlationId").asText("unknown");
              WebhookDeliveryOutboxRecord outbox =
                  new WebhookDeliveryOutboxRecord(
                      subscription.getSubscriptionId(),
                      payload.path("eventId").asText(),
                      eventType,
                      subscription.getCallbackUrl(),
                      correlationId,
                      writeBody(payload));
              try {
                outboxRepository.save(outbox);
              } catch (RuntimeException exception) {
                metricsService.recordWebhookOutboxFailure();
                throw exception;
              }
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
      ObjectNode intentSpecification,
      ObjectNode eventEnrichments) {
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
    event.set("intentSpecification", intentSpecification);
    if (eventEnrichments != null) {
      eventEnrichments.properties().forEach(entry -> event.set(entry.getKey(), entry.getValue()));
    }
    envelope.set("event", event);
    ObjectNode reportingSystem = objectMapper.createObjectNode();
    reportingSystem.put("id", "intent-definition-ms");
    reportingSystem.put("name", "Intent Definition MS");
    envelope.set("reportingSystem", reportingSystem);
    ObjectNode source = objectMapper.createObjectNode();
    source.put("id", "intent-definition-ms");
    source.put("name", "Intent Definition MS");
    envelope.set("source", source);
    envelope.put("@type", eventType);
    return envelope;
  }

  private String firstNonBlank(String primary, String fallback) {
    return primary == null || primary.isBlank() ? fallback : primary;
  }

  private ObjectNode snapshotFor(IntentSpecificationRecord record) {
    ObjectNode snapshot = parseBody(record.getResourceBody());
    snapshot.put("id", record.getSpecId());
    snapshot.put(
        "href",
        record.getLifecycleStatus() == SpecificationLifecycleStatus.DRAFT
            ? "/intentManagement/v5/intentSpecification/draft/" + record.getDraftId()
            : "/intentManagement/v5/intentSpecification/"
                + record.getSpecId()
                + (record.getVersion() != null ? "?version=" + record.getVersion() : ""));
    snapshot.put("specKey", record.getSpecKey());
    snapshot.put("draftId", record.getDraftId());
    if (record.getVersion() != null) {
      snapshot.put("version", record.getVersion());
    }
    snapshot.put("lifecycleStatus", record.getLifecycleStatus().name());
    snapshot.put("@type", "IntentSpecification");
    snapshot.put("@baseType", "EntitySpecification");
    return snapshot;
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
      throw new IllegalStateException("Unable to serialize webhook payload", exception);
    }
  }

  private ArrayNode buildChangedAttributes(ObjectNode previousBody, ObjectNode currentBody) {
    ArrayNode changedAttributes = objectMapper.createArrayNode();
    if (previousBody == null || currentBody == null) {
      return changedAttributes;
    }
    Iterator<String> fieldNames = currentBody.fieldNames();
    while (fieldNames.hasNext()) {
      String fieldName = fieldNames.next();
      if (isManagedField(fieldName)) {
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

  private boolean isManagedField(String fieldName) {
    return switch (fieldName) {
      case "id",
          "href",
          "draftId",
          "version",
          "lifecycleStatus",
          "creationDate",
          "lastUpdate",
          "statusChangeDate",
          "_links" ->
          true;
      default -> false;
    };
  }
}

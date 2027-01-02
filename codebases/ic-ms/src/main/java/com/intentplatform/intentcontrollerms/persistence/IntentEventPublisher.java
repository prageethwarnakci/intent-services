package com.intentplatform.intentcontrollerms.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.client.ActiveSpecificationLookupResult;
import com.intentplatform.intentcontrollerms.error.ServiceException;
import com.intentplatform.intentcontrollerms.web.CorrelationIdFilter;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Builds and persists the IntentValidatedEvent outbox row for any operation that admits a runtime
 * Intent (create, or submit-on-update via PUT/PATCH while Draft), per ic-ms/ic_ms_specification.md
 * section 29.3.
 */
@Component
public class IntentEventPublisher {

  private static final String ROUTE_PREFIX = "/intentManagement/v5/intent";
  private static final String SPECIFICATION_ROUTE_PREFIX =
      "/intentManagement/v5/intentSpecification";
  private static final String INTENT_VALIDATED_EVENT = "IntentValidatedEvent";

  private final InternalEventOutboxRecordRepository internalEventOutboxRepository;
  private final ObjectMapper objectMapper;

  public IntentEventPublisher(
      InternalEventOutboxRecordRepository internalEventOutboxRepository,
      ObjectMapper objectMapper) {
    this.internalEventOutboxRepository = internalEventOutboxRepository;
    this.objectMapper = objectMapper;
  }

  public void publishIntentValidatedEvent(
      String intentId,
      String intentVersion,
      ObjectNode request,
      ActiveSpecificationLookupResult specification,
      String statusReason) {
    String correlationId = resolveCorrelationId();

    ObjectNode eventBody = objectMapper.createObjectNode();
    eventBody.put("intentId", intentId);
    eventBody.put("intentVersion", intentVersion);
    eventBody.put("lifecycleStatus", IntentLifecycleStatus.ACKNOWLEDGED.externalValue());
    eventBody.put("statusReason", statusReason);
    JsonNode requestedSpecification = request.path("intentSpecification");
    ObjectNode selectedSpecification = objectMapper.createObjectNode();
    selectedSpecification.put("id", specification.id());
    if (requestedSpecification.hasNonNull("specKey")) {
      selectedSpecification.put("specKey", requestedSpecification.path("specKey").asText());
    }
    selectedSpecification.put("version", specification.version());
    eventBody.set("intentSpecification", selectedSpecification);

    ObjectNode expression = objectMapper.createObjectNode();
    expression.put("iri", specification.expressionSpecificationIri());
    expression.set(
        "context", request.path("expression").path("expressionValue").path("context").deepCopy());
    eventBody.set("expression", expression);

    ObjectNode references = objectMapper.createObjectNode();
    references.put("correlationId", correlationId);
    ObjectNode intentRef = objectMapper.createObjectNode();
    intentRef.put("id", intentId);
    intentRef.put("href", ROUTE_PREFIX + "/" + intentId);
    references.set("intent", intentRef);
    ObjectNode specRef = objectMapper.createObjectNode();
    specRef.put("id", specification.id());
    if (requestedSpecification.hasNonNull("specKey")) {
      specRef.put("specKey", requestedSpecification.path("specKey").asText());
    }
    specRef.put("version", specification.version());
    specRef.put(
        "href",
        SPECIFICATION_ROUTE_PREFIX
            + "/"
            + specification.id()
            + "?version="
            + specification.version());
    references.set("intentSpecification", specRef);
    eventBody.set("references", references);

    ObjectNode eventEnvelope = objectMapper.createObjectNode();
    eventEnvelope.set("body", eventBody);

    InternalEventOutboxRecord outboxRecord =
        new InternalEventOutboxRecord(
            INTENT_VALIDATED_EVENT, intentId, correlationId, writeJson(eventEnvelope));
    internalEventOutboxRepository.save(outboxRecord);
  }

  private String resolveCorrelationId() {
    String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
    return correlationId == null || correlationId.isBlank()
        ? UUID.randomUUID().toString()
        : correlationId;
  }

  private String writeJson(ObjectNode node) {
    try {
      return objectMapper.writeValueAsString(node);
    } catch (JsonProcessingException exception) {
      throw new ServiceException("Unable to serialize IntentValidatedEvent");
    }
  }
}

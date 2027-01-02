package com.intentplatform.intentcontrollerms.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.client.ActiveSpecificationLookupResult;
import com.intentplatform.intentcontrollerms.error.ServiceException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional
public class IntentSubmissionService {

  private static final String ROUTE_PREFIX = "/intentManagement/v5/intent";

  private static final List<String> FORBIDDEN_CREATE_FIELDS =
      List.of(
          "id",
          "href",
          "version",
          "lifecycleStatus",
          "statusReason",
          "statusChangeDate",
          "activeVersion",
          "_links");

  private final IntentRecordRepository intentRepository;
  private final IntentVersionRecordRepository versionRepository;
  private final IntentAdmissionValidator admissionValidator;
  private final IntentEventPublisher eventPublisher;
  private final IntentLinks intentLinks;
  private final IntentWebhookEventService webhookEventService;
  private final IcMsMetricsService metricsService;
  private final ObjectMapper objectMapper;

  public IntentSubmissionService(
      IntentRecordRepository intentRepository,
      IntentVersionRecordRepository versionRepository,
      IntentAdmissionValidator admissionValidator,
      IntentEventPublisher eventPublisher,
      IntentLinks intentLinks,
      IntentWebhookEventService webhookEventService,
      IcMsMetricsService metricsService,
      ObjectMapper objectMapper) {
    this.intentRepository = intentRepository;
    this.versionRepository = versionRepository;
    this.admissionValidator = admissionValidator;
    this.eventPublisher = eventPublisher;
    this.intentLinks = intentLinks;
    this.webhookEventService = webhookEventService;
    this.metricsService = metricsService;
    this.objectMapper = objectMapper;
  }

  public ObjectNode createIntent(ObjectNode request) {
    validateBasicRequestShape(request);

    boolean submit = resolveSubmit(request);
    boolean isBundle = resolveIsBundle(request);
    String id = generateIntentId();
    Instant now = Instant.now();

    ObjectNode responseBody = request.deepCopy();
    responseBody.put("id", id);
    responseBody.put("href", ROUTE_PREFIX + "/" + id);
    responseBody.put("isBundle", isBundle);
    responseBody.put("submit", submit);
    responseBody.put("@type", textOrDefault(request, "@type", "Intent"));
    responseBody.put("@baseType", textOrDefault(request, "@baseType", "Entity"));

    if (!submit) {
      return createDraft(id, isBundle, now, responseBody);
    }
    return createAndAdmit(id, isBundle, now, request, responseBody);
  }

  private ObjectNode createDraft(
      String id, boolean isBundle, Instant now, ObjectNode responseBody) {
    responseBody.put("lifecycleStatus", IntentLifecycleStatus.DRAFT.externalValue());
    responseBody.put("statusReason", "Intent saved as draft and not submitted for admission.");
    responseBody.put("statusChangeDate", now.toString());

    IntentRecord record =
        new IntentRecord(
            id,
            IntentLifecycleStatus.DRAFT,
            isBundle,
            "Intent saved as draft and not submitted for admission.",
            null,
            writeJson(responseBody));
    intentRepository.save(record);
    webhookEventService.recordIntentCreateEvent(record);
    return responseBody;
  }

  private ObjectNode createAndAdmit(
      String id, boolean isBundle, Instant now, ObjectNode request, ObjectNode responseBody) {
    admissionValidator.validateRequiredFields(request);
    ActiveSpecificationLookupResult specification =
        admissionValidator.resolveAndValidateActiveSpecification(request);
    String intentSpecificationId = specification.id();

    String statusReason = "Intent request accepted for semantic validation and fulfilment.";
    responseBody.put("version", "v1");
    responseBody.put("lifecycleStatus", IntentLifecycleStatus.ACKNOWLEDGED.externalValue());
    responseBody.put("statusReason", statusReason);
    responseBody.put("statusChangeDate", now.toString());
    responseBody.set("_links", intentLinks.buildLinks(id));

    IntentRecord intentRecord =
        new IntentRecord(
            id,
            IntentLifecycleStatus.ACKNOWLEDGED,
            isBundle,
            statusReason,
            intentSpecificationId,
            writeJson(responseBody));
    intentRepository.save(intentRecord);

    IntentVersionRecord versionRecord =
        new IntentVersionRecord(
            id,
            "v1",
            IntentVersionLifecycleStatus.ACKNOWLEDGED,
            intentSpecificationId,
            writeJson(request));
    versionRepository.save(versionRecord);

    eventPublisher.publishIntentValidatedEvent(id, "v1", request, specification, statusReason);
    webhookEventService.recordIntentCreateEvent(intentRecord);
    metricsService.recordAdmission();

    return responseBody;
  }

  private void validateBasicRequestShape(ObjectNode request) {
    if (request == null) {
      throw new ServiceException("Request body is required");
    }
    List<String> providedForbiddenFields =
        FORBIDDEN_CREATE_FIELDS.stream().filter(request::has).collect(Collectors.toList());
    if (!providedForbiddenFields.isEmpty()) {
      throw new ServiceException(
          "Create requests must not provide server-managed fields: "
              + String.join(", ", providedForbiddenFields));
    }
  }

  private boolean resolveSubmit(ObjectNode request) {
    return !request.hasNonNull("submit") || request.path("submit").asBoolean(true);
  }

  private boolean resolveIsBundle(ObjectNode request) {
    return request.hasNonNull("isBundle") && request.path("isBundle").asBoolean(false);
  }

  private String textOrDefault(ObjectNode request, String field, String defaultValue) {
    String value = request.path(field).asText(null);
    return value == null || value.isBlank() ? defaultValue : value;
  }

  private String generateIntentId() {
    return "INT-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
  }

  private String writeJson(ObjectNode node) {
    try {
      return objectMapper.writeValueAsString(node);
    } catch (JsonProcessingException exception) {
      throw new ServiceException("Unable to serialize Intent resource");
    }
  }
}

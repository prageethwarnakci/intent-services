package com.intentplatform.intentcontrollerms.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.client.ActiveSpecificationLookupResult;
import com.intentplatform.intentcontrollerms.error.InvalidStateTransitionException;
import com.intentplatform.intentcontrollerms.error.PreconditionFailedException;
import com.intentplatform.intentcontrollerms.error.PreconditionRequiredException;
import com.intentplatform.intentcontrollerms.error.ResourceNotFoundException;
import com.intentplatform.intentcontrollerms.error.ServiceException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Handles the unsafe (ETag-guarded) Intent operations: full replacement (PUT), partial update
 * (PATCH), and termination (DELETE), per ic-ms/ic_ms_specification.md sections 7, 8, 9 and 21.4.
 */
@Service
@Transactional
public class IntentLifecycleService {

  private static final String ROUTE_PREFIX = "/intentManagement/v5/intent";
  private static final Set<String> FORBIDDEN_PATCH_FIELDS = Set.of("id", "lifecycleStatus");

  private final IntentRecordRepository intentRepository;
  private final IntentVersionRecordRepository versionRepository;
  private final IntentAdmissionValidator admissionValidator;
  private final IntentEventPublisher eventPublisher;
  private final IntentLinks intentLinks;
  private final IntentWebhookEventService webhookEventService;
  private final IcMsMetricsService metricsService;
  private final ObjectMapper objectMapper;

  public IntentLifecycleService(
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

  public record LifecycleResult(ObjectNode body, String etag) {}

  public LifecycleResult replaceIntent(String id, String ifMatch, ObjectNode request) {
    IntentRecord record = requireIntent(id);
    requireIfMatch(ifMatch);
    requireEtagMatch(record, ifMatch);
    requireDraft(record);
    requireConsistentId(id, request);

    boolean submit = resolveSubmitForUpdate(request);
    Instant now = Instant.now();
    ObjectNode previousBody = parseBody(record.getResourceBody());

    ObjectNode responseBody = request.deepCopy();
    responseBody.put("id", id);
    responseBody.put("href", ROUTE_PREFIX + "/" + id);
    responseBody.put("isBundle", resolveIsBundle(request));

    if (!submit) {
      String statusReason = "Draft intent updated and not submitted for admission.";
      responseBody.put("submit", false);
      responseBody.put("lifecycleStatus", IntentLifecycleStatus.DRAFT.externalValue());
      responseBody.put("statusReason", statusReason);
      responseBody.put("statusChangeDate", now.toString());
      responseBody.set("_links", intentLinks.buildLinks(id));

      record.projectLifecycle(IntentLifecycleStatus.DRAFT, statusReason, now);
      record.setResourceBody(writeJson(responseBody));
      record.generateNextEtag();
      intentRepository.save(record);
      webhookEventService.recordIntentAttributeValueChangeEvent(record, previousBody, responseBody);
      return new LifecycleResult(responseBody, record.getEtag());
    }

    admissionValidator.validateRequiredFields(request);
    ActiveSpecificationLookupResult specification =
        admissionValidator.resolveAndValidateActiveSpecification(request);

    String statusReason = "Intent request accepted for semantic validation and fulfilment.";
    responseBody.put("submit", true);
    responseBody.put("version", "v1");
    responseBody.put("lifecycleStatus", IntentLifecycleStatus.ACKNOWLEDGED.externalValue());
    responseBody.put("statusReason", statusReason);
    responseBody.put("statusChangeDate", now.toString());
    responseBody.set("_links", intentLinks.buildLinks(id));

    record.projectLifecycle(IntentLifecycleStatus.ACKNOWLEDGED, statusReason, now);
    record.setResourceBody(writeJson(responseBody));
    record.generateNextEtag();
    intentRepository.save(record);

    IntentVersionRecord versionRecord =
        new IntentVersionRecord(
            id,
            "v1",
            IntentVersionLifecycleStatus.ACKNOWLEDGED,
            specification.id(),
            writeJson(request));
    versionRepository.save(versionRecord);

    eventPublisher.publishIntentValidatedEvent(id, "v1", request, specification, statusReason);
    webhookEventService.recordIntentStatusChangeEvent(record);
    metricsService.recordAdmission();
    return new LifecycleResult(responseBody, record.getEtag());
  }

  /**
   * Applies an RFC 7396 JSON Merge Patch to a Draft Intent, per ic-ms/ic_ms_specification.md
   * section 8. Unlike {@link #replaceIntent}, the patch document is merged onto the existing stored
   * representation rather than replacing it outright, so fields not mentioned in the patch are
   * preserved and a field explicitly set to {@code null} is removed.
   */
  public LifecycleResult patchIntent(String id, String ifMatch, ObjectNode patchDocument) {
    IntentRecord record = requireIntent(id);
    requireIfMatch(ifMatch);
    requireEtagMatch(record, ifMatch);
    requireDraft(record);
    requireNoForbiddenPatchFields(patchDocument);

    Instant now = Instant.now();
    ObjectNode previousBody = parseBody(record.getResourceBody());
    ObjectNode mergedBody = (ObjectNode) applyMergePatch(previousBody.deepCopy(), patchDocument);

    boolean submit = resolveSubmitForUpdate(mergedBody);
    mergedBody.put("id", id);
    mergedBody.put("href", ROUTE_PREFIX + "/" + id);
    mergedBody.put("isBundle", resolveIsBundle(mergedBody));

    if (!submit) {
      String statusReason = "Draft intent patched and not submitted for admission.";
      mergedBody.put("submit", false);
      mergedBody.put("lifecycleStatus", IntentLifecycleStatus.DRAFT.externalValue());
      mergedBody.put("statusReason", statusReason);
      mergedBody.put("statusChangeDate", now.toString());
      mergedBody.set("_links", intentLinks.buildLinks(id));

      record.projectLifecycle(IntentLifecycleStatus.DRAFT, statusReason, now);
      record.setResourceBody(writeJson(mergedBody));
      record.generateNextEtag();
      intentRepository.save(record);
      webhookEventService.recordIntentAttributeValueChangeEvent(record, previousBody, mergedBody);
      return new LifecycleResult(mergedBody, record.getEtag());
    }

    admissionValidator.validateRequiredFields(mergedBody);
    ActiveSpecificationLookupResult specification =
        admissionValidator.resolveAndValidateActiveSpecification(mergedBody);

    String statusReason = "Intent request accepted for semantic validation and fulfilment.";
    mergedBody.put("submit", true);
    mergedBody.put("version", "v1");
    mergedBody.put("lifecycleStatus", IntentLifecycleStatus.ACKNOWLEDGED.externalValue());
    mergedBody.put("statusReason", statusReason);
    mergedBody.put("statusChangeDate", now.toString());
    mergedBody.set("_links", intentLinks.buildLinks(id));

    record.projectLifecycle(IntentLifecycleStatus.ACKNOWLEDGED, statusReason, now);
    record.setResourceBody(writeJson(mergedBody));
    record.generateNextEtag();
    intentRepository.save(record);

    IntentVersionRecord versionRecord =
        new IntentVersionRecord(
            id,
            "v1",
            IntentVersionLifecycleStatus.ACKNOWLEDGED,
            specification.id(),
            writeJson(mergedBody));
    versionRepository.save(versionRecord);

    eventPublisher.publishIntentValidatedEvent(id, "v1", mergedBody, specification, statusReason);
    webhookEventService.recordIntentStatusChangeEvent(record);
    metricsService.recordAdmission();
    return new LifecycleResult(mergedBody, record.getEtag());
  }

  public LifecycleResult terminateIntent(String id, String ifMatch) {
    IntentRecord record = requireIntent(id);
    requireIfMatch(ifMatch);
    requireEtagMatch(record, ifMatch);
    if (record.getLifecycleStatus() == IntentLifecycleStatus.TERMINATED) {
      throw new InvalidStateTransitionException(
          "INTENT_ALREADY_TERMINATED", "The Intent is already Terminated.");
    }

    Instant now = Instant.now();
    String statusReason = "Intent termination requested and accepted.";
    record.projectLifecycle(IntentLifecycleStatus.TERMINATED, statusReason, now);
    record.setTerminatedAt(now);
    record.generateNextEtag();
    intentRepository.save(record);
    terminateActiveVersion(record, now);
    webhookEventService.recordIntentDeleteEvent(record);

    ObjectNode responseBody = objectMapper.createObjectNode();
    responseBody.put("id", id);
    responseBody.put("href", ROUTE_PREFIX + "/" + id);
    responseBody.put("lifecycleStatus", IntentLifecycleStatus.TERMINATED.externalValue());
    responseBody.put("statusReason", statusReason);
    responseBody.put("statusChangeDate", now.toString());
    responseBody.put("@type", "Intent");
    responseBody.put("@baseType", "Entity");
    return new LifecycleResult(responseBody, record.getEtag());
  }

  /**
   * Per ic-ms/ic_ms_design_brief.md section 18.4: termination moves the Intent-level status to
   * Terminated and the active version to Terminated; records are retained, not deleted.
   */
  private void terminateActiveVersion(IntentRecord record, Instant now) {
    String activeVersion = record.getProjectedVersion();
    if (activeVersion == null) {
      return;
    }
    versionRepository
        .findByIntentIdAndVersion(record.getId(), activeVersion)
        .ifPresent(
            version -> {
              version.transitionTo(IntentVersionLifecycleStatus.TERMINATED, now);
              versionRepository.save(version);
            });
  }

  private IntentRecord requireIntent(String id) {
    return intentRepository
        .findById(id)
        .orElseThrow(
            () ->
                new ResourceNotFoundException(
                    "INTENT_NOT_FOUND", "Intent " + id + " was not found."));
  }

  private void requireIfMatch(String ifMatch) {
    if (ifMatch == null || ifMatch.isBlank()) {
      throw new PreconditionRequiredException(
          "The If-Match header is required for this operation.");
    }
  }

  private void requireEtagMatch(IntentRecord record, String ifMatch) {
    if (!record.getEtag().equals(stripWeakPrefixAndQuotes(ifMatch))) {
      throw new PreconditionFailedException(
          "The supplied ETag does not match the current resource representation.");
    }
  }

  private void requireDraft(IntentRecord record) {
    if (record.getLifecycleStatus() != IntentLifecycleStatus.DRAFT) {
      throw new InvalidStateTransitionException(
          "INTENT_NOT_DRAFT",
          "Intent attributes can be updated only while the Intent is in Draft. Create a new"
              + " Draft authoring record for material changes after submission.");
    }
  }

  private void requireNoForbiddenPatchFields(ObjectNode patchDocument) {
    List<String> present =
        FORBIDDEN_PATCH_FIELDS.stream().filter(patchDocument::has).collect(Collectors.toList());
    if (!present.isEmpty()) {
      throw new ServiceException(
          "Patch requests must not modify server-managed fields: " + String.join(", ", present));
    }
  }

  /** RFC 7396 JSON Merge Patch: https://www.rfc-editor.org/rfc/rfc7396 */
  private JsonNode applyMergePatch(JsonNode target, JsonNode patch) {
    if (!patch.isObject()) {
      return patch;
    }
    ObjectNode result = target.isObject() ? (ObjectNode) target : objectMapper.createObjectNode();
    for (Map.Entry<String, JsonNode> entry : patch.properties()) {
      if (entry.getValue().isNull()) {
        result.remove(entry.getKey());
      } else {
        result.set(entry.getKey(), applyMergePatch(result.path(entry.getKey()), entry.getValue()));
      }
    }
    return result;
  }

  private void requireConsistentId(String pathId, ObjectNode request) {
    String bodyId = request.path("id").asText(null);
    if (bodyId != null && !bodyId.isBlank() && !bodyId.equals(pathId)) {
      throw new ServiceException(
          "The id in the request body must match the path id and cannot be changed.");
    }
  }

  private String stripWeakPrefixAndQuotes(String value) {
    String result = value.trim();
    if (result.startsWith("W/")) {
      result = result.substring(2);
    }
    if (result.startsWith("\"") && result.endsWith("\"") && result.length() >= 2) {
      result = result.substring(1, result.length() - 1);
    }
    return result;
  }

  private boolean resolveSubmitForUpdate(ObjectNode request) {
    // Per ic-ms/ic_ms_specification.md section 2.7: unlike create, omitting submit on an
    // existing Draft must preserve Draft handling, not auto-submit.
    return request.hasNonNull("submit") && request.path("submit").asBoolean(false);
  }

  private boolean resolveIsBundle(ObjectNode request) {
    return request.hasNonNull("isBundle") && request.path("isBundle").asBoolean(false);
  }

  private String writeJson(ObjectNode node) {
    try {
      return objectMapper.writeValueAsString(node);
    } catch (JsonProcessingException exception) {
      throw new ServiceException("Unable to serialize Intent resource");
    }
  }

  private ObjectNode parseBody(String resourceBody) {
    try {
      return (ObjectNode) objectMapper.readTree(resourceBody);
    } catch (JsonProcessingException exception) {
      throw new ServiceException("Unable to parse stored Intent resource");
    }
  }
}

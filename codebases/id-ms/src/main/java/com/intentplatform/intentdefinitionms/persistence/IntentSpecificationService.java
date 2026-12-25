package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.error.ServiceException;
import com.intentplatform.intentdefinitionms.error.SpecKeyTooLongException;
import com.intentplatform.intentdefinitionms.security.GroupBindingGuard;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@Transactional
public class IntentSpecificationService {

  private static final String CREATE_ROUTE_PREFIX = "/intentManagement/v5/intentSpecification";
  private static final String DRAFT_ID_PREFIX = "id-draft-";
  private static final int RANDOM_TOKEN_LENGTH = 8;

  /** Length of the {@code draft_id} column of {@code intent_specification}. */
  private static final int DRAFT_ID_COLUMN_LENGTH = 128;

  /**
   * The longest specKey slug a draft can be created for. A draft id is {@link #DRAFT_ID_PREFIX},
   * the slug, a hyphen and a random token of {@link #RANDOM_TOKEN_LENGTH} characters, and it must
   * fit the {@code draft_id} column, so the slug may have 128 - 9 - 1 - 8 = 110 characters.
   */
  private static final int SPEC_KEY_SLUG_MAX_LENGTH =
      DRAFT_ID_COLUMN_LENGTH - DRAFT_ID_PREFIX.length() - 1 - RANDOM_TOKEN_LENGTH;

  private static final List<String> FORBIDDEN_CREATE_FIELDS =
      List.of(
          "id",
          "href",
          "draftId",
          "version",
          "lifecycleStatus",
          "creationDate",
          "lastUpdate",
          "statusChangeDate",
          "ETag",
          "etag",
          "_links");

  private final IntentSpecificationRecordRepository repository;
  private final IntentSpecificationWebhookEventService webhookEventService;
  private final IntentSpecificationPayloadValidator payloadValidator;
  private final IdMsAuditService auditService;
  private final IdMsMetricsService metricsService;
  private final GroupBindingGuard groupBinding;
  private final LineageIdLock lineageIdLock;
  private final ObjectMapper objectMapper;

  public IntentSpecificationService(
      IntentSpecificationRecordRepository repository,
      IntentSpecificationWebhookEventService webhookEventService,
      IntentSpecificationPayloadValidator payloadValidator,
      IdMsAuditService auditService,
      IdMsMetricsService metricsService,
      GroupBindingGuard groupBinding,
      LineageIdLock lineageIdLock,
      ObjectMapper objectMapper) {
    this.repository = repository;
    this.webhookEventService = webhookEventService;
    this.payloadValidator = payloadValidator;
    this.auditService = auditService;
    this.metricsService = metricsService;
    this.groupBinding = groupBinding;
    this.lineageIdLock = lineageIdLock;
    this.objectMapper = objectMapper;
  }

  /**
   * Creates a draft. The returned body and ETag come from this write transaction, so the response
   * needs no read after the commit and no further pooled connection (specification section 15).
   */
  public DraftCreationOutcome createDraft(ObjectNode request) {
    // The group's keys are checked on the key as it will be stored, before the payload is
    // validated and before the lineage is resolved, so an unbound key creates nothing.
    groupBinding.checkCreate(usableSpecKey(request));
    validateCreateRequest(request);

    String specKey = request.path("specKey").asText().trim();
    requireSlugWithinDraftIdLimit(specKey);
    String specId = resolveSpecId(specKey);
    String draftId = buildDraftId(specKey);
    Instant now = Instant.now();

    ObjectNode responseBody = request.deepCopy();
    if (!responseBody.has("isBundle") || responseBody.path("isBundle").isNull()) {
      responseBody.put("isBundle", false);
    }
    responseBody.put("id", specId);
    responseBody.put("href", CREATE_ROUTE_PREFIX + "/draft/" + draftId);
    responseBody.put("draftId", draftId);
    responseBody.put("lifecycleStatus", SpecificationLifecycleStatus.DRAFT.name());
    responseBody.put("creationDate", now.toString());
    responseBody.put("lastUpdate", now.toString());
    responseBody.put("statusChangeDate", now.toString());
    responseBody.set("_links", buildLinks(draftId));

    String etag = persistDraft(specId, specKey, draftId, now, responseBody);
    IntentSpecificationRecord eventRecord =
        toRecordForEvent(specId, specKey, draftId, responseBody, now);
    webhookEventService.recordCreateEvent(eventRecord);
    auditService.recordSpecificationSuccess(
        "CREATE_SPECIFICATION",
        eventRecord,
        null,
        SpecificationLifecycleStatus.DRAFT.name(),
        "SPECIFICATION_CREATED");
    metricsService.recordCreate();
    return new DraftCreationOutcome(responseBody, etag);
  }

  /**
   * The key a create will store (trimmed), or {@code null} when the body carries no usable one: the
   * payload validator refuses that body with its own {@code 422}, which the key check leaves alone.
   */
  private static String usableSpecKey(ObjectNode request) {
    if (request == null) {
      return null;
    }
    JsonNode specKey = request.path("specKey");
    return specKey.isTextual() && StringUtils.hasText(specKey.asText())
        ? specKey.asText().trim()
        : null;
  }

  private void validateCreateRequest(ObjectNode request) {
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
    payloadValidator.validateCreate(request);
  }

  /**
   * Refuses a specKey whose slug would make the draft id longer than its column, before the lineage
   * is resolved and before anything is read or written. It checks the slug that {@link
   * #buildDraftId} puts in the id, so the limit and the id cannot disagree.
   */
  private void requireSlugWithinDraftIdLimit(String specKey) {
    if (slugify(specKey).length() > SPEC_KEY_SLUG_MAX_LENGTH) {
      throw new SpecKeyTooLongException(
          "The slug of the specKey is longer than "
              + SPEC_KEY_SLUG_MAX_LENGTH
              + " characters. The slug is the specKey in lower case with each run of characters"
              + " other than a to z and 0 to 9 replaced by one hyphen. Use a shorter specKey.");
    }
  }

  /**
   * The id of the lineage a new draft of the key joins. A key with an ACTIVE row keeps that row's
   * id; a key with RETIRED rows and no ACTIVE row starts a new lineage under a new suffixed id; a
   * key with only DRAFT rows reuses the id they carry. A key with no row takes the plain id its
   * slug derives unless a row of any key already holds it, and the suffixed form otherwise, so a
   * new lineage never shares an id with another key. The choice is made under the lock on the plain
   * id, which every key with the same slug takes, so two first drafts of such keys cannot both
   * choose the plain id; an existing id is never rewritten.
   */
  private String resolveSpecId(String specKey) {
    String plainId = "ispec-" + slugify(specKey);
    lineageIdLock.lock(plainId);
    List<IntentSpecificationRecord> existing = repository.findBySpecKeyOrderByCreatedAtAsc(specKey);
    Optional<String> activeId =
        existing.stream()
            .filter(record -> record.getLifecycleStatus() == SpecificationLifecycleStatus.ACTIVE)
            .findFirst()
            .map(IntentSpecificationRecord::getSpecId);
    if (activeId.isPresent()) {
      return activeId.get();
    }
    if (existing.stream()
        .anyMatch(record -> record.getLifecycleStatus() == SpecificationLifecycleStatus.RETIRED)) {
      return unusedSuffixedId(plainId);
    }
    if (!existing.isEmpty()) {
      return existing.get(0).getSpecId();
    }
    return repository.existsBySpecId(plainId) ? unusedSuffixedId(plainId) : plainId;
  }

  private String unusedSuffixedId(String plainId) {
    String candidate;
    do {
      candidate = plainId + "-" + randomToken();
    } while (repository.existsBySpecId(candidate));
    return candidate;
  }

  /** Stores the draft row and returns its ETag. */
  private String persistDraft(
      String specId, String specKey, String draftId, Instant now, ObjectNode responseBody) {
    String resourceBody;
    try {
      resourceBody = objectMapper.writeValueAsString(responseBody);
    } catch (JsonProcessingException exception) {
      throw new ServiceException("Unable to serialize created draft specification");
    }

    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            specId,
            specKey,
            draftId,
            null,
            SpecificationLifecycleStatus.DRAFT,
            specId,
            draftId,
            resourceBody,
            null,
            null);
    record.syncGovernedFieldsFrom(responseBody);
    return repository.save(record).getEtag();
  }

  private IntentSpecificationRecord toRecordForEvent(
      String specId, String specKey, String draftId, ObjectNode responseBody, Instant now) {
    return new IntentSpecificationRecord(
        specId,
        specKey,
        draftId,
        null,
        SpecificationLifecycleStatus.DRAFT,
        specId,
        draftId,
        responseBody.toString(),
        now,
        null);
  }

  private ObjectNode buildLinks(String draftId) {
    ObjectNode links = objectMapper.createObjectNode();
    links.set("self", linkNode("GET", CREATE_ROUTE_PREFIX + "/draft/" + draftId));
    links.set("patch", linkNode("PATCH", CREATE_ROUTE_PREFIX + "/draft/" + draftId));
    links.set("replace", linkNode("PUT", CREATE_ROUTE_PREFIX + "/draft/" + draftId));
    links.set("delete", linkNode("DELETE", CREATE_ROUTE_PREFIX + "/draft/" + draftId));
    links.set("activate", linkNode("PATCH", CREATE_ROUTE_PREFIX + "/draft/" + draftId));
    return links;
  }

  private ObjectNode linkNode(String method, String href) {
    ObjectNode link = objectMapper.createObjectNode();
    link.put("method", method);
    link.put("href", href);
    return link;
  }

  private String buildDraftId(String specKey) {
    return DRAFT_ID_PREFIX + slugify(specKey) + "-" + randomToken();
  }

  private String slugify(String value) {
    String slug =
        value
            .toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9]+", "-")
            .replaceAll("^-+", "")
            .replaceAll("-+$", "");
    return slug.isBlank() ? "spec" : slug;
  }

  private String randomToken() {
    return UUID.randomUUID().toString().substring(0, RANDOM_TOKEN_LENGTH);
  }
}

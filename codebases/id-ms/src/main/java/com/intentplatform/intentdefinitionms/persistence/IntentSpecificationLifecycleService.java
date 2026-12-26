package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.error.ImmutableResourceException;
import com.intentplatform.intentdefinitionms.error.InvalidLifecycleTransitionException;
import com.intentplatform.intentdefinitionms.error.PreconditionFailedException;
import com.intentplatform.intentdefinitionms.error.PreconditionRequiredException;
import com.intentplatform.intentdefinitionms.error.ResourceNotFoundException;
import com.intentplatform.intentdefinitionms.error.ServiceException;
import com.intentplatform.intentdefinitionms.error.VersionConflictException;
import com.intentplatform.intentdefinitionms.error.VersionLimitExceededException;
import com.intentplatform.intentdefinitionms.security.GroupBindingGuard;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@Transactional
public class IntentSpecificationLifecycleService {

  private static final String BASE_ROUTE = "/intentManagement/v5/intentSpecification";
  private static final java.util.regex.Pattern MAJOR_MINOR_VERSION =
      java.util.regex.Pattern.compile("^1\\.(\\d+)$");
  private static final List<String> FORBIDDEN_DRAFT_MUTATION_FIELDS =
      List.of(
          "id",
          "href",
          "draftId",
          "version",
          "creationDate",
          "lastUpdate",
          "statusChangeDate",
          "ETag",
          "etag",
          "_links",
          "createdAt",
          "updatedAt",
          "activatedAt",
          "retiredAt",
          "lineageId");
  private static final List<String> ALLOWED_DRAFT_LIFECYCLE_VALUES =
      List.of(
          SpecificationLifecycleStatus.DRAFT.name(), SpecificationLifecycleStatus.ACTIVE.name());
  private final IntentSpecificationRecordRepository repository;
  private final IntentSpecificationWebhookEventService webhookEventService;
  private final IntentSpecificationPayloadValidator payloadValidator;
  private final IdMsAuditService auditService;
  private final IdMsMetricsService metricsService;
  private final GroupBindingGuard groupBinding;
  private final ObjectMapper objectMapper;

  public IntentSpecificationLifecycleService(
      IntentSpecificationRecordRepository repository,
      IntentSpecificationWebhookEventService webhookEventService,
      IntentSpecificationPayloadValidator payloadValidator,
      IdMsAuditService auditService,
      IdMsMetricsService metricsService,
      GroupBindingGuard groupBinding,
      ObjectMapper objectMapper) {
    this.repository = repository;
    this.webhookEventService = webhookEventService;
    this.payloadValidator = payloadValidator;
    this.auditService = auditService;
    this.metricsService = metricsService;
    this.groupBinding = groupBinding;
    this.objectMapper = objectMapper;
  }

  public DraftUpdateOutcome replaceDraft(String draftId, ObjectNode request, String ifMatch) {
    List<IntentSpecificationRecord> activationScope =
        admitAndLockActivationScope(draftId, request, ifMatch);
    IntentSpecificationRecord draft = requireDraft(draftId, ifMatch, isActiveTransition(request));
    validateDraftMutationRequest(draft, request);
    if (isActiveTransition(request)) {
      payloadValidator.validateFullReplace(request);
      payloadValidator.validateActivationProfile(request);
      Activation activation =
          activateDraftInternal(draft, buildReplacementBody(draft, request), activationScope);
      metricsService.recordActivation();
      return activation.outcome(draft.getEtag());
    }
    payloadValidator.validateFullReplace(request);
    DraftUpdateOutcome outcome = replaceDraftInternal(draft, request);
    metricsService.recordUpdate();
    return outcome;
  }

  public DraftUpdateOutcome patchDraft(String draftId, ObjectNode request, String ifMatch) {
    List<IntentSpecificationRecord> activationScope =
        admitAndLockActivationScope(draftId, request, ifMatch);
    IntentSpecificationRecord draft = requireDraft(draftId, ifMatch, isActiveTransition(request));
    validateDraftMutationRequest(draft, request);
    if (isActiveTransition(request)) {
      if (request.size() > 1) {
        throw new InvalidLifecycleTransitionException(
            "PATCH activation may only supply lifecycleStatus for ACTIVE promotion.",
            InvalidLifecycleTransitionException.ACTIVATION_NOT_ALLOWED_REASON);
      }
      ObjectNode activationBody = overlayCurrent(draft, request);
      payloadValidator.validateActivationProfile(activationBody);
      Activation activation = activateDraftInternal(draft, activationBody, activationScope);
      metricsService.recordActivation();
      return activation.outcome(draft.getEtag());
    }
    payloadValidator.validatePatch(request);
    DraftUpdateOutcome outcome = patchDraftInternal(draft, request);
    metricsService.recordPatch();
    return outcome;
  }

  public RetiredSpecification retireActive(String specId, String ifMatch) {
    // Before the locks and before 428: a specification the caller's group cannot see is answered
    // as an unknown id (ADR-021 section 11.1 step 9).
    if (!groupBinding.admitWrite(
        !StringUtils.hasText(ifMatch), () -> repository.findSpecKeysBySpecId(specId))) {
      throw ResourceNotFoundException.specification(specId);
    }
    if (!StringUtils.hasText(ifMatch)) {
      throw new PreconditionRequiredException(
          "The If-Match header is required for this operation.");
    }
    // Locks every row for this specId, not just the ACTIVE one: if a concurrent activation is
    // blocked on the current ACTIVE row and then promotes a different, already-existing row,
    // PostgreSQL's post-unblock EvalPlanQual recheck only re-evaluates the row this transaction
    // blocked on, so a lock scoped to lifecycleStatus = ACTIVE would come back empty instead of
    // finding the row that replaced it.
    List<IntentSpecificationRecord> lockedScope = repository.findAllBySpecIdForUpdate(specId);
    requireLineageVisible(lockedScope, specId);
    IntentSpecificationRecord active =
        lockedScope.stream()
            .filter(record -> record.getLifecycleStatus() == SpecificationLifecycleStatus.ACTIVE)
            .findFirst()
            .orElseThrow(() -> retirementRejection(specId, lockedScope));
    ensureIfMatch(active, ifMatch);
    active.setLifecycleStatus(SpecificationLifecycleStatus.RETIRED);
    Instant now = Instant.now();
    active.setRetiredAt(now);
    active.setEtag(nextEtag(active.getDraftId()));
    ObjectNode body = parseBody(active.getResourceBody());
    body.put("lifecycleStatus", SpecificationLifecycleStatus.RETIRED.name());
    body.put("statusChangeDate", now.toString());
    body.put("lastUpdate", now.toString());
    persistBody(active, body);
    active.syncGovernedFieldsFrom(body);
    repository.save(active);
    webhookEventService.recordStatusChangeEvent(active);
    auditService.recordSpecificationSuccess(
        "RETIRE_ACTIVE_SPECIFICATION",
        active,
        SpecificationLifecycleStatus.ACTIVE.name(),
        SpecificationLifecycleStatus.RETIRED.name(),
        "SPECIFICATION_RETIRED");
    metricsService.recordRetirement();
    return new RetiredSpecification(active.getSpecId(), active.getVersion(), active.getDraftId());
  }

  private RuntimeException retirementRejection(
      String specId, List<IntentSpecificationRecord> lockedScope) {
    if (lockedScope.isEmpty()) {
      return ResourceNotFoundException.specification(specId);
    }
    return new InvalidLifecycleTransitionException(
        "Only ACTIVE IntentSpecification resources can be retired.");
  }

  public void deleteDraft(String draftId, String ifMatch) {
    admitDraftWrite(draftId, ifMatch);
    if (!StringUtils.hasText(ifMatch)) {
      throw new PreconditionRequiredException(
          "The If-Match header is required for this operation.");
    }
    IntentSpecificationRecord draft =
        repository
            .findByDraftIdForUpdate(draftId)
            .orElseThrow(() -> ResourceNotFoundException.specification(draftId));
    requireVisible(draft, draftId);
    if (draft.getLifecycleStatus() != SpecificationLifecycleStatus.DRAFT) {
      throw new ImmutableResourceException(
          "Only DRAFT IntentSpecification resources can be deleted.",
          ImmutableResourceException.DELETE_NOT_ALLOWED_REASON);
    }
    ensureIfMatch(draft, ifMatch);
    webhookEventService.recordDeleteEvent(draft);
    auditService.recordSpecificationSuccess(
        "DELETE_DRAFT_SPECIFICATION",
        draft,
        SpecificationLifecycleStatus.DRAFT.name(),
        null,
        "DRAFT_SPECIFICATION_DELETED");
    repository.delete(draft);
    metricsService.recordDelete();
  }

  private DraftUpdateOutcome updateDraftInternal(
      IntentSpecificationRecord draft, ObjectNode request, String operation, String reasonCode) {
    ObjectNode previousBody = parseBody(draft.getResourceBody()).deepCopy();
    ObjectNode body = overlayCurrent(draft, request);
    if (sameEditablePayload(draft, body)) {
      auditService.recordSpecificationSuccess(
          operation,
          draft,
          SpecificationLifecycleStatus.DRAFT.name(),
          SpecificationLifecycleStatus.DRAFT.name(),
          reasonCode + "_NO_OP");
      return new DraftUpdateOutcome(previousBody, false, draft.getEtag());
    }
    body.put("lifecycleStatus", SpecificationLifecycleStatus.DRAFT.name());
    body.put("href", BASE_ROUTE + "/draft/" + draft.getDraftId());
    body.put("lastUpdate", Instant.now().toString());
    persistBody(draft, body);
    draft.syncGovernedFieldsFrom(body);
    draft.setEtag(nextEtag(draft.getDraftId()));
    repository.save(draft);
    webhookEventService.recordAttributeChangeEvent(draft, previousBody, body);
    auditService.recordSpecificationSuccess(
        operation,
        draft,
        SpecificationLifecycleStatus.DRAFT.name(),
        SpecificationLifecycleStatus.DRAFT.name(),
        reasonCode);
    return new DraftUpdateOutcome(body, true, draft.getEtag());
  }

  private DraftUpdateOutcome replaceDraftInternal(
      IntentSpecificationRecord draft, ObjectNode request) {
    ObjectNode replacement = buildReplacementBody(draft, request);
    return updateDraftInternalWithPreparedBody(
        draft, replacement, "REPLACE_DRAFT_SPECIFICATION", "DRAFT_SPECIFICATION_REPLACED");
  }

  private DraftUpdateOutcome patchDraftInternal(
      IntentSpecificationRecord draft, ObjectNode request) {
    return updateDraftInternal(
        draft, request, "PATCH_DRAFT_SPECIFICATION", "DRAFT_SPECIFICATION_UPDATED");
  }

  private DraftUpdateOutcome updateDraftInternalWithPreparedBody(
      IntentSpecificationRecord draft, ObjectNode body, String operation, String reasonCode) {
    ObjectNode previousBody = parseBody(draft.getResourceBody()).deepCopy();
    if (sameEditablePayload(draft, body)) {
      auditService.recordSpecificationSuccess(
          operation,
          draft,
          SpecificationLifecycleStatus.DRAFT.name(),
          SpecificationLifecycleStatus.DRAFT.name(),
          reasonCode + "_NO_OP");
      return new DraftUpdateOutcome(previousBody, false, draft.getEtag());
    }
    body.put("lifecycleStatus", SpecificationLifecycleStatus.DRAFT.name());
    body.put("href", BASE_ROUTE + "/draft/" + draft.getDraftId());
    body.put("lastUpdate", Instant.now().toString());
    persistBody(draft, body);
    draft.syncGovernedFieldsFrom(body);
    draft.setEtag(nextEtag(draft.getDraftId()));
    repository.save(draft);
    webhookEventService.recordAttributeChangeEvent(draft, previousBody, body);
    auditService.recordSpecificationSuccess(
        operation,
        draft,
        SpecificationLifecycleStatus.DRAFT.name(),
        SpecificationLifecycleStatus.DRAFT.name(),
        reasonCode);
    return new DraftUpdateOutcome(body, true, draft.getEtag());
  }

  private Activation activateDraftInternal(
      IntentSpecificationRecord draft,
      ObjectNode body,
      List<IntentSpecificationRecord> activationScope) {
    Instant now = Instant.now();
    String specId = draft.getSpecId();
    String specKey = draft.getSpecKey();
    // Every row of this specKey is already locked as part of the activation scope, so this read
    // cannot race another activation of the same specKey.
    boolean staleLineage =
        repository
            .findFirstBySpecKeyAndLifecycleStatusOrderByActivatedAtDesc(
                specKey, SpecificationLifecycleStatus.ACTIVE)
            .filter(active -> !specId.equals(active.getSpecId()))
            .isPresent();
    if (staleLineage) {
      throw new VersionConflictException(
          "The draft lineage is stale because another IntentSpecification lineage is already ACTIVE for specKey "
              + specKey
              + ".",
          VersionConflictException.ACTIVE_LINEAGE_CONFLICT_REASON);
    }
    String version = nextVersionForSpecId(specId, activationScope);
    body.put("version", version);
    body.put("lifecycleStatus", SpecificationLifecycleStatus.ACTIVE.name());
    body.put("href", BASE_ROUTE + "/" + specId);
    body.put("statusChangeDate", now.toString());
    body.put("lastUpdate", now.toString());
    body.remove("_links");
    body.set("_links", buildActivationLinks(draft));

    // The previous ACTIVE version is resolved by id, not specKey: distinct specKeys can share one
    // resolved id, and only one ACTIVE version may exist per id.
    IntentSpecificationRecord previousActive =
        activationScope.stream()
            .filter(record -> specId.equals(record.getSpecId()))
            .filter(record -> record.getLifecycleStatus() == SpecificationLifecycleStatus.ACTIVE)
            .max(
                java.util.Comparator.comparing(
                    IntentSpecificationRecord::getActivatedAt,
                    java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())))
            .orElse(null);
    if (previousActive != null && !previousActive.getDraftId().equals(draft.getDraftId())) {
      previousActive.setLifecycleStatus(SpecificationLifecycleStatus.RETIRED);
      previousActive.setRetiredAt(now);
      previousActive.setEtag(nextEtag(previousActive.getDraftId()));
      ObjectNode previousActiveBody = parseBody(previousActive.getResourceBody());
      previousActiveBody.put("lifecycleStatus", SpecificationLifecycleStatus.RETIRED.name());
      previousActiveBody.put("statusChangeDate", now.toString());
      previousActiveBody.put("lastUpdate", now.toString());
      persistBody(previousActive, previousActiveBody);
      previousActive.syncGovernedFieldsFrom(previousActiveBody);
      repository.save(previousActive);
      body.set("previousActiveSpecification", previousActiveSummary(previousActive));
    }

    draft.setVersion(version);
    draft.setLifecycleStatus(SpecificationLifecycleStatus.ACTIVE);
    draft.setActivatedAt(now);
    draft.setRetiredAt(null);
    draft.setResourceBody(writeBody(body));
    draft.syncGovernedFieldsFrom(body);
    draft.setEtag(nextEtag(draft.getDraftId()));
    repository.save(draft);
    webhookEventService.recordStatusChangeEvent(draft);
    auditService.recordSpecificationSuccess(
        "ACTIVATE_SPECIFICATION",
        draft,
        SpecificationLifecycleStatus.DRAFT.name(),
        SpecificationLifecycleStatus.ACTIVE.name(),
        "SPECIFICATION_ACTIVATED");
    if (previousActive != null && !previousActive.getDraftId().equals(draft.getDraftId())) {
      webhookEventService.recordStatusChangeEvent(previousActive);
      auditService.recordSpecificationSuccess(
          "RETIRE_PREVIOUS_ACTIVE_SPECIFICATION",
          previousActive,
          SpecificationLifecycleStatus.ACTIVE.name(),
          SpecificationLifecycleStatus.RETIRED.name(),
          "PREVIOUS_ACTIVE_SPECIFICATION_RETIRED");
    }
    boolean retiredPrevious =
        previousActive != null && !previousActive.getDraftId().equals(draft.getDraftId());
    return new Activation(body, retiredPrevious ? previousActive.getDraftId() : null);
  }

  private record Activation(ObjectNode body, String previousActiveDraftId) {
    DraftUpdateOutcome outcome(String etag) {
      return new DraftUpdateOutcome(body, true, etag, true, previousActiveDraftId);
    }
  }

  /**
   * The group binding of the draft a write names, with the activation-scope lock of an activation.
   * Under {@code enforce} the plain read of the key comes before the lock, so a draft the caller's
   * group cannot see, and an id that no row holds, are answered as the unknown id they look like,
   * before the lock, 428 and 412. Under {@code observe} the lock comes first and the read, made
   * only when there is no {@code If-Match}, comes after it, with nothing run between the read and
   * the 428 (see {@link GroupBindingGuard#readsKeysBeforeLocks}).
   */
  private List<IntentSpecificationRecord> admitAndLockActivationScope(
      String draftId, ObjectNode request, String ifMatch) {
    if (groupBinding.readsKeysBeforeLocks()) {
      admitDraftWrite(draftId, ifMatch);
      return lockActivationScope(draftId, request);
    }
    List<IntentSpecificationRecord> activationScope = lockActivationScope(draftId, request);
    admitDraftWrite(draftId, ifMatch);
    return activationScope;
  }

  /** The group binding of the draft a write names: a plain read of its key, taking no lock. */
  private void admitDraftWrite(String draftId, String ifMatch) {
    if (!groupBinding.admitWrite(
        !StringUtils.hasText(ifMatch), () -> repository.findSpecKeysByDraftId(draftId))) {
      throw ResourceNotFoundException.specification(draftId);
    }
  }

  /**
   * The group binding of a row the write has read under its lock. The write has already been
   * admitted before its locks under {@code enforce}; this is the check of the row itself, and the
   * only one under {@code observe} for a write that carries {@code If-Match}.
   */
  private void requireVisible(IntentSpecificationRecord row, String requestedId) {
    if (!groupBinding.isRowVisible(row.getSpecKey())) {
      throw ResourceNotFoundException.specification(requestedId);
    }
  }

  /**
   * The group binding of every row of the id a retire has locked, before the {@code 409} of a
   * lineage with no active row: the retire judges all rows of the id, as its plain read before the
   * locks does. This is the only check under {@code observe} for a retire that carries {@code
   * If-Match}, and under {@code enforce} it also covers a row added to the id after that read.
   */
  private void requireLineageVisible(List<IntentSpecificationRecord> lockedScope, String specId) {
    for (String key :
        lockedScope.stream().map(IntentSpecificationRecord::getSpecKey).distinct().toList()) {
      if (!groupBinding.isRowVisible(key)) {
        throw ResourceNotFoundException.specification(specId);
      }
    }
  }

  /**
   * For an activation request, locks every row sharing the draft's resolved id or specKey before
   * the draft row itself is locked. Taking this one ordered lock first keeps the lock order
   * identical across concurrent activations, so they serialize on the resolved id instead of
   * deadlocking, and the version maximum is read from rows no other activation can change.
   */
  private List<IntentSpecificationRecord> lockActivationScope(String draftId, ObjectNode request) {
    if (request == null || !isActiveTransition(request)) {
      return List.of();
    }
    return repository.findActivationScopeForUpdate(draftId);
  }

  private IntentSpecificationRecord requireDraft(
      String draftId, String ifMatch, boolean activationRequested) {
    if (!StringUtils.hasText(ifMatch)) {
      throw new PreconditionRequiredException(
          "The If-Match header is required for this operation.");
    }
    IntentSpecificationRecord draft =
        repository
            .findByDraftIdForUpdate(draftId)
            .orElseThrow(() -> ResourceNotFoundException.specification(draftId));
    requireVisible(draft, draftId);
    if (draft.getLifecycleStatus() != SpecificationLifecycleStatus.DRAFT) {
      if (activationRequested) {
        throw new InvalidLifecycleTransitionException(
            "Only DRAFT IntentSpecification resources can be activated.",
            InvalidLifecycleTransitionException.ACTIVATION_NOT_ALLOWED_REASON);
      }
      throw new ImmutableResourceException(
          "Only DRAFT IntentSpecification resources can be updated.");
    }
    ensureIfMatch(draft, ifMatch);
    return draft;
  }

  private ObjectNode overlayCurrent(IntentSpecificationRecord current, ObjectNode request) {
    ObjectNode body = parseBody(current.getResourceBody());
    request.properties().forEach(entry -> body.set(entry.getKey(), entry.getValue()));
    body.put("id", current.getSpecId());
    body.put("specKey", current.getSpecKey());
    body.put("draftId", current.getDraftId());
    return body;
  }

  private ObjectNode buildReplacementBody(IntentSpecificationRecord current, ObjectNode request) {
    ObjectNode body = objectMapper.createObjectNode();
    ObjectNode currentBody = parseBody(current.getResourceBody());
    request.properties().forEach(entry -> body.set(entry.getKey(), entry.getValue()));
    body.put("id", current.getSpecId());
    body.put("href", BASE_ROUTE + "/draft/" + current.getDraftId());
    body.put("specKey", current.getSpecKey());
    body.put("draftId", current.getDraftId());
    if (!body.has("isBundle") || body.path("isBundle").isNull()) {
      body.put("isBundle", false);
    }
    if (current.getCreatedAt() != null) {
      body.put("creationDate", current.getCreatedAt().toString());
    }
    if (currentBody.hasNonNull("statusChangeDate")) {
      body.set("statusChangeDate", currentBody.get("statusChangeDate").deepCopy());
    }
    if (currentBody.has("_links")) {
      body.set("_links", currentBody.get("_links").deepCopy());
    }
    return body;
  }

  private boolean sameEditablePayload(IntentSpecificationRecord current, ObjectNode candidateBody) {
    ObjectNode existing = parseBody(current.getResourceBody());
    ObjectNode candidate = candidateBody.deepCopy();
    stripManagedFields(existing);
    stripManagedFields(candidate);
    return existing.equals(candidate);
  }

  private void validateDraftMutationRequest(IntentSpecificationRecord current, ObjectNode request) {
    if (request == null) {
      throw new ServiceException("Request body is required");
    }
    List<String> providedForbiddenFields =
        FORBIDDEN_DRAFT_MUTATION_FIELDS.stream().filter(request::has).toList();
    if (!providedForbiddenFields.isEmpty()) {
      throw new ServiceException(
          "Draft mutation requests must not provide server-managed fields: "
              + String.join(", ", providedForbiddenFields));
    }
    if (request.has("specKey") && !request.path("specKey").asText().equals(current.getSpecKey())) {
      throw new ServiceException("specKey cannot be changed for an existing draft");
    }
    if (request.has("lifecycleStatus")) {
      String lifecycleStatus = request.path("lifecycleStatus").asText();
      if (!StringUtils.hasText(lifecycleStatus)
          || !ALLOWED_DRAFT_LIFECYCLE_VALUES.contains(lifecycleStatus.toUpperCase(Locale.ROOT))) {
        throw new InvalidLifecycleTransitionException(
            "Only DRAFT or ACTIVE lifecycleStatus values are allowed for draft operations.",
            InvalidLifecycleTransitionException.ACTIVATION_NOT_ALLOWED_REASON);
      }
    }
  }

  private boolean isActiveTransition(ObjectNode request) {
    return request.has("lifecycleStatus")
        && "ACTIVE".equalsIgnoreCase(request.path("lifecycleStatus").asText());
  }

  private void stripManagedFields(ObjectNode body) {
    FORBIDDEN_DRAFT_MUTATION_FIELDS.forEach(body::remove);
    body.remove("lifecycleStatus");
  }

  private void persistBody(IntentSpecificationRecord record, ObjectNode body) {
    record.setResourceBody(writeBody(body));
  }

  private String writeBody(ObjectNode body) {
    try {
      return objectMapper.writeValueAsString(body);
    } catch (Exception exception) {
      throw new ServiceException("Unable to serialize specification payload");
    }
  }

  private ObjectNode parseBody(String resourceBody) {
    try {
      return (ObjectNode) objectMapper.readTree(resourceBody);
    } catch (Exception e) {
      throw new ServiceException("Stored specification payload is invalid");
    }
  }

  private void ensureIfMatch(IntentSpecificationRecord record, String ifMatch) {
    String supplied = normalizeEtag(ifMatch);
    String current = normalizeEtag(record.getEtag());
    if (!current.equals(supplied)) {
      throw new PreconditionFailedException(
          "The supplied If-Match header does not match the current resource representation.");
    }
  }

  /**
   * Derives the next official MAJOR.MINOR version for a resolved specification id. The major is
   * fixed at 1; the minor is the highest minor already assigned to the id plus one. The maximum is
   * computed over the locked activation scope, which holds every row of the resolved id whatever
   * its specKey. Versions not of the form "1.<n>" (legacy integer-format rows) are ignored rather
   * than rejected. A derived version longer than {@link
   * IntentSpecificationRecord#VERSION_MAX_LENGTH} is rejected before any row, audit, outbox or
   * event record is written, so the activation changes nothing.
   */
  private String nextVersionForSpecId(
      String specId, List<IntentSpecificationRecord> activationScope) {
    BigInteger maxMinor =
        activationScope.stream()
            .filter(record -> specId.equals(record.getSpecId()))
            .map(IntentSpecificationRecord::getVersion)
            .filter(v -> v != null)
            .map(MAJOR_MINOR_VERSION::matcher)
            .filter(java.util.regex.Matcher::matches)
            .map(m -> new BigInteger(m.group(1)))
            .max(BigInteger::compareTo)
            .orElse(BigInteger.ZERO);
    String version = "1." + maxMinor.add(BigInteger.ONE);
    if (version.length() > IntentSpecificationRecord.VERSION_MAX_LENGTH) {
      throw new VersionLimitExceededException(
          "The derived version would exceed "
              + IntentSpecificationRecord.VERSION_MAX_LENGTH
              + " characters; start a new specKey lineage.");
    }
    return version;
  }

  private String nextEtag(String draftId) {
    return draftId + "-r" + Instant.now().toEpochMilli();
  }

  private String normalizeEtag(String etag) {
    return etag == null ? "" : etag.replace("\"", "").trim();
  }

  private ObjectNode buildActivationLinks(IntentSpecificationRecord record) {
    ObjectNode links = objectMapper.createObjectNode();
    String href = BASE_ROUTE + "/" + record.getSpecId();
    links.set("self", linkNode("GET", href));
    links.set("collection", linkNode("GET", BASE_ROUTE));
    links.set("createNewVersion", linkNode("POST", BASE_ROUTE));
    return links;
  }

  private ObjectNode linkNode(String method, String href) {
    ObjectNode link = objectMapper.createObjectNode();
    link.put("method", method);
    link.put("href", href);
    return link;
  }

  private ObjectNode previousActiveSummary(IntentSpecificationRecord previousActive) {
    ObjectNode summary = objectMapper.createObjectNode();
    summary.put("id", previousActive.getSpecId());
    summary.put(
        "href",
        BASE_ROUTE
            + "/"
            + previousActive.getSpecId()
            + (previousActive.getVersion() != null
                ? "?version=" + previousActive.getVersion()
                : ""));
    if (previousActive.getVersion() != null) {
      summary.put("version", previousActive.getVersion());
    }
    summary.put("lifecycleStatus", SpecificationLifecycleStatus.RETIRED.name());
    return summary;
  }
}

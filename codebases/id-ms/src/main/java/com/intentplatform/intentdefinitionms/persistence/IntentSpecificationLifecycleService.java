package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.intentplatform.intentdefinitionms.error.ImmutableResourceException;
import com.intentplatform.intentdefinitionms.error.InternalFaultException;
import com.intentplatform.intentdefinitionms.error.InvalidLifecycleTransitionException;
import com.intentplatform.intentdefinitionms.error.PreconditionFailedException;
import com.intentplatform.intentdefinitionms.error.PreconditionRequiredException;
import com.intentplatform.intentdefinitionms.error.ResourceNotFoundException;
import com.intentplatform.intentdefinitionms.error.ServiceException;
import com.intentplatform.intentdefinitionms.error.ValidationFailedException;
import com.intentplatform.intentdefinitionms.error.VersionConflictException;
import com.intentplatform.intentdefinitionms.security.GroupBindingGuard;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@Transactional
public class IntentSpecificationLifecycleService {

  private static final String BASE_ROUTE = "/intentManagement/v5/intentSpecification";
  private static final List<String> FORBIDDEN_DRAFT_MUTATION_FIELDS =
      List.of(
          "id",
          "href",
          "draftId",
          "creationDate",
          "lastUpdate",
          "statusChangeDate",
          "ETag",
          "_links",
          "previousActiveSpecification");

  /** The NaaS attributes a caller never sends on an edit, whatever their value. */
  private static final List<String> NAAS_ATTRIBUTES_NEVER_FROM_CALLER =
      List.of(
          NaasAttributeNames.NAAS_VERSION,
          NaasAttributeNames.NAAS_PUBLICATION_STATE,
          NaasAttributeNames.NAAS_REQUESTED_STATUS,
          NaasAttributeNames.NAAS_PUBLICATION_CODE,
          NaasAttributeNames.NAAS_PUBLICATION_MESSAGE);

  private static final String NAAS_ATTRIBUTE_NOT_ALLOWED = "NAAS_ATTRIBUTE_NOT_ALLOWED";
  private static final String VERSION_INVALID = "VERSION_INVALID";
  private static final String NAAS_LIFECYCLE_STATUS_INVALID = "NAAS_LIFECYCLE_STATUS_INVALID";
  private static final String STATUS_CHANGE_NOT_ALLOWED =
      "INTENT_SPECIFICATION_STATUS_CHANGE_NOT_ALLOWED";
  private static final String PUBLICATION_STATE_INTERNAL = "internal";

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
    validateDraftMutationRequest(draft, request, false);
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
    validateDraftMutationRequest(draft, request, true);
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
    Instant now = active.nextWriteInstant();
    active.stampWrite(now);
    active.setRetiredAt(now);
    active.setEtag(nextEtag(active, now));
    ObjectNode body = parseBody(active.getResourceBody());
    body.put("lifecycleStatus", SpecificationLifecycleStatus.RETIRED.name());
    body.put("statusChangeDate", now.toString());
    body.put("lastUpdate", now.toString());
    persistBody(active, body);
    active.syncGovernedFieldsFrom(body);
    repository.save(active);
    webhookEventService.recordStatusChangeEvent(active);
    auditService.recordRetirementSuccess(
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
    ensureIfMatch(draft, ifMatch);
    if (draft.getLifecycleStatus() != SpecificationLifecycleStatus.DRAFT) {
      throw new ImmutableResourceException(
          "Only DRAFT IntentSpecification resources can be deleted.",
          ImmutableResourceException.DELETE_NOT_ALLOWED_REASON);
    }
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

  private DraftUpdateOutcome replaceDraftInternal(
      IntentSpecificationRecord draft, ObjectNode request) {
    ObjectNode replacement = buildReplacementBody(draft, request);
    requireNaasAttributesAtInTest(replacement);
    return updateDraftInternalWithPreparedBody(
        draft, replacement, "REPLACE_DRAFT_SPECIFICATION", "DRAFT_SPECIFICATION_REPLACED");
  }

  private DraftUpdateOutcome patchDraftInternal(
      IntentSpecificationRecord draft, ObjectNode request) {
    ObjectNode merged = mergePatch(draft, request);
    // The validFor the merge leaves is judged, or the stored one when the DRAFT is left at In Test
    // (ID-AC-074); a PATCH that is neither skips the check.
    if (request.has("validFor")
        || NaasAttributeNames.STAGE_IN_TEST.equals(
            merged.path(NaasAttributeNames.NAAS_LIFECYCLE_STATUS).asText())) {
      payloadValidator.validateMergedValidFor(merged.get("validFor"));
    }
    requireNaasAttributesAtInTest(merged);
    return updateDraftInternalWithPreparedBody(
        draft, merged, "PATCH_DRAFT_SPECIFICATION", "DRAFT_SPECIFICATION_UPDATED");
  }

  /**
   * The body a PATCH leaves (JSON Merge Patch): {@code null} removes {@code description}, {@code
   * validFor} and {@code relatedParty} and sets {@code isBundle} to {@code false}; a {@code
   * object-valued member merges member by member with the stored one.
   */
  private ObjectNode mergePatch(IntentSpecificationRecord current, ObjectNode request) {
    ObjectNode carried = request.deepCopy();
    for (String removable : List.of("description", "validFor", "relatedParty")) {
      if (carried.has(removable) && carried.get(removable).isNull()) {
        carried.remove(removable);
      }
    }
    mergeObjectMembers(current, carried);
    boolean isBundleNull = carried.has("isBundle") && carried.get("isBundle").isNull();
    ObjectNode body = overlayCurrent(current, carried);
    for (String removable : List.of("description", "validFor", "relatedParty")) {
      if (request.has(removable) && request.get(removable).isNull()) {
        body.remove(removable);
      }
    }
    if (isBundleNull) {
      body.put("isBundle", false);
    }
    return body;
  }

  /**
   * Replaces each object-valued member of the patch with the result of merging it into the stored
   * member of the same name, so that a patch of {@code validFor} or of any other object keeps the
   * stored members it does not name.
   */
  private void mergeObjectMembers(IntentSpecificationRecord current, ObjectNode carried) {
    ObjectNode stored = parseBody(current.getResourceBody());
    List<String> objectMembers = new java.util.ArrayList<>();
    carried
        .properties()
        .forEach(
            entry -> {
              if (entry.getValue().isObject()) {
                objectMembers.add(entry.getKey());
              }
            });
    for (String name : objectMembers) {
      JsonNode existing = stored.get(name);
      ObjectNode merged =
          existing != null && existing.isObject()
              ? ((ObjectNode) existing).deepCopy()
              : objectMapper.createObjectNode();
      mergeObjects(merged, (ObjectNode) carried.get(name));
      carried.set(name, merged);
    }
  }

  /**
   * JSON Merge Patch of a patch object into a target: a member that is {@code null} in the patch is
   * removed, two objects merge member by member, and any other value (scalar or array) replaces the
   * stored one.
   */
  private void mergeObjects(ObjectNode target, ObjectNode patch) {
    patch
        .properties()
        .forEach(
            member -> {
              JsonNode value = member.getValue();
              String name = member.getKey();
              if (value.isNull()) {
                target.remove(name);
              } else if (value.isObject()) {
                JsonNode existing = target.get(name);
                ObjectNode base =
                    existing != null && existing.isObject()
                        ? (ObjectNode) existing
                        : objectMapper.createObjectNode();
                mergeObjects(base, (ObjectNode) value);
                target.set(name, base);
              } else {
                target.set(name, value);
              }
            });
  }

  private DraftUpdateOutcome updateDraftInternalWithPreparedBody(
      IntentSpecificationRecord draft, ObjectNode body, String operation, String reasonCode) {
    ObjectNode previousBody = parseBody(draft.getResourceBody()).deepCopy();
    // An accepted edit is a change, also when it leaves the content as it was: it gets a new
    // ETag and lastUpdate and its own audit record (ID-AC-099). Only an edit that changes content
    // raises the attribute-change event.
    boolean contentChanged = !sameEditablePayload(draft, body);
    Instant now = draft.nextWriteInstant();
    body.put("lifecycleStatus", SpecificationLifecycleStatus.DRAFT.name());
    body.put("href", BASE_ROUTE + "/draft/" + draft.getDraftId());
    body.put("lastUpdate", now.toString());
    persistBody(draft, body);
    draft.syncGovernedFieldsFrom(body);
    draft.setNaasLifecycleStatus(body.path(NaasAttributeNames.NAAS_LIFECYCLE_STATUS).asText());
    draft.stampWrite(now);
    draft.setEtag(nextEtag(draft, now));
    repository.save(draft);
    if (contentChanged) {
      webhookEventService.recordAttributeChangeEvent(draft, previousBody, body);
    }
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
    String specId = draft.getSpecId();
    String specKey = draft.getSpecKey();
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
    Instant now = draft.nextWriteInstant();
    if (previousActive != null && previousActive.nextWriteInstant().isAfter(now)) {
      now = previousActive.nextWriteInstant();
    }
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
    // Interim rule until the NaaS publication slice is built: the version set at create is kept,
    // nothing is derived, and the NaaS stage becomes Active.
    String version = draft.getVersion();
    body.put("version", version);
    body.put(NaasAttributeNames.NAAS_ID, draft.getNaasId());
    body.put(NaasAttributeNames.NAAS_MAJOR_VERSION, draft.getNaasMajorVersion());
    body.put(NaasAttributeNames.NAAS_LIFECYCLE_STATUS, NaasAttributeNames.STAGE_ACTIVE);
    body.put("lifecycleStatus", SpecificationLifecycleStatus.ACTIVE.name());
    // One version-qualified address for href, the self link and Content-Location
    body.put("href", officialAddress(specId, version));
    body.put("statusChangeDate", now.toString());
    body.put("lastUpdate", now.toString());
    body.remove("_links");
    body.set("_links", buildActivationLinks(draft));

    if (previousActive != null && !previousActive.getDraftId().equals(draft.getDraftId())) {
      previousActive.setLifecycleStatus(SpecificationLifecycleStatus.RETIRED);
      previousActive.setRetiredAt(now);
      previousActive.stampWrite(now);
      previousActive.setEtag(nextEtag(previousActive, now));
      ObjectNode previousActiveBody = parseBody(previousActive.getResourceBody());
      previousActiveBody.put("lifecycleStatus", SpecificationLifecycleStatus.RETIRED.name());
      previousActiveBody.put("statusChangeDate", now.toString());
      previousActiveBody.put("lastUpdate", now.toString());
      persistBody(previousActive, previousActiveBody);
      previousActive.syncGovernedFieldsFrom(previousActiveBody);
      repository.save(previousActive);
      body.set("previousActiveSpecification", previousActiveSummary(previousActive));
    }

    draft.setNaasLifecycleStatus(NaasAttributeNames.STAGE_ACTIVE);
    draft.setLifecycleStatus(SpecificationLifecycleStatus.ACTIVE);
    draft.setActivatedAt(now);
    draft.setRetiredAt(null);
    draft.setResourceBody(writeBody(body));
    draft.syncGovernedFieldsFrom(body);
    draft.stampWrite(now);
    draft.setEtag(nextEtag(draft, now));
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
      auditService.recordSpecificationEffectSuccess(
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
    ensureIfMatch(draft, ifMatch);
    if (draft.getLifecycleStatus() != SpecificationLifecycleStatus.DRAFT) {
      if (activationRequested) {
        throw new InvalidLifecycleTransitionException(
            "Only DRAFT IntentSpecification resources can be activated.",
            InvalidLifecycleTransitionException.ACTIVATION_NOT_ALLOWED_REASON);
      }
      throw new ImmutableResourceException(
          "Only DRAFT IntentSpecification resources can be updated.");
    }
    return draft;
  }

  private ObjectNode overlayCurrent(IntentSpecificationRecord current, ObjectNode request) {
    ObjectNode body = parseBody(current.getResourceBody());
    request.properties().forEach(entry -> body.set(entry.getKey(), entry.getValue()));
    body.put("id", current.getSpecId());
    body.put("specKey", current.getSpecKey());
    body.put("draftId", current.getDraftId());
    applyNaasAttributes(body, current, request);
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
    applyNaasAttributes(body, current, request);
    return body;
  }

  /**
   * Puts the NaaS attributes of the stored definition into a body an edit builds, so every answer
   * and the stored body show them. The identity, major and publication state are always the stored
   * ones (the edit rules have refused a change). The stage is the one the request sets, or the
   * stored one when it sets none.
   */
  private void applyNaasAttributes(
      ObjectNode body, IntentSpecificationRecord current, ObjectNode request) {
    body.put(NaasAttributeNames.NAAS_ID, current.getNaasId());
    body.put(NaasAttributeNames.NAAS_MAJOR_VERSION, current.getNaasMajorVersion());
    body.put("version", current.getVersion());
    body.put(NaasAttributeNames.NAAS_PUBLICATION_STATE, PUBLICATION_STATE_INTERNAL);
    JsonNode requested = request.get(NaasAttributeNames.NAAS_LIFECYCLE_STATUS);
    body.put(
        NaasAttributeNames.NAAS_LIFECYCLE_STATUS,
        requested != null && requested.isTextual()
            ? requested.asText()
            : current.getNaasLifecycleStatus());
  }

  /** A DRAFT that is left at In Test carries what NaaS requires (specification section 3.19). */
  private void requireNaasAttributesAtInTest(ObjectNode candidateBody) {
    if (NaasAttributeNames.STAGE_IN_TEST.equals(
        candidateBody.path(NaasAttributeNames.NAAS_LIFECYCLE_STATUS).asText())) {
      NaasRequiredAttributes.require(candidateBody);
    }
  }

  private boolean sameEditablePayload(IntentSpecificationRecord current, ObjectNode candidateBody) {
    ObjectNode existing = parseBody(current.getResourceBody());
    existing.put(NaasAttributeNames.NAAS_LIFECYCLE_STATUS, current.getNaasLifecycleStatus());
    ObjectNode candidate = candidateBody.deepCopy();
    stripManagedFields(existing);
    stripManagedFields(candidate);
    return existing.equals(candidate);
  }

  /**
   * The checks of a draft mutation before its body rules. A NaaS attribute or {@code version} the
   * caller may not send is a {@code 422} and comes before the {@code 400} for a server-managed
   * field (specification sections 3.19 and 8). A {@code PATCH} activation is judged by its own rule
   * (section 11.4), which refuses any field besides {@code lifecycleStatus}.
   */
  private void validateDraftMutationRequest(
      IntentSpecificationRecord current, ObjectNode request, boolean patch) {
    if (request == null) {
      throw new ServiceException("Request body is required");
    }
    boolean activation = isActiveTransition(request);
    if (!(patch && activation)) {
      requireNaasEditRules(current, request, !activation);
    }
    List<String> providedForbiddenFields =
        FORBIDDEN_DRAFT_MUTATION_FIELDS.stream().filter(request::has).toList();
    if (!providedForbiddenFields.isEmpty()) {
      throw new ServiceException(
          "Draft mutation requests must not provide server-managed fields: "
              + String.join(", ", providedForbiddenFields));
    }
    // Compared as sent: the number 123 is not the stored text "123", and null is not a key.
    if (request.has("specKey")
        && !request.get("specKey").equals(TextNode.valueOf(current.getSpecKey()))) {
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
    if (!activation) {
      requireNoGoingBack(current, request);
    }
  }

  /**
   * The edit rules of the NaaS attributes (specification section 3.19, "Edit"). The order: an
   * attribute the caller may not send or change, then a {@code version} that is not of the form,
   * then the stage. The stage is judged only outside an activation; an activation's stage rule
   * belongs to the activation slice.
   */
  private void requireNaasEditRules(
      IntentSpecificationRecord current, ObjectNode request, boolean judgeStage) {
    List<String> refused = new ArrayList<>();
    for (String name : NAAS_ATTRIBUTES_NEVER_FROM_CALLER) {
      if (request.has(name)) {
        refused.add(name);
      }
    }
    JsonNode naasId = request.get(NaasAttributeNames.NAAS_ID);
    if (request.has(NaasAttributeNames.NAAS_ID)
        && !(naasId.isTextual() && naasId.asText().equals(current.getNaasId()))) {
      refused.add(NaasAttributeNames.NAAS_ID);
    }
    JsonNode major = request.get(NaasAttributeNames.NAAS_MAJOR_VERSION);
    if (request.has(NaasAttributeNames.NAAS_MAJOR_VERSION)
        && !(major.isIntegralNumber()
            && major.bigIntegerValue().equals(current.getNaasMajorVersion()))) {
      refused.add(NaasAttributeNames.NAAS_MAJOR_VERSION);
    }
    boolean malformedVersion = false;
    if (request.has("version")) {
      JsonNode version = request.get("version");
      if (!version.isTextual() || SpecVersion.parse(version.asText()).isEmpty()) {
        malformedVersion = true;
      } else if (!version.asText().equals(current.getVersion())) {
        refused.add("version");
      }
    }
    if (!refused.isEmpty()) {
      throw new ValidationFailedException(
          NAAS_ATTRIBUTE_NOT_ALLOWED,
          "These attributes cannot be sent or changed on an edit: " + String.join(", ", refused));
    }
    if (malformedVersion) {
      throw new ValidationFailedException(
          VERSION_INVALID, "version must be of the form v<MAJOR>.<MINOR>.<PATCH>.");
    }
    if (judgeStage && request.has(NaasAttributeNames.NAAS_LIFECYCLE_STATUS)) {
      JsonNode stage = request.get(NaasAttributeNames.NAAS_LIFECYCLE_STATUS);
      if (!stage.isTextual() || !NaasAttributeNames.DRAFT_STAGES.contains(stage.asText())) {
        throw new ValidationFailedException(
            NAAS_LIFECYCLE_STATUS_INVALID,
            "naasLifecycleStatus must be one of: "
                + String.join(", ", NaasAttributeNames.DRAFT_STAGES));
      }
    }
  }

  /** A DRAFT that has reached In Test, or been Rejected, never goes back (ID-AC-167). */
  private void requireNoGoingBack(IntentSpecificationRecord current, ObjectNode request) {
    String stored = current.getNaasLifecycleStatus();
    String requested = request.path(NaasAttributeNames.NAAS_LIFECYCLE_STATUS).asText();
    boolean reached =
        NaasAttributeNames.STAGE_IN_TEST.equals(stored)
            || NaasAttributeNames.STAGE_REJECTED.equals(stored);
    boolean earlier =
        NaasAttributeNames.STAGE_IN_STUDY.equals(requested)
            || NaasAttributeNames.STAGE_IN_DESIGN.equals(requested);
    if (reached && earlier) {
      throw new InvalidLifecycleTransitionException(
          "A DRAFT at " + stored + " cannot go back to " + requested + ".",
          STATUS_CHANGE_NOT_ALLOWED);
    }
  }

  private boolean isActiveTransition(ObjectNode request) {
    return request.has("lifecycleStatus")
        && "ACTIVE".equalsIgnoreCase(request.path("lifecycleStatus").asText());
  }

  private void stripManagedFields(ObjectNode body) {
    FORBIDDEN_DRAFT_MUTATION_FIELDS.forEach(body::remove);
    body.remove("version");
    body.remove(NaasAttributeNames.NAAS_ID);
    body.remove(NaasAttributeNames.NAAS_MAJOR_VERSION);
    body.remove(NaasAttributeNames.NAAS_PUBLICATION_STATE);
    body.remove("lifecycleStatus");
  }

  private void persistBody(IntentSpecificationRecord record, ObjectNode body) {
    record.setResourceBody(writeBody(body));
  }

  private String writeBody(ObjectNode body) {
    try {
      return objectMapper.writeValueAsString(body);
    } catch (Exception exception) {
      throw new InternalFaultException("Unable to serialize specification payload", exception);
    }
  }

  private ObjectNode parseBody(String resourceBody) {
    try {
      return (ObjectNode) objectMapper.readTree(resourceBody);
    } catch (Exception e) {
      throw new InternalFaultException("Stored specification payload is invalid", e);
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
   * A new ETag for a write of the row: its draft id and a revision that is the write instant in
   * milliseconds, or one more than the revision the row holds when that is not lower, so it differs
   * from the one it replaces also when two writes fall in one millisecond or the clock is behind.
   * The row is locked for the write, so no other write reads the same revision.
   */
  private static String nextEtag(IntentSpecificationRecord record, Instant writeInstant) {
    String prefix = record.getDraftId() + "-r";
    long revision = writeInstant.toEpochMilli();
    String current = record.getEtag();
    if (current != null && current.startsWith(prefix)) {
      try {
        revision = Math.max(revision, Long.parseLong(current.substring(prefix.length())) + 1);
      } catch (NumberFormatException ignored) {
        // An ETag of another form carries no revision to continue from.
      }
    }
    return prefix + revision;
  }

  private String normalizeEtag(String etag) {
    return etag == null ? "" : etag.replace("\"", "").trim();
  }

  /** The address of an official version: its id route, with {@code ?version} when it has one. */
  private static String officialAddress(String specId, String version) {
    return BASE_ROUTE + "/" + specId + (version != null ? "?version=" + version : "");
  }

  private ObjectNode buildActivationLinks(IntentSpecificationRecord record) {
    ObjectNode links = objectMapper.createObjectNode();
    links.set("self", linkNode("GET", officialAddress(record.getSpecId(), record.getVersion())));
    links.set("collection", linkNode("GET", BASE_ROUTE));
    links.set("provenance", linkNode("GET", BASE_ROUTE + "/draft/" + record.getDraftId()));
    links.set("retire", linkNode("DELETE", BASE_ROUTE + "/" + record.getSpecId()));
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

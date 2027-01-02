package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.config.TrackLimitProperties;
import com.intentplatform.intentdefinitionms.error.InternalFaultException;
import com.intentplatform.intentdefinitionms.error.ServiceException;
import com.intentplatform.intentdefinitionms.error.SpecKeyTooLongException;
import com.intentplatform.intentdefinitionms.error.ValidationFailedException;
import com.intentplatform.intentdefinitionms.security.GroupBindingGuard;
import java.math.BigInteger;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
          "lifecycleStatus",
          "creationDate",
          "lastUpdate",
          "statusChangeDate",
          "ETag",
          "Location",
          "_links",
          "previousActiveSpecification");

  /** The longest {@code specKey} a create takes, counted in characters after it is trimmed. */
  private static final int SPEC_KEY_MAX_LENGTH = 256;

  /** A UUID version 4 in lower case, the form of a {@code naasId}. */
  private static final Pattern NAAS_ID_FORM =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");

  private static final String NAAS_ID_INVALID = "NAAS_ID_INVALID";
  private static final String NAAS_ID_IN_USE = "NAAS_ID_IN_USE";
  private static final String VERSION_INVALID = "VERSION_INVALID";
  private static final String VERSION_IN_USE = "VERSION_IN_USE";
  private static final String DRAFT_LIMIT_REACHED = "DRAFT_LIMIT_REACHED";
  private static final String NAAS_ATTRIBUTE_NOT_ALLOWED = "NAAS_ATTRIBUTE_NOT_ALLOWED";

  /** The publication state of every definition until the publication change builds the rest. */
  static final String PUBLICATION_STATE_INTERNAL = "internal";

  private final IntentSpecificationRecordRepository repository;
  private final NaasMajorTrackRepository tracks;
  private final IntentSpecificationWebhookEventService webhookEventService;
  private final IntentSpecificationPayloadValidator payloadValidator;
  private final IdMsAuditService auditService;
  private final IdMsMetricsService metricsService;
  private final GroupBindingGuard groupBinding;
  private final LineageIdLock lineageIdLock;
  private final int maxDraftsPerTrack;
  private final ObjectMapper objectMapper;

  public IntentSpecificationService(
      IntentSpecificationRecordRepository repository,
      NaasMajorTrackRepository tracks,
      IntentSpecificationWebhookEventService webhookEventService,
      IntentSpecificationPayloadValidator payloadValidator,
      IdMsAuditService auditService,
      IdMsMetricsService metricsService,
      GroupBindingGuard groupBinding,
      LineageIdLock lineageIdLock,
      TrackLimitProperties trackLimits,
      ObjectMapper objectMapper) {
    this.repository = repository;
    this.tracks = tracks;
    this.webhookEventService = webhookEventService;
    this.payloadValidator = payloadValidator;
    this.auditService = auditService;
    this.metricsService = metricsService;
    this.groupBinding = groupBinding;
    this.lineageIdLock = lineageIdLock;
    this.maxDraftsPerTrack = trackLimits.maxDrafts();
    this.objectMapper = objectMapper;
  }

  /**
   * Creates a draft. The returned body and ETag come from this write transaction, so the response
   * needs no read after the commit and no further pooled connection (specification section 15).
   */
  public DraftCreationOutcome createDraft(ObjectNode request) {
    // The group's keys are checked on the key as it will be stored, before the payload is
    // validated and before the track is resolved, so an unbound key creates nothing.
    groupBinding.checkCreate(usableSpecKey(request));
    requireNoForbiddenFields(request);

    // The checks of specification section 5.1, in its order. The ones that read no data come
    // first, so a refusal of them takes no lock.
    String specKey = requireUsableSpecKey(request);
    requireSpecKeyWithinLimits(specKey);
    String naasId = requireWellFormedNaasId(request);

    // The create lock on the plain id is taken before anything is read that a concurrent create
    // of the same specKey could change, and the track row is locked after it, always in that
    // order.
    String plainId = "ispec-" + slugify(specKey);
    lineageIdLock.lock(plainId);
    Optional<NaasMajorTrack> joined = tracks.findByNaasIdForUpdate(naasId);
    joined.ifPresent(track -> requireJoinable(track, specKey));
    BigInteger major = requireVersionRules(request, joined, specKey);
    String version = request.path("version").asText();

    payloadValidator.validateCreate(request);

    String specId = joined.map(NaasMajorTrack::getSpecId).orElseGet(() -> newTrackId(plainId));
    if (joined.isPresent()) {
      requireRoomInTrack(specId);
    }
    String draftId = buildDraftId(specKey);
    Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);

    ObjectNode responseBody = request.deepCopy();
    // The key is stored trimmed (specification section 3.3), so the body that is stored and
    // returned carries the trimmed key.
    responseBody.put("specKey", specKey);
    if (!responseBody.has("isBundle") || responseBody.path("isBundle").isNull()) {
      responseBody.put("isBundle", false);
    }
    responseBody.put("id", specId);
    responseBody.put("href", CREATE_ROUTE_PREFIX + "/draft/" + draftId);
    responseBody.put("draftId", draftId);
    responseBody.put("lifecycleStatus", SpecificationLifecycleStatus.DRAFT.name());
    responseBody.put(NaasAttributeNames.NAAS_MAJOR_VERSION, major);
    responseBody.put(NaasAttributeNames.NAAS_LIFECYCLE_STATUS, NaasAttributeNames.STAGE_IN_STUDY);
    responseBody.put(NaasAttributeNames.NAAS_PUBLICATION_STATE, PUBLICATION_STATE_INTERNAL);
    responseBody.put("creationDate", now.toString());
    responseBody.put("lastUpdate", now.toString());
    responseBody.put("statusChangeDate", now.toString());
    responseBody.set("_links", buildLinks(draftId));

    if (joined.isEmpty()) {
      // Flushed at once, so that a second claim of the naasId, or of the specKey and major, by a
      // create that the create lock does not serialise with this one (another slug) is refused by
      // the database here and answers 409 VERSION_CONFLICT, and not at commit.
      tracks.saveAndFlush(new NaasMajorTrack(specId, specKey, naasId, major));
    }
    String etag = persistDraft(specId, specKey, draftId, version, naasId, major, responseBody, now);
    IntentSpecificationRecord eventRecord =
        toRecordForEvent(specId, specKey, draftId, version, naasId, major, responseBody, now);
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
    if (!specKey.isTextual()) {
      return null;
    }
    String trimmed = UnicodeText.trim(specKey.asText());
    return trimmed.isEmpty() || UnicodeText.hasUnstorableCharacter(trimmed) ? null : trimmed;
  }

  /**
   * The first rule of section 5.1: a NaaS attribute a caller may not send is a {@code 422}, and it
   * precedes a server-managed field, which is a {@code 400}.
   */
  private void requireNoForbiddenFields(ObjectNode request) {
    if (request == null) {
      throw new ServiceException("Request body is required");
    }
    List<String> naasAttributes =
        NaasAttributeNames.NOT_ALLOWED_ON_CREATE.stream()
            .filter(request::has)
            .sorted()
            .collect(Collectors.toList());
    if (!naasAttributes.isEmpty()) {
      throw new ValidationFailedException(
          NAAS_ATTRIBUTE_NOT_ALLOWED,
          "Create requests must not provide these NaaS attributes: "
              + String.join(", ", naasAttributes));
    }
    List<String> providedForbiddenFields =
        FORBIDDEN_CREATE_FIELDS.stream().filter(request::has).collect(Collectors.toList());
    if (!providedForbiddenFields.isEmpty()) {
      throw new ServiceException(
          "Create requests must not provide server-managed fields: "
              + String.join(", ", providedForbiddenFields));
    }
  }

  /** The trimmed specKey, or the {@code 422} the payload validator gives a body without one. */
  private String requireUsableSpecKey(ObjectNode request) {
    String specKey = usableSpecKey(request);
    if (specKey == null) {
      payloadValidator.validateCreate(request);
      throw new ValidationFailedException("specKey is required.");
    }
    return specKey;
  }

  /**
   * A specKey over 256 characters, counted after it is trimmed, or whose slug is over 110, is
   * {@code SPEC_KEY_TOO_LONG}; the 256-character limit is the one named when both are broken.
   */
  private void requireSpecKeyWithinLimits(String specKey) {
    if (specKey.codePointCount(0, specKey.length()) > SPEC_KEY_MAX_LENGTH) {
      throw new SpecKeyTooLongException(
          "The specKey is longer than "
              + SPEC_KEY_MAX_LENGTH
              + " characters. Use a shorter specKey.");
    }
    requireSlugWithinDraftIdLimit(specKey);
  }

  /** The naasId, which must be a string holding a UUID version 4 written in lower case. */
  private static String requireWellFormedNaasId(ObjectNode request) {
    JsonNode naasId = request.path(NaasAttributeNames.NAAS_ID);
    if (!naasId.isTextual() || !NAAS_ID_FORM.matcher(naasId.asText()).matches()) {
      throw new ValidationFailedException(
          NAAS_ID_INVALID,
          "naasId must be a string holding a UUID version 4 written in lower case.");
    }
    return naasId.asText();
  }

  /** A naasId of another specKey, or of a fully retired track, is refused. */
  private void requireJoinable(NaasMajorTrack track, String specKey) {
    if (!track.getSpecKey().equals(specKey)) {
      throw new ValidationFailedException(
          NAAS_ID_IN_USE, "The naasId belongs to a major track of another specKey.");
    }
    if (repository.existsBySpecIdAndLifecycleStatus(
            track.getSpecId(), SpecificationLifecycleStatus.RETIRED)
        && !repository.existsBySpecIdAndLifecycleStatus(
            track.getSpecId(), SpecificationLifecycleStatus.ACTIVE)) {
      throw new ValidationFailedException(
          NAAS_ID_IN_USE,
          "The naasId belongs to a major track that is fully retired. A restart is a new major:"
              + " send a new naasId and the v<M>.0.0 of the next major.");
    }
  }

  /**
   * The version rules of section 3.19, in their order: {@code VERSION_INVALID} when it is missing,
   * not of the form, not of the major the naasId allows, or not {@code v<M>.0.0} on a create that
   * opens a major; then {@code VERSION_IN_USE}. Returns the major of the definition.
   */
  private BigInteger requireVersionRules(
      ObjectNode request, Optional<NaasMajorTrack> joined, String specKey) {
    JsonNode sent = request.path("version");
    SpecVersion version = sent.isTextual() ? SpecVersion.parse(sent.asText()).orElse(null) : null;
    if (version == null) {
      throw new ValidationFailedException(
          VERSION_INVALID,
          "version must be a string of the form v<MAJOR>.<MINOR>.<PATCH>: each part a whole number"
              + " with no leading zero, the major above 0, at most "
              + SpecVersion.MAX_LENGTH
              + " characters.");
    }
    if (joined.isPresent()) {
      NaasMajorTrack track = joined.get();
      if (!version.major().equals(track.getNaasMajorVersion())) {
        throw new ValidationFailedException(
            VERSION_INVALID,
            "The naasId belongs to major "
                + track.getNaasMajorVersion()
                + ", so the version must start with v"
                + track.getNaasMajorVersion()
                + ".");
      }
      if (repository.existsBySpecIdAndVersion(track.getSpecId(), sent.asText())) {
        throw new ValidationFailedException(
            VERSION_IN_USE, "A definition of the major track already has this version.");
      }
      return track.getNaasMajorVersion();
    }
    BigInteger next =
        tracks.findHighestNaasMajorVersion(specKey).orElse(BigInteger.ZERO).add(BigInteger.ONE);
    boolean opensNextMajor =
        version.major().equals(next)
            && version.minor().signum() == 0
            && version.patch().signum() == 0;
    if (!opensNextMajor) {
      throw new ValidationFailedException(
          VERSION_INVALID,
          "A new naasId opens a new major, and its version must be v" + next + ".0.0.");
    }
    return next;
  }

  /** A major track holds at most the configured number of DRAFTs; this runs under the locks. */
  private void requireRoomInTrack(String specId) {
    long drafts =
        repository.countBySpecIdAndLifecycleStatus(specId, SpecificationLifecycleStatus.DRAFT);
    if (drafts >= maxDraftsPerTrack) {
      throw new ValidationFailedException(
          DRAFT_LIMIT_REACHED,
          "The major track already holds "
              + drafts
              + " DRAFTs, the limit INTENT_TRACK_MAX_DRAFTS is "
              + maxDraftsPerTrack
              + ". Delete a DRAFT of the track, but not the v<M>.0.0 DRAFT of a major that has"
              + " never had an ACTIVE version, because that delete can close the major. When"
              + " that is the only DRAFT of the track, edit it, or create the next one after it"
              + " becomes ACTIVE.");
    }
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
   * The id of a new major track: the plain id its specKey derives, or a distinct suffixed id when
   * another track, of this or another specKey, or any row already holds the plain id (section 3.8).
   * It is chosen under the create lock on the plain id, which every key with the same slug takes,
   * so two new tracks cannot both choose the plain id; an existing id is never rewritten.
   */
  private String newTrackId(String plainId) {
    return specIdHeld(plainId) ? unusedSuffixedId(plainId) : plainId;
  }

  private boolean specIdHeld(String specId) {
    return tracks.existsById(specId) || repository.existsBySpecId(specId);
  }

  private String unusedSuffixedId(String plainId) {
    String candidate;
    do {
      candidate = plainId + "-" + randomToken();
    } while (specIdHeld(candidate));
    return candidate;
  }

  /** Stores the draft row and returns its ETag. */
  private String persistDraft(
      String specId,
      String specKey,
      String draftId,
      String version,
      String naasId,
      BigInteger major,
      ObjectNode responseBody,
      Instant now) {
    String resourceBody;
    try {
      resourceBody = objectMapper.writeValueAsString(responseBody);
    } catch (JsonProcessingException exception) {
      throw new InternalFaultException(
          "Unable to serialize created draft specification", exception);
    }

    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            specId,
            specKey,
            draftId,
            version,
            SpecificationLifecycleStatus.DRAFT,
            specId,
            draftId,
            resourceBody,
            null,
            null,
            naasId,
            major);
    record.syncGovernedFieldsFrom(responseBody);
    record.stampWrite(now);
    // Flushed inside the transaction: a definition that breaks a uniqueness rule is refused here.
    return repository.saveAndFlush(record).getEtag();
  }

  private IntentSpecificationRecord toRecordForEvent(
      String specId,
      String specKey,
      String draftId,
      String version,
      String naasId,
      BigInteger major,
      ObjectNode responseBody,
      Instant now) {
    return new IntentSpecificationRecord(
        specId,
        specKey,
        draftId,
        version,
        SpecificationLifecycleStatus.DRAFT,
        specId,
        draftId,
        responseBody.toString(),
        now,
        null,
        naasId,
        major);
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

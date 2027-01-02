package com.intentplatform.intentdefinitionms.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.config.ReadCacheProperties;
import com.intentplatform.intentdefinitionms.error.ResourceNotFoundException;
import com.intentplatform.intentdefinitionms.error.ServiceException;
import com.intentplatform.intentdefinitionms.persistence.DraftCreationOutcome;
import com.intentplatform.intentdefinitionms.persistence.DraftUpdateOutcome;
import com.intentplatform.intentdefinitionms.persistence.IdMsMetricsService;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationLifecycleService;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationReadCache;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationService;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionService;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationViewService;
import com.intentplatform.intentdefinitionms.persistence.NaasAttributeNames;
import com.intentplatform.intentdefinitionms.persistence.RetiredSpecification;
import com.intentplatform.intentdefinitionms.security.GroupBinding.ListScope;
import com.intentplatform.intentdefinitionms.security.GroupBindingGuard;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/intentManagement/v5/intentSpecification")
public class IntentSpecificationController {

  private final IntentSpecificationService service;
  private final IntentSpecificationViewService viewService;
  private final IntentSpecificationLifecycleService lifecycleService;
  private final IntentSpecificationSubscriptionService subscriptionService;
  private final IdMsMetricsService metricsService;
  private final IntentSpecificationReadCache readCache;
  private final GroupBindingGuard groupBinding;
  private final ObjectMapper objectMapper;
  private final ReadCacheProperties cacheProperties;

  public IntentSpecificationController(
      IntentSpecificationService service,
      IntentSpecificationViewService viewService,
      IntentSpecificationLifecycleService lifecycleService,
      IntentSpecificationSubscriptionService subscriptionService,
      IdMsMetricsService metricsService,
      IntentSpecificationReadCache readCache,
      GroupBindingGuard groupBinding,
      ObjectMapper objectMapper,
      ReadCacheProperties cacheProperties) {
    this.service = service;
    this.viewService = viewService;
    this.lifecycleService = lifecycleService;
    this.subscriptionService = subscriptionService;
    this.metricsService = metricsService;
    this.readCache = readCache;
    this.groupBinding = groupBinding;
    this.objectMapper = objectMapper;
    this.cacheProperties = cacheProperties;
  }

  @PostMapping(
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<ObjectNode> createDraft(
      @RequestParam(required = false) String fields,
      @RequestBody ObjectNode request,
      HttpServletRequest httpRequest) {
    rejectRepeated(httpRequest, "fields");
    DraftCreationOutcome outcome = service.createDraft(request);
    ObjectNode responseBody = outcome.body();
    ObjectNode projected = viewService.projectResource(responseBody, fields);
    return ResponseEntity.status(HttpStatus.CREATED)
        .location(URI.create(responseBody.path("href").asText()))
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "true")
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .header(HttpHeaders.LAST_MODIFIED, lastModifiedHeader(responseBody))
        .eTag(outcome.etag())
        .body(projected);
  }

  @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<List<ObjectNode>> listSpecifications(
      @RequestParam(defaultValue = "0") int offset,
      @RequestParam(defaultValue = "20") int limit,
      @RequestParam(required = false) String lifecycleStatus,
      @RequestParam(required = false) String name,
      @RequestParam(required = false) String version,
      @RequestParam(required = false) String fields,
      @RequestHeader(value = HttpHeaders.CACHE_CONTROL, required = false) String cacheControl,
      HttpServletRequest httpRequest) {
    rejectRepeated(httpRequest, "offset", "limit", "lifecycleStatus", "name", "version", "fields");
    // Equal requests share one entry: the service compares lifecycleStatus case-insensitively and
    // treats a blank lifecycleStatus, name or version as absent.
    String statusKey =
        lifecycleStatus == null ? "" : lifecycleStatus.trim().toUpperCase(Locale.ROOT);
    String nameKey = blankToEmpty(name);
    String versionKey = blankToEmpty(version);
    ListScope scope = groupBinding.listScope();
    IntentSpecificationReadCache.CachedList cached;
    if (scope.enforced()) {
      // A list filtered for one group never enters the shared list cache, and is never read from
      // it: the entries are not keyed by group.
      cached =
          sourceList(
              offset, limit, statusKey, nameKey, versionKey, fields, scope.keys(), scope.group());
      if (scope.restricted()) {
        groupBinding.noteVisibleCount(cached::total);
      }
    } else {
      cached =
          readCache.loadList(
              "list|"
                  + offset
                  + "|"
                  + limit
                  + "|"
                  + statusKey
                  + "|"
                  + nameKey
                  + "|"
                  + versionKey
                  + "|"
                  + valueOrEmpty(fields),
              readCache.cacheBypassRequested(cacheControl),
              () -> sourceList(offset, limit, statusKey, nameKey, versionKey, fields, null, null));
      if (scope.observed() && scope.restricted()) {
        groupBinding.noteVisibleCount(
            () -> viewService.countVisible(statusKey, nameKey, versionKey, scope.keys()));
      }
    }
    metricsService.recordList();
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "true")
        .header("X-Total-Count", String.valueOf(cached.total()))
        .header("X-Result-Count", String.valueOf(cached.body().size()))
        .header(
            HttpHeaders.CACHE_CONTROL,
            maxAge(cached.remainingSeconds(), cacheProperties.listTtlSeconds()))
        .eTag(cached.etag())
        .body(asObjectList(cached.body()));
  }

  // The route variable is named {id}, as the specification names it: the audit record of a read
  // stores this route template (ID MS Design Brief section 7.7).
  @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<ObjectNode> retrieveById(
      @PathVariable("id") String specId,
      @RequestParam(required = false) String version,
      @RequestParam(required = false) String fields,
      @RequestHeader(value = HttpHeaders.CACHE_CONTROL, required = false) String cacheControl,
      HttpServletRequest httpRequest) {
    rejectRepeated(httpRequest, "version", "fields");
    IntentSpecificationReadCache.CachedObject cached =
        readCache.loadObject(
            "id|" + specId + "|" + valueOrEmpty(version),
            readCache.cacheBypassRequested(cacheControl),
            IntentSpecificationController::isPublishedLifecycle,
            () -> viewService.retrieveByIdWithEtag(specId, version));
    ObjectNode fullBody = cached.body();
    requireVisible(fullBody, () -> ResourceNotFoundException.specification(specId, version));
    ObjectNode projected = viewService.projectResource(fullBody, fields);
    metricsService.recordGet();
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "true")
        .header(HttpHeaders.CONTENT_LOCATION, fullBody.path("href").asText())
        .header(HttpHeaders.LAST_MODIFIED, lastModifiedHeader(fullBody))
        .header(
            HttpHeaders.CACHE_CONTROL,
            maxAge(cached.remainingSeconds(), cacheProperties.singleResourceTtlSeconds()))
        .eTag(cached.etag())
        .body(projected);
  }

  /**
   * ADR-019 rule 2: the write has committed; refresh every single-item entry the activation
   * changed, then remove the cached lists, before the response is built.
   */
  private void refreshAfterActivation(String draftId, DraftUpdateOutcome outcome) {
    if (!outcome.activated()) {
      return;
    }
    String specId = outcome.body().path("id").asText();
    String newVersion = outcome.body().path("version").asText();
    String previousVersion =
        outcome.body().path("previousActiveSpecification").path("version").asText("");
    refreshCurrentVersion(specId);
    refreshVersion(specId, newVersion);
    if (!previousVersion.isEmpty()) {
      refreshVersion(specId, previousVersion);
    }
    refreshDraft(draftId);
    if (outcome.previousActiveDraftId() != null) {
      refreshDraft(outcome.previousActiveDraftId());
    }
    readCache.clearListCache();
  }

  private void refreshAfterRetire(RetiredSpecification retired) {
    // The source finds no current version once the active one is retired, so this removes it.
    refreshCurrentVersion(retired.specId());
    if (retired.version() != null) {
      refreshVersion(retired.specId(), retired.version());
    }
    refreshDraft(retired.draftId());
    readCache.clearListCache();
  }

  private void refreshCurrentVersion(String specId) {
    refreshVersion(specId, null);
  }

  private void refreshVersion(String specId, String version) {
    readCache.refreshObject(
        "id|" + specId + "|" + valueOrEmpty(version),
        () -> viewService.retrieveByIdWithEtag(specId, version));
  }

  private void refreshDraft(String draftId) {
    readCache.refreshObject(
        "draft|" + draftId, () -> viewService.retrieveByDraftIdWithEtag(draftId));
  }

  /**
   * The group's check of a single item, on the body as cached and before any projection, so a
   * {@code fields} list that omits {@code specKey} does not change the answer. A hidden item is
   * answered by the same construction as an id that no row holds. The item stays cached: the cache
   * is shared by every group and the decision is made again for each request.
   */
  private void requireVisible(ObjectNode fullBody, Supplier<ResourceNotFoundException> notFound) {
    if (!groupBinding.isRowVisible(fullBody.path("specKey").asText(null))) {
      throw notFound.get();
    }
  }

  /**
   * One page from the source of truth. {@code visibleKeys} is {@code null} for every key; the
   * {@code group} is part of the {@code ETag} only for a list filtered for that group.
   */
  private IntentSpecificationReadCache.CachedList sourceList(
      int offset,
      int limit,
      String statusKey,
      String nameKey,
      String versionKey,
      String fields,
      List<String> visibleKeys,
      String group) {
    Page<ObjectNode> page =
        visibleKeys == null
            ? viewService.listSpecifications(offset, limit, statusKey, nameKey, versionKey, fields)
            : viewService.listVisibleSpecifications(
                offset, limit, statusKey, nameKey, versionKey, fields, visibleKeys);
    return new IntentSpecificationReadCache.CachedList(
        objectMapper.valueToTree(page.getContent()),
        page.getTotalElements(),
        listEtag(page, offset, limit, statusKey, nameKey, versionKey, fields, group));
  }

  private static String maxAge(Long remainingSeconds, long fullSeconds) {
    return "private, max-age=" + (remainingSeconds != null ? remainingSeconds : fullSeconds);
  }

  private static String blankToEmpty(String value) {
    return value == null || value.isBlank() ? "" : value;
  }

  private static boolean isPublishedLifecycle(ObjectNode body) {
    String lifecycleStatus = body.path("lifecycleStatus").asText("");
    return ("ACTIVE".equals(lifecycleStatus) || "RETIRED".equals(lifecycleStatus))
        && carriesNaasAttributes(body);
  }

  /**
   * A cached entry of a shape older than the NaaS attributes is not served: the attributes are part
   * of every representation (specification section 3.19), so the entry is read again.
   */
  private static boolean carriesNaasAttributes(ObjectNode body) {
    return body.hasNonNull(NaasAttributeNames.NAAS_ID)
        && body.hasNonNull(NaasAttributeNames.NAAS_MAJOR_VERSION)
        && body.hasNonNull(NaasAttributeNames.NAAS_LIFECYCLE_STATUS)
        && body.hasNonNull(NaasAttributeNames.NAAS_PUBLICATION_STATE);
  }

  @GetMapping(value = "/draft/{draftId}", produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<ObjectNode> retrieveByDraftId(
      @PathVariable String draftId,
      @RequestParam(required = false) String fields,
      @RequestHeader(value = HttpHeaders.CACHE_CONTROL, required = false) String cacheControl,
      HttpServletRequest httpRequest) {
    rejectRepeated(httpRequest, "fields");
    IntentSpecificationReadCache.CachedObject cached =
        readCache.loadObject(
            "draft|" + draftId,
            readCache.cacheBypassRequested(cacheControl),
            IntentSpecificationController::carriesNaasAttributes,
            () -> viewService.retrieveByDraftIdWithEtag(draftId));
    ObjectNode fullBody = cached.body();
    requireVisible(fullBody, () -> ResourceNotFoundException.specification(draftId));
    ObjectNode projected = viewService.projectResource(fullBody, fields);
    metricsService.recordGet();
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "true")
        .header(HttpHeaders.CONTENT_LOCATION, fullBody.path("href").asText())
        .header(HttpHeaders.LAST_MODIFIED, lastModifiedHeader(fullBody))
        .header(
            HttpHeaders.CACHE_CONTROL,
            maxAge(cached.remainingSeconds(), cacheProperties.singleResourceTtlSeconds()))
        .eTag(cached.etag())
        .body(projected);
  }

  @PutMapping(
      value = "/draft/{draftId}",
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  @PreAuthorize("!#request.has('lifecycleStatus') or hasRole('DEVOPS')")
  public ResponseEntity<ObjectNode> replaceDraft(
      @PathVariable String draftId,
      @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
      @RequestParam(required = false) String fields,
      @RequestBody ObjectNode request,
      HttpServletRequest httpRequest) {
    rejectRepeated(httpRequest, "fields");
    DraftUpdateOutcome outcome = lifecycleService.replaceDraft(draftId, request, ifMatch);
    refreshAfterActivation(draftId, outcome);
    ObjectNode responseBody = outcome.body();
    ObjectNode projected = viewService.projectResource(responseBody, fields);
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "true")
        .header(HttpHeaders.CONTENT_LOCATION, responseBody.path("href").asText())
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .header(HttpHeaders.LAST_MODIFIED, lastModifiedHeader(responseBody))
        .eTag(outcome.etag())
        .body(projected);
  }

  @PatchMapping(
      value = "/draft/{draftId}",
      consumes = "application/merge-patch+json",
      produces = MediaType.APPLICATION_JSON_VALUE)
  @PreAuthorize("!#request.has('lifecycleStatus') or hasRole('DEVOPS')")
  public ResponseEntity<ObjectNode> patchDraft(
      @PathVariable String draftId,
      @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
      @RequestParam(required = false) String fields,
      @RequestBody ObjectNode request,
      HttpServletRequest httpRequest) {
    rejectRepeated(httpRequest, "fields");
    DraftUpdateOutcome outcome = lifecycleService.patchDraft(draftId, request, ifMatch);
    refreshAfterActivation(draftId, outcome);
    ObjectNode responseBody = outcome.body();
    ObjectNode projected = viewService.projectResource(responseBody, fields);
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "true")
        .header(HttpHeaders.CONTENT_LOCATION, responseBody.path("href").asText())
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .header(HttpHeaders.LAST_MODIFIED, lastModifiedHeader(responseBody))
        .eTag(outcome.etag())
        .body(projected);
  }

  @DeleteMapping(value = "/{id}")
  public ResponseEntity<Void> retireActive(
      @PathVariable("id") String specId,
      @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
    RetiredSpecification retired = lifecycleService.retireActive(specId, ifMatch);
    refreshAfterRetire(retired);
    return ResponseEntity.noContent()
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "true")
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .build();
  }

  @DeleteMapping(value = "/draft/{draftId}")
  public ResponseEntity<Void> deleteDraft(
      @PathVariable String draftId,
      @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
    lifecycleService.deleteDraft(draftId, ifMatch);
    refreshDraft(draftId);
    readCache.clearListCache();
    return ResponseEntity.noContent()
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "true")
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .build();
  }

  @PostMapping(
      value = "/hub",
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<ObjectNode> createSubscription(@RequestBody ObjectNode request) {
    ObjectNode responseBody = subscriptionService.createSubscription(request);
    return ResponseEntity.status(HttpStatus.CREATED)
        .location(URI.create(responseBody.path("href").asText()))
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "true")
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .eTag(etagFor(responseBody))
        .body(responseBody);
  }

  @GetMapping(value = "/hub/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<ObjectNode> retrieveSubscription(@PathVariable String id) {
    ObjectNode responseBody = subscriptionService.retrieveSubscription(id);
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "true")
        .eTag(etagFor(responseBody))
        .header(HttpHeaders.CACHE_CONTROL, "private, max-age=300")
        .body(responseBody);
  }

  @DeleteMapping(value = "/hub/{id}")
  public ResponseEntity<Void> deleteSubscription(
      @PathVariable String id,
      @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
    subscriptionService.deleteSubscription(id, ifMatch);
    return ResponseEntity.noContent()
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "true")
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .build();
  }

  private String etagFor(ObjectNode body) {
    if (body.hasNonNull("query") && body.hasNonNull("callback")) {
      return "\"subscription-" + body.path("id").asText() + "-v1\"";
    }
    String value =
        body.hasNonNull("version") ? body.path("version").asText() : body.path("draftId").asText();
    return "\"" + value + "\"";
  }

  private List<ObjectNode> asObjectList(ArrayNode body) {
    List<ObjectNode> content = new ArrayList<>();
    body.forEach(node -> content.add((ObjectNode) node));
    return content;
  }

  private String listEtag(
      Page<ObjectNode> page,
      int offset,
      int limit,
      String lifecycleStatus,
      String name,
      String version,
      String fields,
      String group) {
    String fingerprint =
        page.getContent().stream().map(ObjectNode::toString).collect(Collectors.joining("|"))
            + "|"
            + offset
            + "|"
            + limit
            + "|"
            + valueOrEmpty(lifecycleStatus)
            + "|"
            + valueOrEmpty(name)
            + "|"
            + valueOrEmpty(version)
            + "|"
            + valueOrEmpty(fields)
            + (group == null ? "" : "|group=" + group);
    return "\"" + Integer.toHexString(fingerprint.hashCode()) + "\"";
  }

  /**
   * A query parameter the operation lists and the request sends more than once is {@code 400}
   * (ID-AC-105); Spring would join the values into one.
   */
  private static void rejectRepeated(HttpServletRequest request, String... listed) {
    for (String name : listed) {
      String[] values = request.getParameterValues(name);
      if (values != null && values.length > 1) {
        throw new ServiceException("The query parameter " + name + " is sent more than once.");
      }
    }
  }

  private String valueOrEmpty(String value) {
    return value == null ? "" : value;
  }

  private String lastModifiedHeader(ObjectNode responseBody) {
    String timestamp =
        firstNonBlank(
            responseBody.path("lastUpdate").asText(null),
            responseBody.path("statusChangeDate").asText(null),
            responseBody.path("creationDate").asText(null));
    if (timestamp == null) {
      return HttpDates.format(Instant.now());
    }
    try {
      return HttpDates.format(Instant.parse(timestamp));
    } catch (Exception exception) {
      return HttpDates.format(Instant.now());
    }
  }

  private String firstNonBlank(String... values) {
    for (String value : values) {
      if (value != null && !value.isBlank()) {
        return value;
      }
    }
    return null;
  }
}

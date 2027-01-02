package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.error.InternalFaultException;
import com.intentplatform.intentdefinitionms.error.ResourceNotFoundException;
import com.intentplatform.intentdefinitionms.error.ServiceException;
import com.intentplatform.intentdefinitionms.error.ValidationFailedException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@Transactional(readOnly = true)
public class IntentSpecificationViewService {

  private static final String SPECIFICATION_BASE_ROUTE = "/intentManagement/v5/intentSpecification";
  private static final int MAX_LIST_WINDOW = 5000;
  private static final Set<String> DEFAULT_LIST_FIELDS =
      Set.of(
          "id",
          "href",
          "specKey",
          "name",
          "version",
          "lifecycleStatus",
          NaasAttributeNames.NAAS_ID,
          NaasAttributeNames.NAAS_MAJOR_VERSION,
          NaasAttributeNames.NAAS_LIFECYCLE_STATUS,
          NaasAttributeNames.NAAS_PUBLICATION_STATE,
          "isBundle",
          "validFor",
          "relatedParty",
          "@type",
          "@baseType",
          "_links");

  /** Explicit-version retrieval serves official versions only, never a DRAFT candidate. */
  private static final List<SpecificationLifecycleStatus> OFFICIAL_VERSION_STATUSES =
      List.of(SpecificationLifecycleStatus.ACTIVE, SpecificationLifecycleStatus.RETIRED);

  private final IntentSpecificationRecordRepository repository;
  private final ObjectMapper objectMapper;

  public IntentSpecificationViewService(
      IntentSpecificationRecordRepository repository, ObjectMapper objectMapper) {
    this.repository = repository;
    this.objectMapper = objectMapper;
  }

  public ObjectNode retrieveById(String specId, String version) {
    return retrieveById(specId, version, null);
  }

  public ObjectNode retrieveById(String specId, String version, String fields) {
    ObjectNode body =
        (version == null || version.isBlank()
            ? repository
                .findFirstBySpecIdAndLifecycleStatusOrderByActivatedAtDesc(
                    specId, SpecificationLifecycleStatus.ACTIVE)
                .map(this::toVersionedResponse)
                .orElseThrow(() -> ResourceNotFoundException.specification(specId))
            : repository
                .findBySpecIdAndVersionAndLifecycleStatusIn(
                    specId, version, OFFICIAL_VERSION_STATUSES)
                .map(this::toVersionedResponse)
                .orElseThrow(() -> ResourceNotFoundException.specification(specId, version)));
    return projectResource(body, fields);
  }

  public ObjectNode retrieveByDraftId(String draftId) {
    return retrieveByDraftId(draftId, null);
  }

  public ObjectNode retrieveByDraftId(String draftId, String fields) {
    ObjectNode body =
        repository
            .findByDraftId(draftId)
            .map(this::toDraftRouteResponse)
            .orElseThrow(() -> ResourceNotFoundException.specification(draftId));
    return projectResource(body, fields);
  }

  /**
   * Applies the {@code fields} projection to a body already in hand. It reads no data, so it opens
   * no transaction: a cached read, or the response to a committed write, needs no connection.
   */
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public ObjectNode projectResource(ObjectNode body, String fields) {
    if (!StringUtils.hasText(fields)) {
      return body.deepCopy();
    }
    Set<String> projection = resolveProjection(fields, Set.of());
    ObjectNode projected = objectMapper.createObjectNode();
    for (String field : projection) {
      if (body.has(field)) {
        projected.set(field, body.get(field).deepCopy());
      }
    }
    return projected;
  }

  public IntentSpecificationReadCache.CachedObject retrieveByIdWithEtag(
      String specId, String version) {
    IntentSpecificationRecord record =
        (version == null || version.isBlank()
                ? repository.findFirstBySpecIdAndLifecycleStatusOrderByActivatedAtDesc(
                    specId, SpecificationLifecycleStatus.ACTIVE)
                : repository.findBySpecIdAndVersionAndLifecycleStatusIn(
                    specId, version, OFFICIAL_VERSION_STATUSES))
            .orElseThrow(() -> ResourceNotFoundException.specification(specId, version));
    return new IntentSpecificationReadCache.CachedObject(
        toVersionedResponse(record).deepCopy(), record.getEtag());
  }

  public IntentSpecificationReadCache.CachedObject retrieveByDraftIdWithEtag(String draftId) {
    IntentSpecificationRecord record =
        repository
            .findByDraftId(draftId)
            .orElseThrow(() -> ResourceNotFoundException.specification(draftId));
    return new IntentSpecificationReadCache.CachedObject(
        toDraftRouteResponse(record).deepCopy(), record.getEtag());
  }

  public String etagForId(String specId, String version) {
    return version == null || version.isBlank()
        ? repository
            .findFirstBySpecIdAndLifecycleStatusOrderByActivatedAtDesc(
                specId, SpecificationLifecycleStatus.ACTIVE)
            .map(IntentSpecificationRecord::getEtag)
            .orElseThrow(() -> ResourceNotFoundException.specification(specId))
        : repository
            .findBySpecIdAndVersionAndLifecycleStatusIn(specId, version, OFFICIAL_VERSION_STATUSES)
            .map(IntentSpecificationRecord::getEtag)
            .orElseThrow(() -> ResourceNotFoundException.specification(specId, version));
  }

  public Page<ObjectNode> listSpecifications(
      int offset, int limit, String lifecycleStatus, String name, String version, String fields) {
    return page(offset, limit, lifecycleStatus, name, version, fields, null);
  }

  /**
   * As {@link #listSpecifications}, for a caller who may see only {@code visibleKeys}: the key
   * condition is part of the query, so the total and the page window are over the visible rows. An
   * empty collection shows nothing and runs no query.
   */
  public Page<ObjectNode> listVisibleSpecifications(
      int offset,
      int limit,
      String lifecycleStatus,
      String name,
      String version,
      String fields,
      Collection<String> visibleKeys) {
    return page(offset, limit, lifecycleStatus, name, version, fields, visibleKeys);
  }

  private Page<ObjectNode> page(
      int offset,
      int limit,
      String lifecycleStatus,
      String name,
      String version,
      String fields,
      Collection<String> visibleKeys) {
    Set<String> projection = resolveProjection(fields, DEFAULT_LIST_FIELDS);
    Specification<IntentSpecificationRecord> specification =
        listFilter(lifecycleStatus, name, version);

    if (offset < 0) {
      throw new ValidationFailedException("offset must be zero or a positive integer");
    }
    if (limit < 1) {
      throw new ValidationFailedException("limit must be a positive integer");
    }
    if (offset > MAX_LIST_WINDOW - limit || limit > MAX_LIST_WINDOW) {
      throw new ValidationFailedException(
          "offset + limit must not exceed " + MAX_LIST_WINDOW + " combined");
    }

    if (visibleKeys != null && visibleKeys.isEmpty()) {
      return new PageImpl<>(List.of(), Pageable.unpaged(), 0);
    }

    if (visibleKeys != null) {
      return visiblePage(offset, limit, lifecycleStatus, name, version, projection, visibleKeys);
    }

    Page<IntentSpecificationRecord> page =
        repository.findAll(
            specification,
            PageRequest.of(0, offset + limit, Sort.by(Sort.Direction.ASC, "createdAt")));
    List<ObjectNode> content =
        page.getContent().stream()
            .skip(offset)
            .limit(limit)
            .map(record -> toListResponse(record, projection))
            .collect(Collectors.toList());
    // Unpaged, because PageImpl lowers the total of a paged window to offset + content size,
    // which would understate the true number of matching records on a partial window.
    // Only getContent() and getTotalElements() are meaningful on the returned Page; its pageable,
    // size, page number and total pages do not describe the requested offset/limit window.
    return new PageImpl<>(content, Pageable.unpaged(), page.getTotalElements());
  }

  /**
   * The page of a caller who may see only {@code visibleKeys}, which are not empty: the window of
   * {@code offset + limit} rows in one statement, and the total in a second only when the window is
   * full. A window the visible rows do not fill holds every one of them, so its size is the total;
   * the same rule as Spring Data's page, so the total is as before.
   */
  private Page<ObjectNode> visiblePage(
      int offset,
      int limit,
      String lifecycleStatus,
      String name,
      String version,
      Set<String> projection,
      Collection<String> visibleKeys) {
    String[] keys = visibleKeys.toArray(String[]::new);
    String status = statusFilterName(lifecycleStatus);
    int window = offset + limit;
    List<IntentSpecificationRecord> rows =
        repository.findVisible(keys, status, name, version, window);
    long total =
        rows.size() < window
            ? rows.size()
            : repository.countVisibleRows(keys, status, name, version);
    List<ObjectNode> content =
        rows.stream()
            .skip(offset)
            .limit(limit)
            .map(record -> toListResponse(record, projection))
            .collect(Collectors.toList());
    return new PageImpl<>(content, Pageable.unpaged(), total);
  }

  /**
   * The number of rows a list with these filters would show a caller who may see only {@code
   * visibleKeys}: the total over the visible set, without reading any row. A list that has run has
   * valid filters, so this does not validate them again.
   */
  public long countVisible(
      String lifecycleStatus, String name, String version, Collection<String> visibleKeys) {
    if (visibleKeys.isEmpty()) {
      return 0;
    }
    return repository.countVisibleRows(
        visibleKeys.toArray(String[]::new), statusFilterName(lifecycleStatus), name, version);
  }

  private Specification<IntentSpecificationRecord> listFilter(
      String lifecycleStatus, String name, String version) {
    Specification<IntentSpecificationRecord> specification = Specification.unrestricted();
    if (StringUtils.hasText(lifecycleStatus)) {
      SpecificationLifecycleStatus status = parseLifecycleStatus(lifecycleStatus);
      specification =
          specification.and(
              (root, query, criteriaBuilder) ->
                  criteriaBuilder.equal(root.get("lifecycleStatus"), status));
    }
    if (StringUtils.hasText(name)) {
      specification =
          specification.and(
              (root, query, criteriaBuilder) -> criteriaBuilder.equal(root.get("name"), name));
    }
    if (StringUtils.hasText(version)) {
      specification =
          specification.and(
              (root, query, criteriaBuilder) ->
                  criteriaBuilder.equal(root.get("version"), version));
    }
    return specification;
  }

  /** The name of the status filter, or {@code null} when the filter is absent. */
  private String statusFilterName(String lifecycleStatus) {
    return StringUtils.hasText(lifecycleStatus)
        ? parseLifecycleStatus(lifecycleStatus).name()
        : null;
  }

  private ObjectNode toResponse(IntentSpecificationRecord record) {
    ObjectNode body = parseBody(record.getResourceBody());
    body.put("id", record.getSpecId());
    body.put("href", buildHref(record));
    body.put("specKey", record.getSpecKey());
    body.put("draftId", record.getDraftId());
    if (record.getVersion() != null) {
      body.put("version", record.getVersion());
    }
    body.put("lifecycleStatus", record.getLifecycleStatus().name());
    putNaasAttributes(body, record);
    if (record.getCreatedAt() != null) {
      body.put("creationDate", record.getCreatedAt().toString());
    }
    if (record.getUpdatedAt() != null) {
      body.put("lastUpdate", record.getUpdatedAt().toString());
    }
    Instant statusChangedAt =
        record.getLifecycleStatus() == SpecificationLifecycleStatus.RETIRED
                && record.getRetiredAt() != null
            ? record.getRetiredAt()
            : record.getActivatedAt();
    if (statusChangedAt != null) {
      body.put("statusChangeDate", statusChangedAt.toString());
    }
    body.set("_links", buildResourceLinks(record));
    return body;
  }

  /**
   * The NaaS attributes every representation of a definition carries (specification section 3.19).
   * They come from the columns and override what the stored body holds. The publication state is
   * computed: until the publication change stores items, no definition has one, so it is {@code
   * internal}.
   */
  private static void putNaasAttributes(ObjectNode body, IntentSpecificationRecord record) {
    if (record.getNaasId() != null) {
      body.put(NaasAttributeNames.NAAS_ID, record.getNaasId());
    }
    if (record.getNaasMajorVersion() != null) {
      body.put(NaasAttributeNames.NAAS_MAJOR_VERSION, record.getNaasMajorVersion());
    }
    if (record.getNaasLifecycleStatus() != null) {
      body.put(NaasAttributeNames.NAAS_LIFECYCLE_STATUS, record.getNaasLifecycleStatus());
    }
    body.put(
        NaasAttributeNames.NAAS_PUBLICATION_STATE,
        IntentSpecificationService.PUBLICATION_STATE_INTERNAL);
  }

  private ObjectNode toVersionedResponse(IntentSpecificationRecord record) {
    ObjectNode body = toResponse(record);
    if (record.getLifecycleStatus() != SpecificationLifecycleStatus.DRAFT
        && record.getVersion() != null) {
      body.put(
          "href",
          SPECIFICATION_BASE_ROUTE + "/" + record.getSpecId() + "?version=" + record.getVersion());
    }
    return body;
  }

  private ObjectNode toDraftRouteResponse(IntentSpecificationRecord record) {
    ObjectNode body = toResponse(record);
    if (record.getLifecycleStatus() != SpecificationLifecycleStatus.DRAFT
        && record.getVersion() != null) {
      body.put(
          "href",
          SPECIFICATION_BASE_ROUTE + "/" + record.getSpecId() + "?version=" + record.getVersion());
    }
    return body;
  }

  private ObjectNode toListResponse(IntentSpecificationRecord record, Set<String> projection) {
    ObjectNode response = objectMapper.createObjectNode();
    ObjectNode full = toResponse(record);
    full.set("_links", buildResourceLinks(record));

    for (String field : projection) {
      if (full.has(field)) {
        response.set(field, full.get(field).deepCopy());
      }
    }
    return response;
  }

  private ObjectNode parseBody(String resourceBody) {
    try {
      JsonNode node = objectMapper.readTree(resourceBody);
      if (!node.isObject()) {
        throw new IllegalStateException("stored body is not a JSON object");
      }
      return (ObjectNode) node;
    } catch (Exception exception) {
      throw new InternalFaultException("Stored specification payload is invalid", exception);
    }
  }

  private String buildHref(IntentSpecificationRecord record) {
    if (record.getDraftId() != null
        && record.getLifecycleStatus() == SpecificationLifecycleStatus.DRAFT) {
      return SPECIFICATION_BASE_ROUTE + "/draft/" + record.getDraftId();
    }
    return officialRoute(record);
  }

  /** The address of an official version: its id route, with {@code ?version} when it has one. */
  private static String officialRoute(IntentSpecificationRecord record) {
    return SPECIFICATION_BASE_ROUTE
        + "/"
        + record.getSpecId()
        + (record.getVersion() != null ? "?version=" + record.getVersion() : "");
  }

  /**
   * The links of a definition, the same on every route and in the list (ID-AC-102): a DRAFT offers
   * its five on its draft route; an official version offers {@code self} with its version, {@code
   * collection} and {@code provenance}, and an ACTIVE one also {@code retire} and {@code
   * createNewVersion}.
   */
  private ObjectNode buildResourceLinks(IntentSpecificationRecord record) {
    ObjectNode links = objectMapper.createObjectNode();
    String draftHref = SPECIFICATION_BASE_ROUTE + "/draft/" + record.getDraftId();
    if (record.getLifecycleStatus() == SpecificationLifecycleStatus.DRAFT) {
      links.set("self", linkNode("GET", draftHref));
      links.set("patch", linkNode("PATCH", draftHref));
      links.set("replace", linkNode("PUT", draftHref));
      links.set("delete", linkNode("DELETE", draftHref));
      links.set("activate", linkNode("PATCH", draftHref));
      return links;
    }
    links.set("self", linkNode("GET", officialRoute(record)));
    links.set("collection", linkNode("GET", SPECIFICATION_BASE_ROUTE));
    links.set("provenance", linkNode("GET", draftHref));
    if (record.getLifecycleStatus() == SpecificationLifecycleStatus.ACTIVE) {
      links.set("retire", linkNode("DELETE", SPECIFICATION_BASE_ROUTE + "/" + record.getSpecId()));
      links.set("createNewVersion", linkNode("POST", SPECIFICATION_BASE_ROUTE));
    }
    return links;
  }

  private SpecificationLifecycleStatus parseLifecycleStatus(String lifecycleStatus) {
    try {
      return SpecificationLifecycleStatus.valueOf(lifecycleStatus.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException exception) {
      throw new ServiceException("Unsupported lifecycleStatus filter: " + lifecycleStatus);
    }
  }

  private Set<String> resolveProjection(String fields, Set<String> defaultFields) {
    if (!StringUtils.hasText(fields)) {
      return defaultFields;
    }
    Set<String> projection = new LinkedHashSet<>();
    Arrays.stream(fields.split(","))
        .map(String::trim)
        .filter(value -> !value.isBlank())
        .forEach(projection::add);
    if (projection.isEmpty()) {
      return defaultFields;
    }
    return projection;
  }

  private ObjectNode linkNode(String method, String href) {
    ObjectNode link = objectMapper.createObjectNode();
    link.put("method", method);
    link.put("href", href);
    return link;
  }
}

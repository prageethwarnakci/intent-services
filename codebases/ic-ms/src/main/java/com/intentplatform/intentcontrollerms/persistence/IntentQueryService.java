package com.intentplatform.intentcontrollerms.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.error.ResourceNotFoundException;
import com.intentplatform.intentcontrollerms.error.ServiceException;
import com.intentplatform.intentcontrollerms.error.ValidationFailedException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class IntentQueryService {

  /**
   * {@code remainingSeconds} is the whole seconds a cached entry has left, or null for an answer
   * from the source of truth (the caller then uses the full configured cache time).
   */
  public record IntentGetResult(
      ObjectNode body, String etag, String lastModified, Long remainingSeconds) {}

  public record IntentListResult(
      List<ObjectNode> items, long totalCount, String etag, Long remainingSeconds) {}

  private static final int MAX_LIST_WINDOW = 5000;

  private final IntentRecordRepository intentRepository;
  private final IntentReadCache cache;
  private final ObjectMapper objectMapper;
  private final IcMsMetricsService metricsService;

  public IntentQueryService(
      IntentRecordRepository intentRepository,
      IntentReadCache cache,
      ObjectMapper objectMapper,
      IcMsMetricsService metricsService) {
    this.intentRepository = intentRepository;
    this.cache = cache;
    this.objectMapper = objectMapper;
    this.metricsService = metricsService;
  }

  public IntentGetResult getIntent(String id, String fields, boolean bypassCache) {
    String cacheKey = IntentReadCache.intentKey(id);
    if (!bypassCache) {
      Optional<IntentReadCache.CachedObject> cached = cache.getObject(cacheKey);
      if (cached.isPresent()) {
        metricsService.recordCacheHit();
        // The entry holds the full item; the projection is applied after the read.
        return new IntentGetResult(
            applyFieldsProjection(cached.get().body(), fields),
            cached.get().etag(),
            cached.get().lastModified(),
            cached.get().remainingSeconds());
      }
      metricsService.recordCacheMiss();
    }

    IntentRecord record =
        intentRepository
            .findById(id)
            .orElseThrow(
                () -> {
                  if (bypassCache) {
                    // The source has nothing: a stale entry must not outlive this answer.
                    cache.evictObject(cacheKey);
                  }
                  return new ResourceNotFoundException(
                      "INTENT_NOT_FOUND", "Intent " + id + " was not found.");
                });

    ObjectNode full = overlayCanonicalState(parse(record.getResourceBody()), record);
    String lastModified = formatInstant(record.getUpdatedAt());
    cache.putObject(
        cacheKey, new IntentReadCache.CachedObject(full, record.getEtag(), lastModified));
    return new IntentGetResult(
        applyFieldsProjection(full, fields), record.getEtag(), lastModified, null);
  }

  public IntentListResult listIntents(
      int offset,
      int limit,
      String lifecycleStatus,
      String version,
      String intentSpecificationId,
      String fields,
      boolean bypassCache) {
    if (offset < 0) {
      throw new ValidationFailedException("OFFSET_INVALID", "offset must be zero or greater.");
    }
    if (limit <= 0) {
      throw new ValidationFailedException("LIMIT_INVALID", "limit must be greater than zero.");
    }
    if (limit > MAX_LIST_WINDOW || offset > MAX_LIST_WINDOW - limit) {
      throw new ValidationFailedException(
          "WINDOW_INVALID", "offset + limit must not exceed " + MAX_LIST_WINDOW + " combined");
    }

    IntentLifecycleStatus statusFilter = parseLifecycleStatus(lifecycleStatus);
    String cacheKey =
        IntentReadCache.intentListKey(
            "offset="
                + offset
                + ":limit="
                + limit
                + ":lifecycleStatus="
                + keyLifecycleStatus(statusFilter)
                + ":version="
                + keyVersion(version)
                + ":specId="
                + intentSpecificationId
                + ":fields="
                + fields);

    if (!bypassCache) {
      Optional<IntentReadCache.CachedList> cached = cache.getList(cacheKey);
      if (cached.isPresent()) {
        List<ObjectNode> items = toItems(cached.get().body());
        return new IntentListResult(
            items, cached.get().total(), cached.get().etag(), cached.get().remainingSeconds());
      }
    }

    Specification<IntentRecord> specification =
        buildSpecification(statusFilter, version, intentSpecificationId);
    RecordWindow window = fetchPage(specification, offset, limit);

    List<ObjectNode> items =
        window.records().stream()
            .map(
                record ->
                    applyFieldsProjection(
                        overlayCanonicalState(parse(record.getResourceBody()), record), fields))
            .collect(Collectors.toList());

    String etag = listEtag(statusFilter, window.total());
    cache.putList(
        cacheKey,
        new IntentReadCache.CachedList(objectMapper.valueToTree(items), window.total(), etag));
    return new IntentListResult(items, window.total(), etag, null);
  }

  /**
   * Key inputs where equal values give equal results: the status ignores letter case and
   * surrounding blanks, and a blank version is the same as none (the query ignores it). A non-blank
   * version is used as sent, because the query matches it exactly.
   */
  private static String keyLifecycleStatus(IntentLifecycleStatus lifecycleStatus) {
    return lifecycleStatus == null ? "" : lifecycleStatus.externalValue().toUpperCase(Locale.ROOT);
  }

  /** An unknown status is a client error, rejected before the cache or the database is touched. */
  private static IntentLifecycleStatus parseLifecycleStatus(String lifecycleStatus) {
    if (lifecycleStatus == null || lifecycleStatus.isBlank()) {
      return null;
    }
    String trimmed = lifecycleStatus.trim();
    try {
      return IntentLifecycleStatus.fromExternalValue(trimmed);
    } catch (IllegalArgumentException e) {
      throw new ServiceException("Unsupported lifecycleStatus filter: " + trimmed);
    }
  }

  private static String keyVersion(String version) {
    return version == null || version.isBlank() ? "" : version;
  }

  /**
   * {@link PageRequest} only supports page-aligned offsets (page number * page size). When the
   * requested {@code offset} doesn't fall on a page boundary for {@code limit}, fetch the smallest
   * page-aligned window that contains the requested range and trim it in memory, rather than
   * silently rounding the offset down to the enclosing page as {@code PageRequest.of(offset /
   * limit, limit)} does. Callers must have enforced {@code offset + limit <= MAX_LIST_WINDOW}
   * ({@code listIntents} does), so the sum cannot overflow.
   *
   * <p>The total is carried beside the records rather than inside a {@link Page}, because a {@code
   * PageImpl} lowers its total to {@code offset + content size} for a partial last window.
   */
  private RecordWindow fetchPage(Specification<IntentRecord> specification, int offset, int limit) {
    if (offset % limit == 0) {
      Page<IntentRecord> page =
          intentRepository.findAll(specification, PageRequest.of(offset / limit, limit));
      return new RecordWindow(page.getContent(), page.getTotalElements());
    }
    Page<IntentRecord> windowed =
        intentRepository.findAll(specification, PageRequest.of(0, offset + limit));
    List<IntentRecord> content = windowed.getContent();
    List<IntentRecord> requestedWindow =
        offset >= content.size()
            ? List.of()
            : content.subList(offset, Math.min(offset + limit, content.size()));
    return new RecordWindow(requestedWindow, windowed.getTotalElements());
  }

  /** The records of the requested window and the total number of matching records. */
  private record RecordWindow(List<IntentRecord> records, long total) {}

  private Specification<IntentRecord> buildSpecification(
      IntentLifecycleStatus lifecycleStatus, String version, String intentSpecificationId) {
    return (root, query, builder) -> {
      List<jakarta.persistence.criteria.Predicate> predicates = new ArrayList<>();
      if (lifecycleStatus != null) {
        predicates.add(builder.equal(root.get("lifecycleStatus"), lifecycleStatus));
      }
      if (version != null && !version.isBlank()) {
        predicates.add(builder.equal(root.get("projectedVersion"), version));
      }
      if (intentSpecificationId != null && !intentSpecificationId.isBlank()) {
        predicates.add(builder.equal(root.get("intentSpecificationId"), intentSpecificationId));
      }
      return builder.and(predicates.toArray(new jakarta.persistence.criteria.Predicate[0]));
    };
  }

  private String listEtag(IntentLifecycleStatus statusFilter, long totalElements) {
    String scope =
        statusFilter == null ? "all" : statusFilter.externalValue().toLowerCase(Locale.ROOT);
    return "intent-list-" + scope + "-v" + totalElements;
  }

  /**
   * CR-009: {@code record.getResourceBody()} is a stored snapshot that most write paths don't keep
   * in sync with the normalized lifecycle columns -- {@link IntentProjectionService} updates {@code
   * lifecycleStatus}/{@code statusReason}/{@code statusChangeDate} on the entity for every event
   * but only patches {@code resourceBody}'s {@code version} field for {@code ACTIVE} transitions,
   * and termination doesn't touch {@code resourceBody} at all. Rather than track down and fix every
   * write path that can drift (and every future one), treat the normalized entity columns as the
   * single source of truth for these fields and overlay them onto the parsed body on every read, so
   * a stale {@code resourceBody} can never surface a stale response.
   */
  private ObjectNode overlayCanonicalState(ObjectNode body, IntentRecord record) {
    body.put("lifecycleStatus", record.getLifecycleStatus().externalValue());
    if (record.getStatusReason() != null) {
      body.put("statusReason", record.getStatusReason());
    } else {
      body.remove("statusReason");
    }
    if (record.getStatusChangeDate() != null) {
      body.put("statusChangeDate", record.getStatusChangeDate().toString());
    }
    if (record.getProjectedVersion() != null) {
      body.put("version", record.getProjectedVersion());
    }
    return body;
  }

  private ObjectNode applyFieldsProjection(ObjectNode body, String fields) {
    if (fields == null || fields.isBlank()) {
      return body;
    }
    Set<String> allowed =
        Arrays.stream(fields.split(",")).map(String::trim).collect(Collectors.toSet());
    ObjectNode projected = objectMapper.createObjectNode();
    Iterator<String> fieldNames = body.fieldNames();
    while (fieldNames.hasNext()) {
      String fieldName = fieldNames.next();
      if (allowed.contains(fieldName)) {
        projected.set(fieldName, body.get(fieldName));
      }
    }
    return projected;
  }

  private ObjectNode parse(String json) {
    try {
      return (ObjectNode) objectMapper.readTree(json);
    } catch (Exception exception) {
      throw new ServiceException("Unable to read persisted Intent resource");
    }
  }

  private List<ObjectNode> toItems(ArrayNode array) {
    List<ObjectNode> items = new ArrayList<>();
    array.forEach(node -> items.add((ObjectNode) node));
    return items;
  }

  private String formatInstant(java.time.Instant instant) {
    return java.time.format.DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'")
        .withZone(java.time.ZoneOffset.UTC)
        .format(instant);
  }
}

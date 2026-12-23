package com.intentplatform.intentcontrollerms.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.error.ResourceNotFoundException;
import com.intentplatform.intentcontrollerms.error.ServiceException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read-only {@code IntentReport} list/retrieve, per ic-ms/ic_ms_specification.md sections 10-11.
 * Curated report facts are carried inside {@code expression.expressionValue} (design brief section
 * 13); {@link IntentProjectionService#recordAssuranceReport} is the producer that wires {@code
 * IntentAssuranceEvent} facts into {@link IntentReportRecord#getReportBody()}. {@code name} below
 * remains a fixed placeholder rather than a curated value -- the design brief's default report
 * areas don't include a report title/name field to derive it from.
 */
@Service
@Transactional(readOnly = true)
public class IntentReportQueryService {

  private static final String ROUTE_PREFIX = "/intentManagement/v5/intent";

  /** {@code remainingSeconds} as for {@link IntentQueryService.IntentGetResult}. */
  public record IntentReportGetResult(
      ObjectNode body, String etag, String lastModified, Long remainingSeconds) {}

  public record IntentReportListResult(
      List<ObjectNode> items, long totalCount, String etag, Long remainingSeconds) {}

  private final IntentRecordRepository intentRepository;
  private final IntentReportRecordRepository reportRepository;
  private final IntentReadCache cache;
  private final ObjectMapper objectMapper;

  public IntentReportQueryService(
      IntentRecordRepository intentRepository,
      IntentReportRecordRepository reportRepository,
      IntentReadCache cache,
      ObjectMapper objectMapper) {
    this.intentRepository = intentRepository;
    this.reportRepository = reportRepository;
    this.cache = cache;
    this.objectMapper = objectMapper;
  }

  public IntentReportListResult listReports(String intentId, String fields, boolean bypassCache) {
    String cacheKey = IntentReadCache.reportListKey(intentId, fields);
    requireIntentExists(intentId, bypassCache ? () -> cache.evictList(cacheKey) : () -> {});
    if (!bypassCache) {
      Optional<IntentReadCache.CachedList> cached = cache.getList(cacheKey);
      if (cached.isPresent()) {
        List<ObjectNode> items = toItems(cached.get().body());
        return new IntentReportListResult(
            items, items.size(), cached.get().etag(), cached.get().remainingSeconds());
      }
    }

    List<ObjectNode> items =
        reportRepository.findByIntentIdOrderByCreatedAtDesc(intentId).stream()
            .map(record -> applyFieldsProjection(toResponse(intentId, record, false), fields))
            .collect(Collectors.toList());

    String etag = "intent-report-list-" + intentId + "-v" + items.size();
    cache.putList(
        cacheKey,
        new IntentReadCache.CachedList(objectMapper.valueToTree(items), items.size(), etag));
    return new IntentReportListResult(items, items.size(), etag, null);
  }

  public IntentReportGetResult getReport(
      String intentId, String reportId, String fields, boolean bypassCache) {
    String cacheKey = IntentReadCache.reportKey(intentId, reportId);
    requireIntentExists(intentId, bypassCache ? () -> cache.evictObject(cacheKey) : () -> {});
    if (!bypassCache) {
      Optional<IntentReadCache.CachedObject> cached = cache.getObject(cacheKey);
      if (cached.isPresent()) {
        // The entry holds the full report; the projection is applied after the read.
        return new IntentReportGetResult(
            applyFieldsProjection(cached.get().body(), fields),
            cached.get().etag(),
            cached.get().lastModified(),
            cached.get().remainingSeconds());
      }
    }

    IntentReportRecord record =
        reportRepository
            .findById(reportId)
            .filter(candidate -> candidate.getIntentId().equals(intentId))
            .orElseThrow(
                () -> {
                  if (bypassCache) {
                    // The source has nothing: a stale entry must not outlive this answer.
                    cache.evictObject(cacheKey);
                  }
                  return new ResourceNotFoundException(
                      "INTENT_REPORT_NOT_FOUND",
                      "IntentReport " + reportId + " was not found for Intent " + intentId + ".");
                });

    ObjectNode full = toResponse(intentId, record, true);
    String lastModified = formatInstant(record.getCreatedAt());
    String etag = "intent-report-" + reportId + "-v1";
    cache.putObject(cacheKey, new IntentReadCache.CachedObject(full, etag, lastModified));
    return new IntentReportGetResult(applyFieldsProjection(full, fields), etag, lastModified, null);
  }

  /**
   * Fails with not found when the Intent is unknown; {@code whenMissing} first removes the entry a
   * {@code no-cache} read would otherwise leave behind (the source has nothing, so none may stay).
   */
  private void requireIntentExists(String intentId, Runnable whenMissing) {
    if (!intentRepository.existsById(intentId)) {
      whenMissing.run();
      throw new ResourceNotFoundException(
          "INTENT_NOT_FOUND", "Intent " + intentId + " was not found.");
    }
  }

  private ObjectNode toResponse(
      String intentId, IntentReportRecord record, boolean includeListLink) {
    String href = ROUTE_PREFIX + "/" + intentId + "/intentReport/" + record.getId();

    ObjectNode body = objectMapper.createObjectNode();
    body.put("id", record.getId());
    body.put("href", href);
    body.put("creationDate", record.getCreatedAt().toString());
    body.put("name", "Intent Report");

    ObjectNode intentRef = objectMapper.createObjectNode();
    intentRef.put("id", intentId);
    intentRef.put("href", ROUTE_PREFIX + "/" + intentId);
    body.set("intent", intentRef);

    ObjectNode expression = objectMapper.createObjectNode();
    expression.put("@type", "JsonLdExpression");
    expression.put("@baseType", "Expression");
    expression.set("expressionValue", parseReportBody(record.getReportBody()));
    body.set("expression", expression);

    body.put("@type", "IntentReport");
    body.put("@baseType", "Entity");
    body.set("_links", buildLinks(intentId, href, includeListLink));
    return body;
  }

  private ObjectNode buildLinks(String intentId, String href, boolean includeListLink) {
    ObjectNode links = objectMapper.createObjectNode();
    links.set("self", linkNode(href));
    links.set("intent", linkNode(ROUTE_PREFIX + "/" + intentId));
    if (includeListLink) {
      links.set("list", linkNode(ROUTE_PREFIX + "/" + intentId + "/intentReport"));
    }
    return links;
  }

  private ObjectNode linkNode(String href) {
    ObjectNode link = objectMapper.createObjectNode();
    link.put("href", href);
    return link;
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

  private ObjectNode parseReportBody(String reportBody) {
    try {
      return (ObjectNode) objectMapper.readTree(reportBody);
    } catch (Exception exception) {
      throw new ServiceException("Unable to read persisted IntentReport resource");
    }
  }

  private List<ObjectNode> toItems(ArrayNode array) {
    List<ObjectNode> items = new ArrayList<>();
    array.forEach(node -> items.add((ObjectNode) node));
    return items;
  }

  private String formatInstant(Instant instant) {
    return DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'")
        .withZone(ZoneOffset.UTC)
        .format(instant);
  }
}

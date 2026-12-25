package com.intentplatform.intentcontrollerms.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.config.ReadCacheProperties;
import com.intentplatform.intentcontrollerms.persistence.IntentReportQueryService;
import com.intentplatform.intentcontrollerms.persistence.IntentReportQueryService.IntentReportGetResult;
import com.intentplatform.intentcontrollerms.persistence.IntentReportQueryService.IntentReportListResult;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only {@code IntentReport} list/retrieve, per ic-ms/ic_ms_specification.md sections 10-11.
 * There is no external consumer delete route by design (section 11.4-11.6): {@code IntentReport} is
 * a curated audit/history projection, and ordinary consumers may only list and retrieve it.
 */
@RestController
@RequestMapping("/intentManagement/v5/intent/{intentId}/intentReport")
public class IntentReportController {

  private final IntentReportQueryService queryService;
  private final ReadCacheProperties cacheProperties;

  public IntentReportController(
      IntentReportQueryService queryService, ReadCacheProperties cacheProperties) {
    this.queryService = queryService;
    this.cacheProperties = cacheProperties;
  }

  @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<List<ObjectNode>> listReports(
      @PathVariable String intentId,
      @RequestParam(required = false) String fields,
      @RequestHeader(value = HttpHeaders.CACHE_CONTROL, required = false) String cacheControl) {
    boolean bypassCache = isNoCache(cacheControl);
    IntentReportListResult result = queryService.listReports(intentId, fields, bypassCache);

    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "false")
        .header("X-Total-Count", String.valueOf(result.totalCount()))
        .header("X-Result-Count", String.valueOf(result.items().size()))
        .header(
            HttpHeaders.CACHE_CONTROL,
            CacheControlHeaders.privateMaxAge(
                result.remainingSeconds(), cacheProperties.listTtlSeconds()))
        .eTag(result.etag())
        .body(result.items());
  }

  @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<ObjectNode> retrieveReport(
      @PathVariable String intentId,
      @PathVariable String id,
      @RequestParam(required = false) String fields,
      @RequestHeader(value = HttpHeaders.CACHE_CONTROL, required = false) String cacheControl) {
    boolean bypassCache = isNoCache(cacheControl);
    IntentReportGetResult result = queryService.getReport(intentId, id, fields, bypassCache);

    ResponseEntity.BodyBuilder builder =
        ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
            .header("X-Platform-Extension", "false")
            .header(
                HttpHeaders.CONTENT_LOCATION,
                "/intentManagement/v5/intent/" + intentId + "/intentReport/" + id)
            .header(
                HttpHeaders.CACHE_CONTROL,
                CacheControlHeaders.privateMaxAge(
                    result.remainingSeconds(), cacheProperties.singleResourceTtlSeconds()))
            .eTag(result.etag());
    if (result.lastModified() != null) {
      builder = builder.header(HttpHeaders.LAST_MODIFIED, result.lastModified());
    }
    return builder.body(result.body());
  }

  private boolean isNoCache(String cacheControl) {
    return cacheControl != null && cacheControl.toLowerCase().contains("no-cache");
  }
}

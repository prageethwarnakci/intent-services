package com.intentplatform.intentcontrollerms.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.config.ReadCacheProperties;
import com.intentplatform.intentcontrollerms.persistence.IntentCacheRefresher;
import com.intentplatform.intentcontrollerms.persistence.IntentLifecycleService;
import com.intentplatform.intentcontrollerms.persistence.IntentLifecycleService.LifecycleResult;
import com.intentplatform.intentcontrollerms.persistence.IntentQueryService;
import com.intentplatform.intentcontrollerms.persistence.IntentQueryService.IntentGetResult;
import com.intentplatform.intentcontrollerms.persistence.IntentQueryService.IntentListResult;
import com.intentplatform.intentcontrollerms.persistence.IntentSubmissionService;
import java.net.URI;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
@RequestMapping("/intentManagement/v5/intent")
public class IntentController {

  private static final DateTimeFormatter HTTP_DATE =
      DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'").withZone(ZoneOffset.UTC);

  private final IntentSubmissionService submissionService;
  private final IntentQueryService queryService;
  private final IntentLifecycleService lifecycleService;
  private final IntentCacheRefresher cacheRefresher;
  private final ReadCacheProperties cacheProperties;

  public IntentController(
      IntentSubmissionService submissionService,
      IntentQueryService queryService,
      IntentLifecycleService lifecycleService,
      IntentCacheRefresher cacheRefresher,
      ReadCacheProperties cacheProperties) {
    this.submissionService = submissionService;
    this.queryService = queryService;
    this.lifecycleService = lifecycleService;
    this.cacheRefresher = cacheRefresher;
    this.cacheProperties = cacheProperties;
  }

  @PostMapping(
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<ObjectNode> createIntent(@RequestBody ObjectNode request) {
    ObjectNode responseBody = submissionService.createIntent(request);
    boolean submitted = responseBody.path("submit").asBoolean(true);
    if (submitted) {
      // The write has committed: refresh the entry and remove the intent lists before answering.
      cacheRefresher.refreshAfterLifecycleMoment(responseBody.path("id").asText());
    }

    ResponseEntity.BodyBuilder builder =
        ResponseEntity.status(HttpStatus.CREATED)
            .location(URI.create(responseBody.path("href").asText()))
            .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
            .header("X-Platform-Extension", "true")
            .eTag("intent-" + responseBody.path("id").asText() + "-v1");

    if (submitted) {
      builder = builder.header(HttpHeaders.LAST_MODIFIED, HTTP_DATE.format(Instant.now()));
    }

    return builder.body(responseBody);
  }

  @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<List<ObjectNode>> listIntents(
      @RequestParam(defaultValue = "0") int offset,
      @RequestParam(defaultValue = "20") int limit,
      @RequestParam(required = false) String lifecycleStatus,
      @RequestParam(required = false) String version,
      @RequestParam(name = "intentSpecification.id", required = false) String intentSpecificationId,
      @RequestParam(required = false) String fields,
      @RequestHeader(value = HttpHeaders.CACHE_CONTROL, required = false) String cacheControl) {
    boolean bypassCache = isNoCache(cacheControl);
    IntentListResult result =
        queryService.listIntents(
            offset, limit, lifecycleStatus, version, intentSpecificationId, fields, bypassCache);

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
  public ResponseEntity<ObjectNode> retrieveIntent(
      @PathVariable String id,
      @RequestParam(required = false) String fields,
      @RequestHeader(value = HttpHeaders.CACHE_CONTROL, required = false) String cacheControl) {
    boolean bypassCache = isNoCache(cacheControl);
    IntentGetResult result = queryService.getIntent(id, fields, bypassCache);

    ResponseEntity.BodyBuilder builder =
        ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
            .header("X-Platform-Extension", "false")
            .header(HttpHeaders.CONTENT_LOCATION, "/intentManagement/v5/intent/" + id)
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

  @PutMapping(
      value = "/{id}",
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<ObjectNode> replaceIntent(
      @PathVariable String id,
      @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
      @RequestBody ObjectNode request) {
    LifecycleResult result = lifecycleService.replaceIntent(id, ifMatch, request);
    ObjectNode responseBody = result.body();
    boolean submitted = responseBody.path("submit").asBoolean(false);
    if (submitted) {
      cacheRefresher.refreshAfterLifecycleMoment(id);
    }

    ResponseEntity.BodyBuilder builder =
        ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
            .header("X-Platform-Extension", "true")
            .header(HttpHeaders.CONTENT_LOCATION, responseBody.path("href").asText())
            .eTag(result.etag());

    if (submitted) {
      builder = builder.header(HttpHeaders.LAST_MODIFIED, HTTP_DATE.format(Instant.now()));
    }

    return builder.body(responseBody);
  }

  @PatchMapping(
      value = "/{id}",
      consumes = "application/merge-patch+json",
      produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<ObjectNode> patchIntent(
      @PathVariable String id,
      @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
      @RequestBody ObjectNode patchDocument) {
    LifecycleResult result = lifecycleService.patchIntent(id, ifMatch, patchDocument);
    ObjectNode responseBody = result.body();
    boolean submitted = responseBody.path("submit").asBoolean(false);
    if (submitted) {
      cacheRefresher.refreshAfterLifecycleMoment(id);
    }

    ResponseEntity.BodyBuilder builder =
        ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
            .header("X-Platform-Extension", "true")
            .header(HttpHeaders.CONTENT_LOCATION, responseBody.path("href").asText())
            .eTag(result.etag());

    if (submitted) {
      builder = builder.header(HttpHeaders.LAST_MODIFIED, HTTP_DATE.format(Instant.now()));
    }

    return builder.body(responseBody);
  }

  @DeleteMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<ObjectNode> terminateIntent(
      @PathVariable String id,
      @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
    LifecycleResult result = lifecycleService.terminateIntent(id, ifMatch);
    ObjectNode responseBody = result.body();
    cacheRefresher.refreshAfterLifecycleMoment(id);

    return ResponseEntity.status(HttpStatus.ACCEPTED)
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "true")
        .location(URI.create(responseBody.path("href").asText()))
        .eTag(result.etag())
        .body(responseBody);
  }

  private boolean isNoCache(String cacheControl) {
    return cacheControl != null && cacheControl.toLowerCase().contains("no-cache");
  }
}

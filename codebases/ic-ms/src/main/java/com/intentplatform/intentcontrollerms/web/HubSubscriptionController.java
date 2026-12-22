package com.intentplatform.intentcontrollerms.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.persistence.EventSubscriptionRouteFamily;
import com.intentplatform.intentcontrollerms.persistence.HubSubscriptionService;
import com.intentplatform.intentcontrollerms.persistence.HubSubscriptionService.HubCaller;
import com.intentplatform.intentcontrollerms.persistence.HubSubscriptionService.SubscriptionResult;
import com.intentplatform.intentcontrollerms.security.UsableSubject;
import java.net.URI;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Hub subscription create/retrieve/delete across both route families defined in
 * ic-ms/ic_ms_specification.md sections 12-14: the strict TMF route ({@code /hub}) and the
 * domain-scoped platform extension ({@code /intent/hub}).
 */
@RestController
public class HubSubscriptionController {

  private final HubSubscriptionService subscriptionService;

  public HubSubscriptionController(HubSubscriptionService subscriptionService) {
    this.subscriptionService = subscriptionService;
  }

  @PostMapping(
      value = "/intentManagement/v5/hub",
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<ObjectNode> createStrictSubscription(
      @RequestBody ObjectNode request, Authentication authentication) {
    return created(
        subscriptionService.createSubscription(
            request, EventSubscriptionRouteFamily.STRICT_HUB, subjectOf(authentication)),
        false);
  }

  @DeleteMapping("/intentManagement/v5/hub/{id}")
  public ResponseEntity<Void> deleteStrictSubscription(
      @PathVariable String id,
      @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
      Authentication authentication) {
    subscriptionService.deleteSubscription(id, ifMatch, callerOf(authentication));
    return ResponseEntity.noContent()
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "false")
        .build();
  }

  @PostMapping(
      value = "/intentManagement/v5/intent/hub",
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<ObjectNode> createDomainSubscription(
      @RequestBody ObjectNode request, Authentication authentication) {
    return created(
        subscriptionService.createSubscription(
            request, EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB, subjectOf(authentication)),
        true);
  }

  @GetMapping(
      value = "/intentManagement/v5/intent/hub/{id}",
      produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<ObjectNode> retrieveDomainSubscription(
      @PathVariable String id, Authentication authentication) {
    SubscriptionResult result =
        subscriptionService.retrieveSubscription(id, callerOf(authentication));
    return ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "true")
        .header(HttpHeaders.CACHE_CONTROL, "private, max-age=300")
        .eTag(result.etag())
        .body(result.body());
  }

  @DeleteMapping("/intentManagement/v5/intent/hub/{id}")
  public ResponseEntity<Void> deleteDomainSubscription(
      @PathVariable String id,
      @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
      Authentication authentication) {
    subscriptionService.deleteSubscription(id, ifMatch, callerOf(authentication));
    return ResponseEntity.noContent()
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", "true")
        .build();
  }

  /**
   * The token {@code sub} when it is a usable string; null otherwise (absent, blank, non-string).
   */
  private static String subjectOf(Authentication authentication) {
    if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt) {
      Object subject = jwt.getClaims().get("sub");
      if (subject instanceof String text && UsableSubject.isUsable(text)) {
        return text;
      }
    }
    return null;
  }

  private static HubCaller callerOf(Authentication authentication) {
    boolean devops =
        authentication != null
            && authentication.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_DEVOPS".equals(authority.getAuthority()));
    return new HubCaller(subjectOf(authentication), devops);
  }

  private ResponseEntity<ObjectNode> created(SubscriptionResult result, boolean platformExtension) {
    String href = result.body().path("_links").path("self").path("href").asText();
    return ResponseEntity.status(HttpStatus.CREATED)
        .location(URI.create(href))
        .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
        .header("X-Platform-Extension", String.valueOf(platformExtension))
        .eTag(result.etag())
        .body(result.body());
  }
}

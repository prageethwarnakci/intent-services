package com.intentplatform.intentcontrollerms.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.error.PreconditionFailedException;
import com.intentplatform.intentcontrollerms.error.PreconditionRequiredException;
import com.intentplatform.intentcontrollerms.error.ResourceNotFoundException;
import com.intentplatform.intentcontrollerms.error.ServiceException;
import com.intentplatform.intentcontrollerms.security.UsableSubject;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Hub subscription create/retrieve/delete for both the strict TMF route family ({@code
 * /intentManagement/v5/hub}) and the domain-scoped platform extension ({@code
 * /intentManagement/v5/intent/hub}), per ic-ms/ic_ms_specification.md sections 12-14. Both route
 * families share the same underlying subscription store; only the response {@code href}/{@code
 * X-Platform-Extension} projection differs.
 */
@Service
@Transactional
public class HubSubscriptionService {

  private static final String STRICT_ROUTE = "/intentManagement/v5/hub";
  private static final String DOMAIN_ROUTE = "/intentManagement/v5/intent/hub";

  private static final List<String> SUPPORTED_EVENT_TYPES =
      List.of(
          "IntentCreateEvent",
          "IntentAttributeValueChangeEvent",
          "IntentStatusChangeEvent",
          "IntentDeleteEvent",
          "IntentReportCreateEvent",
          "IntentReportAttributeValueChangeEvent",
          "IntentReportDeleteEvent");

  private final EventSubscriptionRecordRepository repository;
  private final ObjectMapper objectMapper;
  private final CallbackUrlValidator callbackUrlValidator;

  public HubSubscriptionService(
      EventSubscriptionRecordRepository repository,
      ObjectMapper objectMapper,
      CallbackUrlValidator callbackUrlValidator) {
    this.repository = repository;
    this.objectMapper = objectMapper;
    this.callbackUrlValidator = callbackUrlValidator;
  }

  public record SubscriptionResult(ObjectNode body, String etag) {}

  /**
   * The authenticated caller as the owner check sees it: the token {@code sub} (every authenticated
   * token carries one) and whether the caller holds DEVOPS.
   */
  public record HubCaller(String subject, boolean devops) {}

  public SubscriptionResult createSubscription(
      ObjectNode request, EventSubscriptionRouteFamily routeFamily, String ownerSubject) {
    if (!isUsableSubject(ownerSubject)) {
      throw new IllegalStateException("Hub subscription owner is required");
    }
    validateCreateRequest(request);

    String subscriptionId = buildSubscriptionId();
    EventSubscriptionRecord record =
        new EventSubscriptionRecord(
            subscriptionId,
            request.path("callback").asText().trim(),
            request.path("query").asText("").trim(),
            routeFamily,
            ownerSubject);
    repository.save(record);
    return new SubscriptionResult(toResponse(record, routeFamily), record.getEtag());
  }

  public SubscriptionResult retrieveSubscription(String subscriptionId, HubCaller caller) {
    EventSubscriptionRecord record = requireVisibleSubscription(subscriptionId, caller);
    return new SubscriptionResult(
        toResponse(record, EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB), record.getEtag());
  }

  public void deleteSubscription(String subscriptionId, String ifMatch, HubCaller caller) {
    EventSubscriptionRecord record = requireVisibleSubscription(subscriptionId, caller);
    if (ifMatch == null || ifMatch.isBlank()) {
      throw new PreconditionRequiredException(
          "The If-Match header is required for this operation.");
    }
    ensureIfMatch(record, ifMatch);
    record.markDeleted(Instant.now());
    repository.save(record);
  }

  /**
   * A subscription the caller may see: active, and either created by the caller (exact {@code sub}
   * match) or looked up by a DEVOPS caller. Every other case, including a subscription with no
   * stored owner, is indistinguishable from an unknown id.
   */
  private EventSubscriptionRecord requireVisibleSubscription(
      String subscriptionId, HubCaller caller) {
    return repository
        .findBySubscriptionId(subscriptionId)
        .filter(candidate -> candidate.getDeletedAt() == null)
        .filter(candidate -> caller.devops() || isOwnedBy(candidate, caller.subject()))
        .orElseThrow(
            () ->
                new ResourceNotFoundException(
                    "SUBSCRIPTION_NOT_FOUND",
                    "Hub subscription " + subscriptionId + " was not found."));
  }

  private static boolean isOwnedBy(EventSubscriptionRecord record, String subject) {
    return subject != null && subject.equals(record.getOwnerIdentity());
  }

  private static boolean isUsableSubject(String subject) {
    return UsableSubject.isUsable(subject);
  }

  private void validateCreateRequest(ObjectNode request) {
    if (request == null) {
      throw new ServiceException("Request body is required");
    }
    if (!request.has("callback") || request.path("callback").asText().isBlank()) {
      throw new ServiceException("callback is required");
    }
    validateCallbackUrl(request.path("callback").asText());
    validateQuery(request.path("query").asText(""));
  }

  private void validateCallbackUrl(String callback) {
    try {
      callbackUrlValidator.validate(callback);
    } catch (IllegalArgumentException exception) {
      throw new ServiceException("callback must be an allowed subscriber HTTPS URL");
    }
  }

  private void validateQuery(String query) {
    if (query == null || query.isBlank()) {
      return;
    }
    String trimmed = query.trim();
    if (!trimmed.startsWith("eventType=") || trimmed.indexOf('=') != trimmed.lastIndexOf('=')) {
      throw new ServiceException("query must use the form eventType=<supported event type>");
    }
    String eventType = trimmed.substring("eventType=".length());
    if (!SUPPORTED_EVENT_TYPES.contains(eventType)) {
      throw new ServiceException("query eventType is not supported");
    }
  }

  private ObjectNode toResponse(
      EventSubscriptionRecord record, EventSubscriptionRouteFamily routeFamily) {
    ObjectNode body = objectMapper.createObjectNode();
    body.put("id", record.getSubscriptionId());
    body.put("callback", record.getCallbackUrl());
    body.put("query", record.getQueryExpression());
    body.put("@type", "EventSubscription");
    body.set("_links", buildLinks(record.getSubscriptionId(), routeFamily));
    return body;
  }

  private ObjectNode buildLinks(String subscriptionId, EventSubscriptionRouteFamily routeFamily) {
    ObjectNode links = objectMapper.createObjectNode();
    ObjectNode self = objectMapper.createObjectNode();
    self.put("href", routeFor(routeFamily) + "/" + subscriptionId);
    links.set("self", self);
    return links;
  }

  private String routeFor(EventSubscriptionRouteFamily routeFamily) {
    return routeFamily == EventSubscriptionRouteFamily.STRICT_HUB ? STRICT_ROUTE : DOMAIN_ROUTE;
  }

  private void ensureIfMatch(EventSubscriptionRecord record, String ifMatch) {
    if (!normalizeEtag(record.getEtag()).equals(normalizeEtag(ifMatch))) {
      throw new PreconditionFailedException(
          "The supplied ETag does not match the current resource representation.");
    }
  }

  private String normalizeEtag(String etag) {
    return etag == null ? "" : etag.replace("\"", "").trim();
  }

  private String buildSubscriptionId() {
    return String.format(
        Locale.ROOT, "sub-intent-%03d", repository.nextSubscriptionSequenceValue());
  }
}

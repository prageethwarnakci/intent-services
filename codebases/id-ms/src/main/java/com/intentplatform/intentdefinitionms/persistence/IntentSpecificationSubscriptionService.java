package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.error.InternalFaultException;
import com.intentplatform.intentdefinitionms.error.PreconditionFailedException;
import com.intentplatform.intentdefinitionms.error.PreconditionRequiredException;
import com.intentplatform.intentdefinitionms.error.ResourceNotFoundException;
import com.intentplatform.intentdefinitionms.error.ServiceException;
import com.intentplatform.intentdefinitionms.security.UsableSubject;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional
public class IntentSpecificationSubscriptionService {

  private static final String BASE_ROUTE = "/intentManagement/v5/intentSpecification/hub";
  private static final String DEVOPS_AUTHORITY = "ROLE_DEVOPS";
  private static final List<String> SUPPORTED_EVENT_TYPES =
      List.of(
          "IntentSpecificationCreateEvent",
          "IntentSpecificationAttributeValueChangeEvent",
          "IntentSpecificationStatusChangeEvent",
          "IntentSpecificationDeleteEvent");

  private final IntentSpecificationSubscriptionRepository repository;
  private final IdMsAuditService auditService;
  private final ObjectMapper objectMapper;
  private final CallbackUrlValidator callbackUrlValidator;

  @Autowired
  public IntentSpecificationSubscriptionService(
      IntentSpecificationSubscriptionRepository repository,
      IdMsAuditService auditService,
      ObjectMapper objectMapper,
      CallbackUrlValidator callbackUrlValidator) {
    this.repository = repository;
    this.auditService = auditService;
    this.objectMapper = objectMapper;
    this.callbackUrlValidator = callbackUrlValidator;
  }

  public ObjectNode createSubscription(ObjectNode request) {
    String owner = requireCallerSubject();
    validateCreateRequest(request);

    String subscriptionId = buildSubscriptionId();
    Instant now = Instant.now();
    ObjectNode responseBody = request.deepCopy();
    responseBody.put("id", subscriptionId);
    responseBody.put("href", BASE_ROUTE + "/" + subscriptionId);
    responseBody.set("_links", buildLinks(subscriptionId));

    IntentSpecificationSubscriptionRecord record =
        new IntentSpecificationSubscriptionRecord(
            subscriptionId,
            request.path("callback").asText().trim(),
            request.path("query").asText("").trim(),
            nextEtag(subscriptionId),
            writeBody(responseBody));
    record.setOwnerIdentity(owner);
    repository.save(record);
    auditService.recordSubscriptionSuccess(
        "CREATE_HUB_SUBSCRIPTION", subscriptionId, "HUB_SUBSCRIPTION_CREATED");

    responseBody.put("creationDate", now.toString());
    responseBody.put("lastUpdate", now.toString());
    return responseBody;
  }

  public ObjectNode retrieveSubscription(String subscriptionId) {
    IntentSpecificationSubscriptionRecord record =
        repository
            .findBySubscriptionId(subscriptionId)
            .filter(candidate -> candidate.getDeletedAt() == null)
            .filter(candidate -> isVisibleToCaller(candidate))
            .orElseThrow(
                () -> new ResourceNotFoundException("Specification not found: " + subscriptionId));
    return toResponse(record);
  }

  public void deleteSubscription(String subscriptionId, String ifMatch) {
    IntentSpecificationSubscriptionRecord record =
        repository
            .findBySubscriptionId(subscriptionId)
            .filter(candidate -> candidate.getDeletedAt() == null)
            .filter(candidate -> isVisibleToCaller(candidate))
            .orElseThrow(
                () -> new ResourceNotFoundException("Specification not found: " + subscriptionId));
    if (ifMatch == null || ifMatch.isBlank()) {
      throw new PreconditionRequiredException(
          "The If-Match header is required for this operation.");
    }
    ensureIfMatch(record, ifMatch);
    Instant now = Instant.now();
    record.setDeletedAt(now);
    record.setEtag(nextDeleteEtag(subscriptionId));
    repository.save(record);
    auditService.recordSubscriptionSuccess(
        "DELETE_HUB_SUBSCRIPTION", subscriptionId, "HUB_SUBSCRIPTION_DELETED");
  }

  // The creator's token subject is the subscription owner. Retrieve and delete are limited to the
  // owner or a devops caller; a subscription without a stored owner is devops only. The subject is
  // compared exactly and is never returned, published or logged.
  private boolean isVisibleToCaller(IntentSpecificationSubscriptionRecord record) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null) {
      return false;
    }
    for (GrantedAuthority authority : authentication.getAuthorities()) {
      if (DEVOPS_AUTHORITY.equals(authority.getAuthority())) {
        return true;
      }
    }
    String owner = record.getOwnerIdentity();
    return owner != null && owner.equals(callerSubject(authentication));
  }

  private String requireCallerSubject() {
    String subject = callerSubject(SecurityContextHolder.getContext().getAuthentication());
    if (subject == null) {
      throw new AuthenticationCredentialsNotFoundException("A usable token subject is required");
    }
    return subject;
  }

  private static String callerSubject(Authentication authentication) {
    if (authentication == null) {
      return null;
    }
    // A bearer token must carry a string sub; anything else is not a usable identity.
    if (authentication.getPrincipal() instanceof Jwt jwt
        && !(jwt.getClaims().get("sub") instanceof String)) {
      return null;
    }
    String name = authentication.getName();
    return UsableSubject.isUsable(name) ? name : null;
  }

  private void validateCreateRequest(ObjectNode request) {
    if (request == null) {
      throw new ServiceException("Request body is required");
    }
    List<String> requiredFields = List.of("callback");
    for (String field : requiredFields) {
      if (!request.has(field) || request.path(field).asText().isBlank()) {
        throw new ServiceException(field + " is required");
      }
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

  private ObjectNode toResponse(IntentSpecificationSubscriptionRecord record) {
    ObjectNode body = parseBody(record.getResourceBody());
    body.put("id", record.getSubscriptionId());
    body.put("href", BASE_ROUTE + "/" + record.getSubscriptionId());
    body.put("callback", record.getCallbackUrl());
    body.put("query", record.getQueryExpression());
    body.put("creationDate", record.getCreatedAt().toString());
    body.put("lastUpdate", record.getUpdatedAt().toString());
    body.put("@type", "EventSubscription");
    body.set("_links", buildLinks(record.getSubscriptionId()));
    return body;
  }

  private ObjectNode buildLinks(String subscriptionId) {
    ObjectNode links = objectMapper.createObjectNode();
    String href = BASE_ROUTE + "/" + subscriptionId;
    links.set("self", linkNode("GET", href));
    links.set("delete", linkNode("DELETE", href));
    return links;
  }

  private ObjectNode linkNode(String method, String href) {
    ObjectNode link = objectMapper.createObjectNode();
    link.put("method", method);
    link.put("href", href);
    return link;
  }

  private String buildSubscriptionId() {
    return String.format(Locale.ROOT, "sub-%03d", repository.nextSubscriptionSequenceValue());
  }

  private String nextEtag(String subscriptionId) {
    return "subscription-" + subscriptionId + "-v1";
  }

  private String nextDeleteEtag(String subscriptionId) {
    return "subscription-" + subscriptionId + "-v2";
  }

  private void ensureIfMatch(IntentSpecificationSubscriptionRecord record, String ifMatch) {
    String supplied = normalizeEtag(ifMatch);
    String current = normalizeEtag(record.getEtag());
    if (!current.equals(supplied)) {
      throw new PreconditionFailedException(
          "The supplied If-Match header does not match the current resource representation.");
    }
  }

  private String normalizeEtag(String etag) {
    return etag == null ? "" : etag.replace("\"", "").trim();
  }

  private String writeBody(ObjectNode body) {
    try {
      return objectMapper.writeValueAsString(body);
    } catch (Exception exception) {
      throw new InternalFaultException("Unable to serialize subscription payload", exception);
    }
  }

  private ObjectNode parseBody(String resourceBody) {
    try {
      return (ObjectNode) objectMapper.readTree(resourceBody);
    } catch (Exception exception) {
      throw new InternalFaultException("Stored subscription payload is invalid", exception);
    }
  }
}

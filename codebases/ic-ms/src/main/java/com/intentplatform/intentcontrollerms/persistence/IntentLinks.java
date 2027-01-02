package com.intentplatform.intentcontrollerms.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

@Component
public class IntentLinks {

  private static final String ROUTE_PREFIX = "/intentManagement/v5/intent";

  private final ObjectMapper objectMapper;

  public IntentLinks(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
  }

  public ObjectNode buildLinks(String id) {
    ObjectNode links = objectMapper.createObjectNode();
    links.set("self", linkNode(ROUTE_PREFIX + "/" + id, null));
    links.set("intentReport", linkNode(ROUTE_PREFIX + "/" + id + "/intentReport", null));
    links.set("partialUpdate", linkNode(ROUTE_PREFIX + "/" + id, "PATCH"));
    return links;
  }

  private ObjectNode linkNode(String href, String method) {
    ObjectNode link = objectMapper.createObjectNode();
    link.put("href", href);
    if (method != null) {
      link.put("method", method);
    }
    return link;
  }
}

package com.intentplatform.intentintelligencems.adapter.client;

import com.intentplatform.intentintelligencems.adapter.binding.AdapterBinding;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Builds the ResolveRequest body for a binding. The body carries the identity the caller supplied
 * unchanged, the major taken from the specification version, only the knowledge kinds the binding
 * lists, and the binding's candidate maximum. The contract version lives in the call path and no
 * operation member is sent, so neither appears here. The same inputs always give the same body, so
 * a retry resends the request it already built.
 */
public final class ResolveRequestBuilder {

  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  /** Builds the request: identity, purpose, kinds within the binding, freshness, limits. */
  public ObjectNode build(AdapterBinding binding, Inputs inputs) {
    ObjectNode request = NODES.objectNode();
    request.put("requestId", inputs.requestId());
    request.put("correlationId", inputs.correlationId());
    request.put("specKey", inputs.specKey());

    ObjectNode specification = request.putObject("intentSpecification");
    specification.put("id", inputs.specificationId());
    specification.put("version", inputs.specificationVersion());
    specification.put("major", majorOf(inputs.specificationVersion()));

    request.put("intentId", inputs.intentId());
    request.put("intentVersion", inputs.intentVersion());
    request.put("purpose", inputs.purpose());
    if (inputs.scope() != null) {
      request.set("scope", inputs.scope().deepCopy());
    }
    if (inputs.context() != null) {
      request.set("context", inputs.context().deepCopy());
    }

    ArrayNode kinds = request.putArray("knowledgeRequired");
    inputs.knowledgeRequired().stream()
        .filter(binding.knowledgeKinds()::contains)
        .distinct()
        .forEach(kinds::add);

    ObjectNode freshness = request.putObject("freshness");
    freshness.put("mode", inputs.freshness().mode());
    ObjectNode ages = freshness.putObject("maxAgeSeconds");
    inputs.freshness().maxAgeSeconds().forEach(ages::put);

    request.putObject("limits").put("maxCandidates", binding.maxCandidates());
    return request;
  }

  /** The whole number before the first dot of the specification version. */
  private static int majorOf(String version) {
    int dot = version == null ? -1 : version.indexOf('.');
    if (dot < 1) {
      throw new IllegalArgumentException("the specification version has no major: " + version);
    }
    return Integer.parseInt(version.substring(0, dot));
  }

  /** What the caller supplies; scope and context come from later slices and are inputs here. */
  public record Inputs(
      String requestId,
      String correlationId,
      String specKey,
      String specificationId,
      String specificationVersion,
      String intentId,
      String intentVersion,
      String purpose,
      List<String> knowledgeRequired,
      Freshness freshness,
      JsonNode scope,
      JsonNode context) {}

  /** The freshness mode (cached-ok or fresh-required) and the maximum age per kind with default. */
  public record Freshness(String mode, Map<String, Integer> maxAgeSeconds) {}
}

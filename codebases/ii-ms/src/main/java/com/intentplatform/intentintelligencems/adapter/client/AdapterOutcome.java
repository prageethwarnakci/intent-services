package com.intentplatform.intentintelligencems.adapter.client;

import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingRegistry;
import java.util.Locale;
import tools.jackson.databind.JsonNode;

/**
 * The result of one resolve, mapped from a validated response by the status table of the contract
 * (section 5, Status vocabulary and II MS action). Only a validated response is mapped here: the
 * reader and the validator have already judged its form.
 */
public sealed interface AdapterOutcome {

  /** The reason code of a location that the adapter looked up and the Knowledge Plane lacks. */
  String SEMANTIC_LOCATION_UNSUPPORTED = "SEMANTIC_LOCATION_UNSUPPORTED";

  /**
   * Maps a validated response; locationRequest is true when the request asked for a location.
   *
   * <p>A status the contract does not define is {@code unavailable}, never a rejection. An {@code
   * ok} answer that names a failed part in {@code issues[]} is not usable and fails closed.
   */
  static AdapterOutcome from(JsonNode validatedResponse, boolean locationRequest) {
    JsonNode statusNode = validatedResponse.path("status");
    String status = statusNode.isString() ? statusNode.stringValue() : "";
    return switch (status) {
      case "ok" ->
          namesFailedPart(validatedResponse)
              ? new FailedClosed(AdapterBindingRegistry.KNOWLEDGE_LOOKUP_ERROR, "OK_FAILED_PART")
              : new Ok(validatedResponse);
      case "not-found" ->
          new FailedClosed(
              locationRequest
                  ? SEMANTIC_LOCATION_UNSUPPORTED
                  : AdapterBindingRegistry.KNOWLEDGE_LOOKUP_ERROR,
              statusRule(status));
      case "ambiguous", "needs-enrichment", "partial", "pending", "stale" ->
          new FailedClosed(AdapterBindingRegistry.KNOWLEDGE_LOOKUP_ERROR, statusRule(status));
      case "unavailable" -> new Unavailable("status unavailable");
      default -> new Unavailable("status not defined by the contract");
    };
  }

  /** The issue codes that name a requested part as missing, truncated, unsupported or old. */
  private static boolean namesFailedPart(JsonNode response) {
    for (JsonNode issue : response.path("issues")) {
      JsonNode code = issue.path("code");
      if (code.isString()) {
        switch (code.stringValue()) {
          case "truncated", "part-unavailable", "unsupported-knowledge", "stale" -> {
            return true;
          }
          default -> {
            // Any other code, a domain note included, names no failed part.
          }
        }
      }
    }
    return false;
  }

  private static String statusRule(String status) {
    return "STATUS_" + status.toUpperCase(Locale.ROOT).replace('-', '_');
  }

  /** Validated knowledge, safe to use. */
  record Ok(JsonNode response) implements AdapterOutcome {}

  /** The adapter could not answer; the hold of a later slice builds on this. */
  record Unavailable(String detail) implements AdapterOutcome {}

  /** Fail closed with the reason code (KNOWLEDGE_LOOKUP_ERROR or SEMANTIC_LOCATION_UNSUPPORTED). */
  record FailedClosed(String reasonCode, String rule) implements AdapterOutcome {}
}

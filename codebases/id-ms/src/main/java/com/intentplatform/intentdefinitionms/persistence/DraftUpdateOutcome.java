package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Result of a draft PUT/PATCH mutation. {@code changed} is false when the supplied payload was
 * functionally identical to the current draft (no persisted state change, no webhook event), so
 * callers know not to treat the request as if it had mutated state. {@code activated} is true when
 * the write made the draft the active version; {@code previousActiveDraftId} is then the draft id
 * of the version it retired, or null when there was none. Callers use both to refresh the read
 * cache after the commit.
 */
public record DraftUpdateOutcome(
    ObjectNode body,
    boolean changed,
    String etag,
    boolean activated,
    String previousActiveDraftId) {

  public DraftUpdateOutcome(ObjectNode body, boolean changed, String etag) {
    this(body, changed, etag, false, null);
  }
}

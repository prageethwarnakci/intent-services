package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Result of a draft PUT/PATCH mutation. {@code changed} is true for every accepted write: an edit
 * that leaves the content as it was still gets a new ETag, a new {@code lastUpdate} and its audit
 * record (ID-AC-099). {@code activated} is true when the write made the draft the active version;
 * {@code previousActiveDraftId} is then the draft id of the version it retired, or null when there
 * was none. Callers use both to refresh the read cache after the commit.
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

package com.intentplatform.intentdefinitionms.error;

public class ResourceNotFoundException extends RuntimeException {

  public ResourceNotFoundException(String message) {
    super(message);
  }

  /**
   * The one construction of the answer for a specification that cannot be shown: an id that no row
   * holds and a row that the caller's group may not see are both built here, so the two cannot
   * differ in any field (ADR-021 section 11.3).
   */
  public static ResourceNotFoundException specification(String id) {
    return new ResourceNotFoundException("Specification not found: " + id);
  }

  /** As {@link #specification(String)} for a lookup by id and version; a blank version is none. */
  public static ResourceNotFoundException specification(String id, String version) {
    if (version == null || version.isBlank()) {
      return specification(id);
    }
    return new ResourceNotFoundException("Specification not found: " + id + " version " + version);
  }
}

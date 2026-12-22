package com.intentplatform.intentdefinitionms.error;

/**
 * Signals that the derived official version would exceed the persisted version length limit. It is
 * not retryable: repeating the activation derives the same version, so the caller must start a new
 * specKey lineage instead.
 */
public class VersionLimitExceededException extends RuntimeException {

  public VersionLimitExceededException(String message) {
    super(message);
  }
}

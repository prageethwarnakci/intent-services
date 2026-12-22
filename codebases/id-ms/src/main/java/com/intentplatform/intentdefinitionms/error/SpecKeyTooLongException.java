package com.intentplatform.intentdefinitionms.error;

/**
 * Signals that the slug of a new draft's specKey would make the draft id longer than the persisted
 * draft id column. It is not retryable: repeating the create derives the same slug, so the caller
 * must send a shorter specKey.
 */
public class SpecKeyTooLongException extends RuntimeException {

  public SpecKeyTooLongException(String message) {
    super(message);
  }
}

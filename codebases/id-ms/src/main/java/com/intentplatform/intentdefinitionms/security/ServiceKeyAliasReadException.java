package com.intentplatform.intentdefinitionms.security;

/**
 * An alias read that failed or was throttled, so the reconciliation it belongs to is incomplete.
 */
public class ServiceKeyAliasReadException extends Exception {

  private static final long serialVersionUID = 1L;

  public ServiceKeyAliasReadException(String message, Throwable cause) {
    super(message, cause);
  }

  public ServiceKeyAliasReadException(String message) {
    super(message);
  }
}

package com.intentplatform.intentdefinitionms.error;

/**
 * A server-side defect: a stored payload that cannot be read or a payload that cannot be
 * serialized. It is answered {@code 500 INTERNAL_ERROR} (reason {@code UNEXPECTED_ERROR}); a caller
 * mistake is a {@link ServiceException}. The message is for the log only and never reaches the
 * response.
 */
public class InternalFaultException extends RuntimeException {

  public InternalFaultException(String message, Throwable cause) {
    super(message, cause);
  }
}

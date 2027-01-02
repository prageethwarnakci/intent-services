package com.intentplatform.intentdefinitionms.error;

public class PreconditionFailedException extends RuntimeException {
  public PreconditionFailedException(String message) {
    super(message);
  }
}

package com.intentplatform.intentdefinitionms.error;

public class ValidationFailedException extends RuntimeException {

  public ValidationFailedException(String message) {
    super(message);
  }
}

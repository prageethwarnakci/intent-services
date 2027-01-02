package com.intentplatform.intentdefinitionms.authorization;

/**
 * The group rules file is unreadable, unsafe to parse, or invalid. Unchecked: it ends start-up.
 *
 * <p>Message contract (an operator reading a 1000-entry file needs it): the message names the
 * offending key or value and, for a defect inside one group entry, the group id. It names a bound
 * by its decimal value without separators (for example {@code 1048576}). It never contains the file
 * content beyond the offending key or value.
 */
public class InvalidGroupRulesException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public InvalidGroupRulesException(String message) {
    super(message);
  }

  public InvalidGroupRulesException(String message, Throwable cause) {
    super(message, cause);
  }
}

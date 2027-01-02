package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import java.util.Collection;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The binding of a group to the specification keys it may reach (ADR-021 sections 11.3 and 11.4; ID
 * MS specification 3.15 "Specification keys"). Every binding decision of the service layer and the
 * controller is a call on a method of the one bean that implements this interface: the create
 * check, the check of a row, the check before a write takes its locks, and the filter of a list.
 *
 * <p>A method acts on the group decision that the group-context filter put on the current request
 * and replaces that decision with the verdict, so the audit record and the log line of the request
 * carry it. Under {@code enforce} a hidden row or an unbound create is refused; under {@code
 * observe} the same evaluation is recorded as a would-be decision and the request goes on; under
 * {@code off}, or for a request the group check did not decide, nothing is evaluated. A gateway
 * call is bound as under {@code enforce} in every mode.
 *
 * <p>The methods do not guard their own failures: {@link GroupBindingGuard} applies the error
 * policy of the mode at the call site (a failure ends the request under {@code enforce} and is
 * logged under {@code observe}).
 */
public interface GroupBinding {

  /**
   * Checks the key a create will store (trimmed). Under {@code enforce} an unbound key records a
   * {@code DENY} and raises {@link GroupAccessDeniedException} with {@code GROUP_NOT_AUTHORIZED}.
   * Under {@code observe} it records the would-be denial and returns.
   */
  void checkCreate(String specKey);

  /**
   * Checks the key of a row the request has read, whether from the cache or under a write's lock.
   *
   * @return {@code false} only under {@code enforce} when the row is hidden from the group; the
   *     caller then answers as for an id that no row holds
   */
  boolean isRowVisible(String specKey);

  /**
   * Checks the rows a write names with a plain read of their keys, made under {@code enforce}
   * before the write takes any lock and under {@code observe} after the activation-scope lock of an
   * activation and before its {@code 428}. Under {@code enforce} the read is always made. Under
   * {@code observe} it is made only when the route answers {@code 428} before it reads the row, so
   * the would-be hide is still recorded; a write that carries {@code If-Match} reads the row
   * anyway, and {@link #isRowVisible} then checks it. Under {@code off} nothing is read.
   *
   * @param answeredBeforeRead whether the route answers {@code 428} before it reads the row
   * @param plainKeyRead a plain, non-locking read of the keys of the rows the write names; empty
   *     when no row holds the id
   * @return {@code false} only under {@code enforce}, when no row holds the id or the group may not
   *     see one of the rows; the caller then answers as for an id that no row holds
   */
  boolean admitWrite(
      boolean answeredBeforeRead, Supplier<? extends Collection<String>> plainKeyRead);

  /** The key condition the caller's list is subject to. */
  ListScope listScope();

  /**
   * Records the number of rows the caller can see in a list. {@code count} runs only for a request
   * that the group check decided.
   */
  void noteVisibleCount(LongSupplier count);

  /**
   * What a list may show the caller.
   *
   * @param mode the mode the request is bound under: {@code OFF} when no group check applies to it,
   *     {@code ENFORCE} for a gateway call in every group mode
   * @param keys the keys the caller may see, or {@code null} for every key
   * @param group the caller's group id in lower case, or {@code null} when none applies
   */
  record ListScope(GroupPolicy.Mode mode, List<String> keys, String group) {

    /** A list that no group check applies to. */
    public static final ListScope UNCHECKED = new ListScope(GroupPolicy.Mode.OFF, null, null);

    public boolean enforced() {
      return mode == GroupPolicy.Mode.ENFORCE;
    }

    public boolean observed() {
      return mode == GroupPolicy.Mode.OBSERVE;
    }

    /** Whether the caller sees fewer keys than all of them. */
    public boolean restricted() {
      return keys != null;
    }
  }
}

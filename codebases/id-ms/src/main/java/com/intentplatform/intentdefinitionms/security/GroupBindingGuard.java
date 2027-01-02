package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.security.GroupBinding.ListScope;
import com.intentplatform.intentdefinitionms.web.CorrelationIdFilter;
import java.util.Collection;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * What the service layer and the controller call to bind a request to its group: every call goes to
 * the {@link GroupBinding} bean, inside the error policy of the mode (ADR-021 section 11.5). Under
 * {@code enforce} a failure of the binding ends the request: it is not caught here, so the global
 * handler answers it (the governed {@code 500}, or the {@code 403} of an unbound create) and the
 * request never proceeds as allowed. Under {@code observe} the failure is logged and the request
 * goes on as it would have without a group check. A gateway call is bound under the policy of
 * {@code enforce} in every group mode (ID MS Specification section 3.15, "Modes" and "Failure
 * responses"): a failure of its binding ends the request.
 *
 * <p>This class does not implement {@link GroupBinding}, so the binding bean stays the only
 * implementation.
 */
@Component
public class GroupBindingGuard {

  private static final Logger log = LoggerFactory.getLogger(GroupBindingGuard.class);

  private final GroupBinding binding;
  private final boolean enforceMode;

  public GroupBindingGuard(GroupBinding binding, GroupPolicy policy) {
    this.binding = binding;
    this.enforceMode = policy.mode() == GroupPolicy.Mode.ENFORCE;
  }

  /** Whether the current request is bound in full: under {@code enforce}, or a gateway call. */
  private boolean enforcing() {
    return enforceMode || GatewayCallAuthentication.isCurrent();
  }

  /**
   * Whether a write reads the keys of the rows it names before it takes its locks. Under {@code
   * enforce}, and for a gateway call in every mode, it does, so a caller whose group cannot see a
   * row never locks it. Under {@code observe} and {@code off} the write keeps the order it had
   * before group authorisation, and the read of the keys goes last, so that nothing runs after a
   * read that failed (on PostgreSQL a failed statement aborts the transaction) and the answer stays
   * the one {@code off} gives.
   */
  public boolean readsKeysBeforeLocks() {
    return enforcing();
  }

  /** See {@link GroupBinding#checkCreate}. */
  public void checkCreate(String specKey) {
    guarded(
        () -> {
          binding.checkCreate(specKey);
          return null;
        },
        null);
  }

  /** See {@link GroupBinding#isRowVisible}; {@code true} when the check fails under observe. */
  public boolean isRowVisible(String specKey) {
    return guarded(() -> binding.isRowVisible(specKey), true);
  }

  /** See {@link GroupBinding#admitWrite}; {@code true} when the check fails under observe. */
  public boolean admitWrite(
      boolean answeredBeforeRead, Supplier<? extends Collection<String>> plainKeyRead) {
    return guarded(() -> binding.admitWrite(answeredBeforeRead, plainKeyRead), true);
  }

  /** See {@link GroupBinding#listScope}; an unchecked list when the check fails under observe. */
  public ListScope listScope() {
    return guarded(binding::listScope, ListScope.UNCHECKED);
  }

  /** See {@link GroupBinding#noteVisibleCount}. */
  public void noteVisibleCount(LongSupplier count) {
    guarded(
        () -> {
          binding.noteVisibleCount(count);
          return null;
        },
        null);
  }

  private <T> T guarded(Supplier<T> decision, T onObservedFailure) {
    if (enforcing()) {
      return decision.get();
    }
    try {
      return decision.get();
    } catch (RuntimeException failure) {
      // Only the class is logged: the message of a failure here may hold caller-supplied text.
      log.warn(
          "Group binding check failed, the request goes on as before: errorType={} correlationId={}",
          failure.getClass().getSimpleName(),
          correlationId());
      return onObservedFailure;
    }
  }

  private static String correlationId() {
    String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
    return correlationId == null ? "unknown" : correlationId;
  }
}

package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupDecision;
import com.intentplatform.intentdefinitionms.authorization.GroupIdSyntax;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.authorization.GroupReason;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * The one {@link GroupBinding}: it reads the group's {@code specifications} from the immutable
 * policy and puts each verdict on the request in place of the group-context filter's decision.
 *
 * <p>A key is visible to a group when the group is served under {@code coarse-only}, when the entry
 * lists the key exactly, or when the entry is a platform entry holding {@code *} and the request's
 * token is bound to it (grant source {@code platform}). A group with no entry list sees no key, and
 * a platform entry sees none for a token not bound to it. A request that the group check already
 * gave a reason (a would-be denial under {@code observe}) is not bound further: the first group
 * reason of a request stands.
 *
 * <p>A gateway call is bound as a token call is under {@code enforce}, in every group mode: an
 * unbound create is refused, a hidden row is answered as an id no row holds, and its list is
 * filtered and never read from or written to the shared list cache, because its scope reports the
 * mode {@code ENFORCE} (ID MS Specification section 3.15, "Modes"; ID-AC-143).
 */
@Component
class PolicyGroupBinding implements GroupBinding {

  private static final String WILDCARD = "*";

  private final GroupPolicy policy;

  PolicyGroupBinding(GroupPolicy policy) {
    this.policy = policy;
  }

  @Override
  public void checkCreate(String specKey) {
    Checked checked = specKey == null ? null : checked();
    if (checked == null) {
      return;
    }
    if (checked.sees(specKey)) {
      checked.record(checked.decision().withSpecKey(checked.evaluatedKey(specKey)));
      return;
    }
    checked.record(
        checked
            .decision()
            .withVerdict(checked.prefix() + "DENY", GroupReason.GROUP_NOT_AUTHORIZED)
            .withSpecKey(specKey));
    if (enforcing()) {
      throw new GroupAccessDeniedException(GroupReason.GROUP_NOT_AUTHORIZED);
    }
  }

  @Override
  public boolean isRowVisible(String specKey) {
    Checked checked = checked();
    return checked == null || checked.evaluate(List.of(nullToEmpty(specKey)));
  }

  @Override
  public boolean admitWrite(
      boolean answeredBeforeRead, Supplier<? extends Collection<String>> plainKeyRead) {
    Checked checked = checked();
    if (checked == null || (!enforcing() && !answeredBeforeRead)) {
      return true;
    }
    Collection<String> keys = plainKeyRead.get();
    if (keys.isEmpty()) {
      // An id that no row holds hides nothing: the decision keeps no key. Under enforce the write
      // is answered as the unknown id it is, before 428.
      return !enforcing();
    }
    return checked.evaluate(keys);
  }

  @Override
  public ListScope listScope() {
    Checked checked = checked();
    if (checked == null) {
      return ListScope.UNCHECKED;
    }
    GroupPolicy.Mode mode = enforcing() ? GroupPolicy.Mode.ENFORCE : policy.mode();
    return new ListScope(
        mode, checked.keys(), GroupIdSyntax.lowerCaseAscii(checked.decision().groupId()));
  }

  @Override
  public void noteVisibleCount(LongSupplier count) {
    Checked checked = checked();
    if (checked != null) {
      checked.record(checked.decision().withVisibleCount(count.getAsLong()));
    }
  }

  /** Whether the current request is bound in full: under {@code enforce}, or a gateway call. */
  private boolean enforcing() {
    return policy.mode() == GroupPolicy.Mode.ENFORCE || GatewayCallAuthentication.isCurrent();
  }

  /**
   * The decision of the current request and the keys its group may see, or {@code null} when there
   * is nothing to bind: mode {@code off}, or a request the group check did not decide or already
   * gave a reason. Under {@code enforce}, and for a gateway call in every mode, every request that
   * reaches a binding was decided by the filter, so a missing decision is a defect and fails the
   * request instead of passing it.
   */
  private Checked checked() {
    HttpServletRequest request = currentRequest();
    Object attribute =
        request == null ? null : request.getAttribute(GroupDecision.REQUEST_ATTRIBUTE);
    if (attribute instanceof GroupDecision decision) {
      return decision.reason() == null
          ? new Checked(request, decision, keysOf(decision), isWildcardGrant(decision))
          : null;
    }
    if (enforcing()) {
      throw new IllegalStateException("The group check left no decision on the request");
    }
    return null;
  }

  /**
   * The keys the decision's group may see, or {@code null} for every key. A platform entry grants
   * only a decision of grant source {@code platform}, which the role resolver gives a token bound
   * to it and nothing else; any other decision that names a platform entry sees no key. The
   * wildcard counts only for that grant: in any other entry it is no key at all.
   */
  private List<String> keysOf(GroupDecision decision) {
    Optional<GroupPolicy.Entry> entry = policy.resolve(decision.groupId());
    boolean platformGrant = EntryGroupRoleResolver.PLATFORM.equals(decision.grantSource());
    if (entry.isPresent() && entry.get().platform() != platformGrant) {
      // A platform entry that the token is not bound to, or a platform grant on an ordinary entry.
      return List.of();
    }
    if (EntryGroupRoleResolver.COARSE_ONLY.equals(decision.grantSource())) {
      return null;
    }
    if (entry.isEmpty()) {
      // A decision that names a group the policy does not hold sees nothing.
      return List.of();
    }
    List<String> specifications = entry.get().specifications();
    if (!specifications.contains(WILDCARD)) {
      return specifications;
    }
    return platformGrant
        ? null
        : specifications.stream().filter(key -> !WILDCARD.equals(key)).toList();
  }

  /**
   * Whether the decision sees every key through the wildcard: a platform grant on a platform entry
   * that holds {@code *}. Its decision then records {@code *} as the key it evaluated (ID MS Design
   * Brief section 7.7, {@code specKey}).
   */
  private boolean isWildcardGrant(GroupDecision decision) {
    if (!EntryGroupRoleResolver.PLATFORM.equals(decision.grantSource())) {
      return false;
    }
    Optional<GroupPolicy.Entry> entry = policy.resolve(decision.groupId());
    return entry.isPresent()
        && entry.get().platform()
        && entry.get().specifications().contains(WILDCARD);
  }

  private static String nullToEmpty(String value) {
    return value == null ? "" : value;
  }

  private static HttpServletRequest currentRequest() {
    RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
    return attributes instanceof ServletRequestAttributes servlet ? servlet.getRequest() : null;
  }

  /**
   * The decision of one request and the keys its group may see ({@code null}: every key), and
   * whether it sees them through the wildcard.
   */
  private final class Checked {

    private final HttpServletRequest request;
    private final GroupDecision decision;
    private final List<String> keys;
    private final boolean wildcard;

    private Checked(
        HttpServletRequest request, GroupDecision decision, List<String> keys, boolean wildcard) {
      this.request = request;
      this.decision = decision;
      this.keys = keys;
      this.wildcard = wildcard;
    }

    GroupDecision decision() {
      return decision;
    }

    List<String> keys() {
      return keys;
    }

    String prefix() {
      return enforcing() ? "" : "OBSERVE_";
    }

    boolean sees(String key) {
      return keys == null || (key != null && keys.contains(key));
    }

    /** The key an allow records for {@code key}: {@code *} for a wildcard match, else the key. */
    String evaluatedKey(String key) {
      return wildcard ? WILDCARD : key;
    }

    /**
     * Records the verdict on the rows of one request and says whether the caller may proceed with
     * them: a hide, recorded against the first key the group cannot see, or an allow, recorded
     * against the first key, or against {@code *} for a wildcard match. Under {@code observe} the
     * caller always proceeds.
     */
    boolean evaluate(Collection<String> rowKeys) {
      String hidden = rowKeys.stream().filter(key -> !sees(key)).findFirst().orElse(null);
      if (hidden == null) {
        record(decision.withSpecKey(evaluatedKey(rowKeys.iterator().next())));
        return true;
      }
      record(decision.withVerdict(prefix() + "HIDE", GroupReason.NOT_BOUND).withSpecKey(hidden));
      return !enforcing();
    }

    void record(GroupDecision verdict) {
      request.setAttribute(GroupDecision.REQUEST_ATTRIBUTE, verdict);
    }
  }
}

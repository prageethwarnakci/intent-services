package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupBindingEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupRepositoryProbe;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/**
 * Where an activation takes its lock under {@code enforce} (issue 1774, step 6; ID-AC-113: "under
 * enforce it is taken after the binding check on the stored key, so a caller that may not see the
 * draft gets 404"). A caller that may not see the draft gets {@code 404} and the request makes no
 * locking call; a caller that may see it reads the key with a plain read before the
 * activation-scope lock. The same two requests, a {@code PUT} and a {@code PATCH}, are made.
 */
class ActivationScopeLockOrderEnforceFunctionalTest extends GroupBindingEnforceFunctionalTestBase {

  private static final String SCOPE_LOCK = "findActivationScopeForUpdate";

  private Reply activate(HttpMethod method, String group, String key, Seeded draft) {
    String body =
        method == HttpMethod.PUT ? activationBody(key) : "{\"lifecycleStatus\": \"ACTIVE\"}";
    return send(
        method,
        SPEC_BASE + "/draft/" + draft.draftId(),
        Request.with(devops()).group(group).ifMatch(draft.draftEtag()).body(body));
  }

  @Test
  @DisplayName("Lock order: a caller that may not see the draft gets 404 and no lock is taken")
  void aCallerWhoMayNotSeeTheDraftTakesNoLock() {
    for (HttpMethod method : List.of(HttpMethod.PUT, HttpMethod.PATCH)) {
      // g2 holds campus-wifi; the draft is of hospital-slice, g1's key.
      Seeded hiddenDraft = seedDraft("hospital-slice", markerName("lock-order"));

      Reply reply = activate(method, "g2", "hospital-slice", hiddenDraft);

      assertThat(reply.status()).as("%s: %s", method, reply.shortBody()).isEqualTo(404);
      List<String> calls = GroupRepositoryProbe.calls(reply.correlationId());
      assertThat(GroupRepositoryProbe.lockingCalls(reply.correlationId()))
          .as("%s: no locking call, in %s", method, calls)
          .isEmpty();
      assertThat(calls).as("%s: the key was read", method).isNotEmpty();
    }
  }

  @Test
  @DisplayName("Lock order: a caller that may see the draft reads the key, then takes the lock")
  void theLockIsTakenAfterTheStoredKeyCheckUnderEnforce() {
    for (HttpMethod method : List.of(HttpMethod.PUT, HttpMethod.PATCH)) {
      Seeded ownDraft = seedDraft("campus-wifi", markerName("lock-order"));

      Reply reply = activate(method, "g2", "campus-wifi", ownDraft);

      assertThat(reply.status()).as("%s: %s", method, reply.shortBody()).isEqualTo(200);
      List<String> calls = GroupRepositoryProbe.calls(reply.correlationId());
      int lock = calls.indexOf(SCOPE_LOCK);
      assertThat(lock).as("%s: the scope lock was taken, in %s", method, calls).isPositive();
      assertThat(calls.subList(0, lock))
          .as("%s: only plain reads come before the scope lock, in %s", method, calls)
          .isNotEmpty()
          .noneMatch(name -> name.endsWith("ForUpdate"));
      assertThat(calls.get(0))
          .as("%s: the first call is the key read", method)
          .startsWith("findSpecKeys");
    }
  }
}

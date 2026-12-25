package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Reply;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Request;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The routes the group check skips are exactly the routes the security rules permit (OpenSpec
 * change {@code id-ms-group-authorization-phase-2-observe}, hardening pass of issue 652, point 6;
 * capability {@code id-ms-group-context-filter}, requirement "The header contract and the routes
 * outside the check"; ID MS specification 3.15). The rules permit {@code GET /health}, {@code GET
 * /ready} and the error dispatch {@code /error} (any method), and nothing else: the paths are
 * matched case-sensitively and exactly, so {@code /HEALTH}, {@code /health/} and {@code /error/x}
 * are protected routes like any other and must be checked, and so are {@code HEAD} and {@code
 * OPTIONS} on {@code /health}.
 *
 * <p>In every mode a skipped route answers with no group record and no decision line, whether the
 * request carries a token or not. A checked route with a token and no header is refused with {@code
 * 403 GROUP_CONTEXT_REQUIRED} under {@code enforce}, is served as before with an {@code
 * OBSERVE_DENY} record under {@code observe}, and is not looked at under {@code off}.
 *
 * <p>A test class implements this interface by extending one of the group bases.
 */
public interface GroupPermittedRoutesContract {

  Reply sendOnce(String method, String target, Request request);

  List<IdMsAuditRecord> rowsFor(String correlationId);

  /** The log capture of the test. */
  GroupLogCapture capturedLogs();

  /** The mode the application runs in. */
  Mode mode();

  private static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), "permitted-routes-caller");
  }

  /** The permit rule, as the specification states it. */
  private static boolean permitted(String method, String target) {
    return target.equals("/error")
        || (method.equals("GET") && (target.equals("/health") || target.equals("/ready")));
  }

  /** Whether the group check decided the request: a record or a log line carries a decision. */
  private boolean decided(Reply reply) {
    return rowsFor(reply.correlationId()).stream().anyMatch(row -> row.getDecision() != null)
        || !capturedLogs().decisionLines(reply.correlationId()).isEmpty();
  }

  private void assertNotChecked(Reply reply, String what) {
    assertThat(reply.status()).as("%s: not refused by the check", what).isNotIn(401, 403);
    assertThat(decided(reply)).as("%s: no group decision", what).isFalse();
  }

  private void assertChecked(Reply reply, String what, boolean hasBody) {
    switch (mode()) {
      case ENFORCE -> {
        assertThat(reply.status()).as("%s: refused: %s", what, reply.shortBody()).isEqualTo(403);
        if (hasBody) {
          assertThat(reply.body()).as(what).contains("GROUP_CONTEXT_REQUIRED");
        }
        List<IdMsAuditRecord> rows = rowsFor(reply.correlationId());
        assertThat(rows).as("%s: one record", what).hasSize(1);
        assertThat(rows.get(0).getDecision()).as(what).isEqualTo("DENY");
        assertThat(rows.get(0).getReasonCode()).as(what).isEqualTo("GROUP_CONTEXT_REQUIRED");
      }
      case OBSERVE -> {
        assertThat(reply.body()).as("%s: served as before", what).doesNotContain("GROUP_");
        List<IdMsAuditRecord> rows = rowsFor(reply.correlationId());
        assertThat(rows).as("%s: one record", what).hasSize(1);
        assertThat(rows.get(0).getDecision()).as(what).isEqualTo("OBSERVE_DENY");
        assertThat(rows.get(0).getReasonCode()).as(what).isEqualTo("GROUP_CONTEXT_REQUIRED");
      }
      case OFF -> assertNotChecked(reply, what + " (mode off checks nothing)");
    }
  }

  @ParameterizedTest(name = "{0} is not checked, with a token or without one")
  @ValueSource(strings = {"/health", "/ready", "/error"})
  @DisplayName("Permitted routes: the probes and the error dispatch are not checked in any mode")
  default void theProbesAndTheErrorDispatchAreNotChecked(String target) {
    Reply withToken = sendOnce("GET", target, Request.with(busops()));
    Reply withoutToken = sendOnce("GET", target, Request.with(null));

    assertNotChecked(withToken, "GET " + target + " with a token and no header");
    assertNotChecked(withoutToken, "GET " + target + " with no token");
    assertThat(rowsFor(withToken.correlationId())).as("GET %s: no record", target).isEmpty();
    assertThat(rowsFor(withoutToken.correlationId())).as("GET %s: no record", target).isEmpty();
  }

  @ParameterizedTest(name = "{0} is a protected route and is checked")
  @ValueSource(
      strings = {"/HEALTH", "/Health", "/health/", "/health/x", "/READY", "/ready/", "/error/x"})
  @DisplayName("Permitted routes: a path that only looks like a permitted one is checked")
  default void aPathThatOnlyLooksPermittedIsChecked(String target) {
    Reply withToken = sendOnce("GET", target, Request.with(busops()));
    Reply withoutToken = sendOnce("GET", target, Request.with(null));

    assertThat(withoutToken.status())
        .as("GET %s with no token: the rules do not permit it", target)
        .isEqualTo(401);
    assertChecked(withToken, "GET " + target + " with a token and no header", true);
  }

  @Test
  @DisplayName("Permitted routes: the permit rule and the skip agree for every method")
  default void thePermitRuleAndTheSkipAgreeForEveryMethod() {
    List<String> methods = List.of("GET", "HEAD", "OPTIONS", "POST", "PUT", "PATCH", "DELETE");
    List<String> targets = List.of("/health", "/ready", "/error");
    List<String> disagreements = new ArrayList<>();

    for (String method : methods) {
      for (String target : targets) {
        Reply withoutToken = sendOnce(method, target, Request.with(null));
        Reply withToken = sendOnce(method, target, Request.with(busops()));
        boolean rulesPermit = withoutToken.status() != 401;
        boolean checked = decided(withToken);
        String what =
            method
                + " "
                + target
                + " (no token "
                + withoutToken.status()
                + ", token and no header "
                + withToken.status()
                + ")";
        if (rulesPermit != permitted(method, target)) {
          disagreements.add(what + ": the rules permit " + rulesPermit);
        }
        if (mode() == Mode.OFF ? checked : rulesPermit == checked) {
          disagreements.add(
              what + ": the rules permit " + rulesPermit + ", the check looked at it " + checked);
        }
      }
    }

    assertThat(disagreements).as("where the permit rule and the skip differ").isEmpty();
  }

  @Test
  @DisplayName("Permitted routes: HEAD and OPTIONS on a probe are protected, so they are checked")
  default void headAndOptionsOnAProbeAreProtectedSoTheyAreChecked() {
    for (String method : List.of("HEAD", "OPTIONS")) {
      for (String target : List.of("/health", "/ready")) {
        Reply withoutToken = sendOnce(method, target, Request.with(null));
        Reply withToken = sendOnce(method, target, Request.with(busops()));

        assertThat(withoutToken.status()).as("%s %s with no token", method, target).isEqualTo(401);
        assertChecked(
            withToken,
            method + " " + target + " with a token and no header",
            !method.equals("HEAD"));
      }
    }
  }

  @Test
  @DisplayName("Permitted routes: HEAD on a probe with a token and a valid group is served")
  default void headOnAProbeWithATokenAndAValidGroupIsServed() {
    Reply reply = sendOnce("HEAD", "/health", Request.with(busops()).group("g1"));

    assertThat(reply.status()).isEqualTo(200);
    assertThat(reply.body()).isEmpty();
  }
}

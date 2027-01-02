package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/**
 * The order of the checks of a token call under group mode {@code observe} and {@code off} (issue
 * 1774, step 6; ID-AC-113, "a token call in group mode observe or off: the same order holds without
 * the group steps: no group check refuses or hides it"). The steps are those of {@code
 * OrderOfChecksEnforceFunctionalTest} with the group steps taken out: a request that would be
 * refused by the group header, the entry, the binding, the roles of the token against the entry,
 * the binding on create or the stored key goes on to the next check, and the token's own roles
 * decide. A subclass starts the application with the rules of the mode.
 */
public abstract class OrderWithoutGroupStepsContract extends OrderOfChecksTestBase {

  private static String roles(String... roles) {
    return GroupTestTokens.withRoles(List.of(roles), PERSON);
  }

  @Test
  @DisplayName("Order: the same order without the group steps, for a token call")
  void theSameOrderWithoutTheGroupSteps() {
    Steps steps = new Steps();
    Seeded hidden = seedDraft(uniqueKey("order-hidden"), markerName("order"));
    Seeded own = seedDraft(ORDINARY_KEY, markerName("order"));

    // 413 and 401 keep their place.
    steps.expect(
        "413 before 401",
        post(SPEC_BASE, Request.with(null).group("x").body(oversizedBody())),
        413,
        "PAYLOAD_TOO_LARGE");
    steps.expect(
        "401 before the route's role",
        send(HttpMethod.DELETE, unknownDraftPath(), Request.with(null).group("x")),
        401,
        null);
    // No group step refuses: a malformed header, a missing header, a group the token is not bound
    // to and a token that over-claims reach the route's role rule, which refuses on the token's
    // own roles.
    for (String[] groups :
        new String[][] {{"x"}, {}, {PLATFORM_GROUP}, {ORDINARY_GROUP, ORDINARY_GROUP}}) {
      steps.expect(
          "route role on the token's roles, header " + List.of(groups),
          send(HttpMethod.DELETE, unknownDraftPath(), Request.with(roles("busops")).group(groups)),
          403,
          "FORBIDDEN",
          "INSUFFICIENT_ROLE");
    }
    // The route's role before the 415, the 415 before the field rule, a body refused as it is
    // read before the field rule, the field rule before the If-Match checks.
    steps.expect(
        "403 role before 415",
        post(
            SPEC_BASE + "/hub",
            Request.with(roles("busops")).group("x").contentType("text/plain").body("{}")),
        403,
        "FORBIDDEN",
        "INSUFFICIENT_ROLE");
    steps.expect(
        "415 before the field rule",
        send(
            HttpMethod.PUT,
            unknownDraftPath(),
            Request.with(roles("busops"))
                .contentType("text/plain")
                .body("{\"lifecycleStatus\": \"ACTIVE\"}")),
        415,
        "UNSUPPORTED_MEDIA_TYPE");
    steps.expect(
        "400 body before the field rule",
        send(
            HttpMethod.PUT,
            unknownDraftPath(),
            Request.with(roles("busops")).body("{\"lifecycleStatus\": ")),
        400,
        "BAD_REQUEST");
    steps.expect(
        "422 surrogate before the field rule",
        send(
            HttpMethod.PUT,
            unknownDraftPath(),
            Request.with(roles("busops"))
                .body("{\"lifecycleStatus\": \"ACTIVE\", \"a\\ud800b\": 1}")),
        422,
        "VALIDATION_FAILED");
    steps.expect(
        "403 field rule before 428",
        send(
            HttpMethod.PUT,
            unknownDraftPath(),
            Request.with(roles("busops")).body("{\"lifecycleStatus\": \"ACTIVE\"}")),
        403,
        "FORBIDDEN",
        "INSUFFICIENT_ROLE");
    // No binding on create: a key the group does not hold is created.
    steps.served(
        "create of a key the group does not hold is served",
        post(
            SPEC_BASE,
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .body("{\"specKey\": \"" + uniqueKey("order-other") + "\"}")),
        201);
    // No binding on the stored key: a row of another key is not hidden, so 428 comes next.
    steps.expect(
        "428 for a row of another key, not 404",
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + hidden.draftId(),
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .body("{\"specKey\": \"" + hidden.specKey() + "\"}")),
        428,
        "PRECONDITION_REQUIRED");
    steps.expect(
        "a read of a row of another key is served",
        get(
            SPEC_BASE + "/draft/" + hidden.draftId(),
            Request.with(roles("busops")).group(ORDINARY_GROUP)),
        200,
        null);
    steps.expect(
        "428 before 412 and 422",
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + own.draftId(),
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .body("{\"specKey\": \"" + ORDINARY_KEY + "\"}")),
        428,
        "PRECONDITION_REQUIRED");
    steps.expect(
        "412 before 422",
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + own.draftId(),
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .ifMatch("\"never-the-current-tag\"")
                .body("{\"specKey\": \"" + ORDINARY_KEY + "\"}")),
        412,
        "PRECONDITION_FAILED");
    steps.expect(
        "422 last",
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + own.draftId(),
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .ifMatch(own.draftEtag())
                .body("{\"specKey\": \"" + ORDINARY_KEY + "\"}")),
        422,
        "VALIDATION_FAILED");
    steps.served(
        "the request with nothing wrong is served",
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + own.draftId(),
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .ifMatch(own.draftEtag())
                .body("{\"specKey\": \"" + ORDINARY_KEY + "\", \"name\": \"Order Control\"}")),
        200);
    steps.verify();
  }

  @Test
  @DisplayName("406: after the role rule and the 415, before the body is read, no row")
  void theSame406PlaceWithoutTheGroupSteps() {
    long rows = rowCount();
    Steps steps = new Steps();
    steps.expect(
        "401 before 406",
        post(SPEC_BASE, Request.with(null).header("Accept", "application/xml").body("{}")),
        401,
        null);
    steps.expect(
        "403 role before 406",
        post(
            SPEC_BASE + "/hub",
            Request.with(roles("busops")).header("Accept", "application/xml").body("{}")),
        403,
        "FORBIDDEN",
        "INSUFFICIENT_ROLE");
    steps.expect(
        "415 before 406",
        post(
            SPEC_BASE,
            Request.with(roles("busops"))
                .header("Accept", "application/xml")
                .contentType("text/plain")
                .body("{}")),
        415,
        "UNSUPPORTED_MEDIA_TYPE");
    steps.expect(
        "406 before the body is read",
        post(
            SPEC_BASE,
            Request.with(roles("busops"))
                .header("Accept", "application/xml")
                .body("{\"specKey\": ")),
        406,
        "NOT_ACCEPTABLE");
    steps.that("no row was added", rowCount() == rows);
    steps.verify();
  }

  @Test
  @DisplayName("Unknown route: without a token it is 401, with a token 404, with no group step")
  void anUnknownRouteWithNoTokenIs401() {
    String unknown = "/intentManagement/v5/nothing-here";
    Steps steps = new Steps();
    steps.expect("no token", get(unknown, Request.with(null)), 401, null);
    steps.expect(
        "a token, no header",
        get(unknown, Request.with(roles("busops"))),
        404,
        "RESOURCE_NOT_FOUND");
    steps.expect(
        "an unsupported method with a token",
        send(HttpMethod.PATCH, SPEC_BASE, Request.with(roles("busops")).body("{}")),
        405,
        "METHOD_NOT_ALLOWED");
    steps.verify();
    assertThat(steps.count()).isEqualTo(3);
  }
}

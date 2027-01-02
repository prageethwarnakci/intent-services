package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.functional.support.OrderOfChecksTestBase;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The order of the checks under group mode {@code enforce} (issue 1774, step 6; ID-AC-113; ID MS
 * Specification section 3.15, "Evaluation order"): request size (413), authentication (401), group
 * header (400, 403 GROUP_CONTEXT_REQUIRED), group entry and service token binding (403
 * GROUP_NOT_AUTHORIZED), token roles against the entry (403 GROUP_ROLE_MISMATCH), the route's role
 * rule (403 INSUFFICIENT_ROLE), the 415 of an unsupported Content-Type and a body refused as it is
 * read, the lifecycleStatus field rule (403 INSUFFICIENT_ROLE), the binding on create (403
 * GROUP_NOT_AUTHORIZED), the stored key (404), If-Match missing (428), If-Match stale (412), then
 * the lifecycle and validation rules. Each request below fails the check it is named for and every
 * later check it can also fail, so the answer shows which one comes first.
 *
 * <p>The 409 of ID-AC-018 and ID-AC-098 (lifecycle) and the waiting change of ID-AC-133 come after
 * the 412 and are tested in their own classes; the 422 of the validation rules is the last step
 * here.
 */
class OrderOfChecksEnforceFunctionalTest extends OrderOfChecksTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    registerRules(registry, "enforce");
  }

  private static String roles(String... roles) {
    return GroupTestTokens.withRoles(List.of(roles), PERSON);
  }

  @Test
  @DisplayName("Order: each adjacent pair of checks answers with the earlier one, under enforce")
  void theWholeOrderUnderEnforce() {
    Steps steps = new Steps();
    String hiddenKey = uniqueKey("order-hidden");
    Seeded hidden = seedDraft(hiddenKey, markerName("order"));
    Seeded own = seedDraft(ORDINARY_KEY, markerName("order"));

    // 413 before 401: too large, and no token.
    steps.expect(
        "413 before 401",
        post(SPEC_BASE, Request.with(null).group("x").body(oversizedBody())),
        413,
        "PAYLOAD_TOO_LARGE");
    // 401 before the group header: no token, and a malformed header.
    steps.expect(
        "401 before 400",
        send(HttpMethod.DELETE, unknownDraftPath(), Request.with(null).group("x")),
        401,
        null);
    // 400 before the later group steps and the route's role: the token cannot delete.
    steps.expect(
        "400 before 403 role",
        send(HttpMethod.DELETE, unknownDraftPath(), Request.with(roles("busops")).group("x")),
        400,
        "BAD_REQUEST",
        "GROUP_HEADER_MALFORMED");
    // 403 GROUP_CONTEXT_REQUIRED before the entry and the roles.
    steps.expect(
        "403 context before 403 role",
        send(HttpMethod.DELETE, unknownDraftPath(), Request.with(roles("busops"))),
        403,
        "FORBIDDEN",
        "GROUP_CONTEXT_REQUIRED");
    // The entry and binding before the roles of the token: a token not bound to the platform
    // group that also claims a role the entry lacks.
    steps.expect(
        "403 binding before 403 mismatch",
        send(
            HttpMethod.DELETE,
            unknownDraftPath(),
            Request.with(roles("busops", "devops")).group(PLATFORM_GROUP)),
        403,
        "FORBIDDEN",
        "GROUP_NOT_AUTHORIZED");
    // The mismatch before the route's role: bound token, an extra role, and a delete the entry
    // cannot do.
    steps.expect(
        "403 mismatch before 403 role",
        send(
            HttpMethod.DELETE,
            unknownDraftPath(),
            Request.with(boundToken(List.of("busops", "devops"))).group(PLATFORM_GROUP)),
        403,
        "FORBIDDEN",
        "GROUP_ROLE_MISMATCH");
    // The route's role before the row is read: no such draft, no If-Match.
    steps.expect(
        "403 role before 404 and 428",
        send(
            HttpMethod.DELETE,
            unknownDraftPath(),
            Request.with(boundToken(List.of("busops"))).group(PLATFORM_GROUP)),
        403,
        "FORBIDDEN",
        "INSUFFICIENT_ROLE");
    // The route's role before the 415.
    steps.expect(
        "403 role before 415",
        post(
            SPEC_BASE + "/hub",
            Request.with(boundToken(List.of("busops")))
                .group(PLATFORM_GROUP)
                .contentType("text/plain")
                .body("{}")),
        403,
        "FORBIDDEN",
        "INSUFFICIENT_ROLE");
    // The 415 before the field rule.
    steps.expect(
        "415 before the field rule",
        send(
            HttpMethod.PUT,
            unknownDraftPath(),
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .contentType("text/plain")
                .body("{\"lifecycleStatus\": \"ACTIVE\"}")),
        415,
        "UNSUPPORTED_MEDIA_TYPE");
    // A body refused as it is read before the field rule.
    steps.expect(
        "400 body before the field rule",
        send(
            HttpMethod.PUT,
            unknownDraftPath(),
            Request.with(roles("busops")).group(ORDINARY_GROUP).body("{\"lifecycleStatus\": ")),
        400,
        "BAD_REQUEST");
    steps.expect(
        "422 surrogate before the field rule",
        send(
            HttpMethod.PUT,
            unknownDraftPath(),
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .body("{\"lifecycleStatus\": \"ACTIVE\", \"a\\ud800b\": 1}")),
        422,
        "VALIDATION_FAILED");
    // The field rule before the row is read and before the If-Match checks.
    steps.expect(
        "403 field rule before 404 and 428",
        send(
            HttpMethod.PUT,
            unknownDraftPath(),
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .body("{\"lifecycleStatus\": \"ACTIVE\", \"specKey\": \"" + ORDINARY_KEY + "\"}")),
        403,
        "FORBIDDEN",
        "INSUFFICIENT_ROLE");
    // The binding on create before the validation of the body.
    steps.expect(
        "403 create key before 422",
        post(
            SPEC_BASE,
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .body("{\"specKey\": \"" + uniqueKey("order-other") + "\"}")),
        403,
        "FORBIDDEN",
        "GROUP_NOT_AUTHORIZED");
    // The stored key (404) before the missing If-Match and the validation of the body.
    steps.expect(
        "404 stored key before 428",
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + hidden.draftId(),
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .body("{\"specKey\": \"" + hiddenKey + "\"}")),
        404,
        "RESOURCE_NOT_FOUND");
    // 428 before the validation of the body.
    steps.expect(
        "428 before 422",
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + own.draftId(),
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .body("{\"specKey\": \"" + ORDINARY_KEY + "\"}")),
        428,
        "PRECONDITION_REQUIRED");
    // 412 before the validation of the body.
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
    // The validation of the body last; then the same request made valid is served.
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
    assertThat(steps.count()).as("the pairs of the order").isEqualTo(18);
  }

  // ---- 406 ----------------------------------------------------------------------------------

  private static final String UNMEETABLE = "application/xml";

  @Test
  @DisplayName("406: an Accept that cannot be met is answered before the body is read, no row")
  void anUnmeetableAcceptOnAMatchedWriteIs406BeforeTheBodyIsRead() {
    Seeded own = seedDraft(ORDINARY_KEY, markerName("order-406"));
    long rows = rowCount();
    long outbox = outboxRepository.count();
    String etag = rowOfDraft(own.draftId()).getEtag();
    Steps steps = new Steps();

    // A create with a valid body: 406, no row.
    steps.expect(
        "create",
        post(
            SPEC_BASE,
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .header("Accept", UNMEETABLE)
                .body("{\"specKey\": \"" + ORDINARY_KEY + "\", \"name\": \"Not Created\"}")),
        406,
        "NOT_ACCEPTABLE");
    // The body is not read: a body that would be refused as it is read is not refused.
    steps.expect(
        "create with a body that cannot be parsed",
        post(
            SPEC_BASE,
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .header("Accept", UNMEETABLE)
                .body("{\"specKey\": ")),
        406,
        "NOT_ACCEPTABLE");
    steps.expect(
        "create with an unpaired surrogate in a name",
        post(
            SPEC_BASE,
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .header("Accept", UNMEETABLE)
                .body("{\"a\\ud800b\": 1}")),
        406,
        "NOT_ACCEPTABLE");
    // The resource is not read: an unknown draft is not a 404, no If-Match is not a 428.
    steps.expect(
        "replace of an unknown draft",
        send(
            HttpMethod.PUT,
            unknownDraftPath(),
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .header("Accept", UNMEETABLE)
                .body("{\"specKey\": \"" + ORDINARY_KEY + "\", \"name\": \"Not Replaced\"}")),
        406,
        "NOT_ACCEPTABLE");
    steps.expect(
        "replace of an own draft with a matching If-Match",
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + own.draftId(),
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .header("Accept", UNMEETABLE)
                .ifMatch(own.draftEtag())
                .body("{\"specKey\": \"" + ORDINARY_KEY + "\", \"name\": \"Not Replaced\"}")),
        406,
        "NOT_ACCEPTABLE");
    steps.expect(
        "patch of an own draft",
        send(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + own.draftId(),
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .header("Accept", UNMEETABLE)
                .ifMatch(own.draftEtag())
                .body("{\"name\": \"Not Patched\"}")),
        406,
        "NOT_ACCEPTABLE");
    // The field rule is behind it as well: this request would be 403 INSUFFICIENT_ROLE.
    steps.expect(
        "the field rule is not reached",
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + own.draftId(),
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .header("Accept", UNMEETABLE)
                .ifMatch(own.draftEtag())
                .body("{\"specKey\": \"" + ORDINARY_KEY + "\", \"lifecycleStatus\": \"ACTIVE\"}")),
        406,
        "NOT_ACCEPTABLE");

    steps.that("no row was added", rowCount() == rows);
    steps.that("the own draft is unchanged", rowOfDraft(own.draftId()).getEtag().equals(etag));
    steps.that("nothing was added to the outbox", outboxRepository.count() == outbox);
    steps.verify();

    // The control: the same create with an acceptable header is served.
    Reply served =
        post(
            SPEC_BASE,
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .header("Accept", "application/json")
                .body("{\"specKey\": \"" + ORDINARY_KEY + "\", \"name\": \"Created\"}"));
    assertThat(served.status()).as(served.shortBody()).isEqualTo(201);
  }

  @Test
  @DisplayName("406: it comes after the route's role rule and the 415, and after the group steps")
  void the406ComesAfterThe415AndTheRoleRule() {
    Steps steps = new Steps();

    steps.expect(
        "401 before 406",
        post(
            SPEC_BASE,
            Request.with(null).group(ORDINARY_GROUP).header("Accept", UNMEETABLE).body("{}")),
        401,
        null);
    steps.expect(
        "403 context before 406",
        post(SPEC_BASE, Request.with(roles("busops")).header("Accept", UNMEETABLE).body("{}")),
        403,
        "FORBIDDEN",
        "GROUP_CONTEXT_REQUIRED");
    steps.expect(
        "403 binding before 406",
        post(
            SPEC_BASE,
            Request.with(roles("busops"))
                .group(PLATFORM_GROUP)
                .header("Accept", UNMEETABLE)
                .body("{}")),
        403,
        "FORBIDDEN",
        "GROUP_NOT_AUTHORIZED");
    steps.expect(
        "403 role before 406",
        post(
            SPEC_BASE + "/hub",
            Request.with(boundToken(List.of("busops")))
                .group(PLATFORM_GROUP)
                .header("Accept", UNMEETABLE)
                .body("{}")),
        403,
        "FORBIDDEN",
        "INSUFFICIENT_ROLE");
    steps.expect(
        "415 before 406",
        post(
            SPEC_BASE,
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .header("Accept", UNMEETABLE)
                .contentType("text/plain")
                .body("{}")),
        415,
        "UNSUPPORTED_MEDIA_TYPE");
    steps.expect(
        "406 when every earlier check passes",
        post(
            SPEC_BASE,
            Request.with(roles("busops"))
                .group(ORDINARY_GROUP)
                .header("Accept", UNMEETABLE)
                .body("{}")),
        406,
        "NOT_ACCEPTABLE");
    steps.verify();
  }

  // ---- unknown route, unsupported method ------------------------------------------------------

  @Test
  @DisplayName("Unknown route: without a token it is 401, with a token 404 after the group steps")
  void anUnknownRouteWithNoTokenIs401() {
    String unknown = "/intentManagement/v5/nothing-here";
    Steps steps = new Steps();

    steps.expect("no token", get(unknown, Request.with(null)), 401, null);
    steps.expect(
        "no token, a valid group",
        get(unknown, Request.with(null).group(ORDINARY_GROUP)),
        401,
        null);
    steps.expect(
        "a token, no header: the group steps come first",
        get(unknown, Request.with(roles("busops"))),
        403,
        "FORBIDDEN",
        "GROUP_CONTEXT_REQUIRED");
    steps.expect(
        "a token and a group not bound: the group steps come first",
        get(unknown, Request.with(roles("busops")).group(PLATFORM_GROUP)),
        403,
        "FORBIDDEN",
        "GROUP_NOT_AUTHORIZED");
    steps.expect(
        "a token and a valid group",
        get(unknown, Request.with(roles("busops")).group(ORDINARY_GROUP)),
        404,
        "RESOURCE_NOT_FOUND");
    steps.expect(
        "an unsupported method needs the token first",
        send(HttpMethod.PATCH, SPEC_BASE, Request.with(null).group(ORDINARY_GROUP).body("{}")),
        401,
        null);
    steps.expect(
        "an unsupported method needs the group steps",
        send(HttpMethod.PATCH, SPEC_BASE, Request.with(roles("busops")).body("{}")),
        403,
        "FORBIDDEN",
        "GROUP_CONTEXT_REQUIRED");
    steps.expect(
        "an unsupported method with a token and a valid group",
        send(
            HttpMethod.PATCH,
            SPEC_BASE,
            Request.with(roles("busops")).group(ORDINARY_GROUP).body("{}")),
        405,
        "METHOD_NOT_ALLOWED");
    steps.verify();
  }
}

package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.RawReply;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Reply;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Request;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/**
 * What no group mode changes (OpenSpec change {@code id-ms-group-authorization-phase-2-observe},
 * tasks 2.3 and 2.5; capability {@code id-ms-group-context-filter}, requirements "The header
 * contract and the routes outside the check" and "One mode rule"; ADR-021 11.5 and 11.6, "Unchanged
 * paths"): the same cases run in {@code off}, {@code observe} and {@code enforce}.
 *
 * <p>These cases pass on the code before the group-context filter exists and must keep passing;
 * they guard the filter against changing an answer that is not its to change. A test class
 * implements this interface by extending one of the group bases, which already provide the public
 * methods the contract asks for. {@link #configuredGroup()} names a group that every rules file of
 * the group fixtures holds with the role {@code busops}.
 */
public interface GroupModeIndependentContract {

  String BASE = GroupFunctionalTestBase.SPEC_BASE;
  ObjectMapper JSON = new ObjectMapper();

  Reply send(HttpMethod method, String path, Request request);

  RawReply rawGet(String target, String token);

  long auditRowCount();

  List<com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord> rowsFor(
      String correlationId);

  default String configuredGroup() {
    return "g1";
  }

  private String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), "mode-independent-caller");
  }

  private JsonNode body(Reply reply) {
    try {
      return JSON.readTree(reply.body());
    } catch (Exception e) {
      throw new IllegalStateException("not JSON: " + reply.body(), e);
    }
  }

  // ---- the routes outside the check -------------------------------------------------------------

  @Test
  @DisplayName("Mode-independent: the probes are served with or without a token and no header")
  default void theProbesAreServedWithNoHeader() {
    for (String probe : List.of("/health", "/ready")) {
      Reply withToken = send(HttpMethod.GET, probe, Request.with(busops()));
      Reply withoutToken = send(HttpMethod.GET, probe, Request.with(null));

      assertThat(withToken.status()).as("%s with a token", probe).isEqualTo(200);
      assertThat(withoutToken.status()).as("%s without a token", probe).isEqualTo(200);
      assertThat(rowsFor(withToken.correlationId())).as("%s with a token", probe).isEmpty();
      assertThat(rowsFor(withoutToken.correlationId())).as("%s without", probe).isEmpty();
    }
  }

  @Test
  @DisplayName("Mode-independent: a probe with a malformed or repeated header is served as before")
  default void theProbesIgnoreAnyHeader() {
    for (String probe : List.of("/health", "/ready")) {
      Reply malformed = send(HttpMethod.GET, probe, Request.with(busops()).group("not valid!"));
      Reply repeated = send(HttpMethod.GET, probe, Request.with(busops()).group("g1", "g2"));

      assertThat(malformed.status()).as("%s, malformed", probe).isEqualTo(200);
      assertThat(repeated.status()).as("%s, repeated", probe).isEqualTo(200);
      assertThat(rowsFor(malformed.correlationId())).isEmpty();
      assertThat(rowsFor(repeated.correlationId())).isEmpty();
    }
  }

  @Test
  @DisplayName(
      "Mode-independent: the error dispatch is served as before, with a token and no header")
  default void theErrorDispatchIsServedAsBefore() {
    // An invalid percent escape is refused by the container before any servlet runs; the container
    // then dispatches the error page /error through the security chain, with the Authorization
    // header of the original request still on it.
    long rowsBefore = auditRowCount();

    RawReply withToken = rawGet("/%zz", busops());
    RawReply withoutToken = rawGet("/%zz", null);

    assertThat(withToken.status()).isEqualTo(400).isEqualTo(withoutToken.status());
    assertThat(withToken.body()).doesNotContain("GROUP_").doesNotContain("FORBIDDEN");
    assertThat(withoutToken.body()).doesNotContain("GROUP_").doesNotContain("FORBIDDEN");
    assertThat(auditRowCount()).as("no group record for the error dispatch").isEqualTo(rowsBefore);
  }

  // ---- a request with no valid token is 401
  // ------------------------------------------------------

  @Test
  @DisplayName("Mode-independent: no token on a protected route is 401, whatever the header")
  default void noTokenIsUnauthorisedWhateverTheHeader() {
    List<List<String>> headerSets =
        List.of(List.of(), List.of(configuredGroup()), List.of("not valid!"), List.of("g1", "g2"));
    for (List<String> lines : headerSets) {
      Reply reply =
          send(
              HttpMethod.GET,
              BASE + "?offset=0&limit=20",
              Request.with(null).group(lines.toArray(String[]::new)));

      assertThat(reply.status()).as("header lines %s", lines).isEqualTo(401);
      assertThat(body(reply).path("reason").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
      assertThat(reply.header("WWW-Authenticate")).isEqualTo("Bearer");
      assertThat(rowsFor(reply.correlationId()))
          .as("no group record for a request that was never authenticated (header lines %s)", lines)
          .allSatisfy(row -> assertThat(row.getGroupId()).isNull());
    }
  }

  @Test
  @DisplayName("Mode-independent: an invalid or expired token is 401, whatever the header")
  default void anInvalidTokenIsUnauthorisedWhateverTheHeader() {
    String wrongAudience =
        FunctionalTestJwtSupport.token(
            List.of("busops"),
            "https://example-oex.test",
            "some-other-audience",
            Instant.now().plusSeconds(3600));
    String expired =
        FunctionalTestJwtSupport.token(
            List.of("busops"),
            "https://example-oex.test",
            "intent-definition-ms",
            Instant.now().minusSeconds(3600));

    for (String token : List.of(wrongAudience, expired, "not-a-jwt")) {
      for (String header : List.of(configuredGroup(), "not valid!")) {
        Reply reply =
            send(HttpMethod.GET, BASE + "?offset=0&limit=20", Request.with(token).group(header));

        assertThat(reply.status()).isEqualTo(401);
        assertThat(body(reply).path("reason").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
      }
    }
  }

  // ---- a role denial that is not the group's is still INSUFFICIENT_ROLE
  // ----------------------------

  @Test
  @DisplayName("Mode-independent: a route matcher denial is 403 INSUFFICIENT_ROLE")
  default void aMatcherDenialIsInsufficientRole() {
    // busops may not delete a draft: the route is devops only.
    Reply denied =
        send(
            HttpMethod.DELETE,
            BASE + "/draft/mode-independent-draft",
            Request.with(busops()).group(configuredGroup()).ifMatch("\"x\""));
    // The negative half: devops is allowed through the matcher (the draft does not exist).
    Reply allowed =
        send(
            HttpMethod.DELETE,
            BASE + "/draft/mode-independent-draft",
            Request.with(GroupTestTokens.withRoles(List.of("devops"), "mode-independent-caller"))
                .group("g2")
                .ifMatch("\"x\""));

    assertThat(denied.status()).isEqualTo(403);
    assertThat(body(denied).path("reason").asText()).isEqualTo("INSUFFICIENT_ROLE");
    assertThat(allowed.status()).isNotEqualTo(403);
  }

  @Test
  @DisplayName("Mode-independent: the lifecycleStatus field rule is 403 INSUFFICIENT_ROLE")
  default void theFieldRuleDenialIsInsufficientRole() {
    String withActivation =
        "{\"specKey\": \"mode-independent\", \"name\": \"X\", \"lifecycleStatus\": \"ACTIVE\"}";
    String withoutActivation = "{\"specKey\": \"mode-independent\", \"name\": \"X\"}";

    Reply denied =
        send(
            HttpMethod.PUT,
            BASE + "/draft/mode-independent-draft",
            Request.with(busops()).group(configuredGroup()).ifMatch("\"x\"").body(withActivation));
    // The negative half: without the field the same caller passes the rule (the draft is unknown).
    Reply allowed =
        send(
            HttpMethod.PUT,
            BASE + "/draft/mode-independent-draft",
            Request.with(busops())
                .group(configuredGroup())
                .ifMatch("\"x\"")
                .body(withoutActivation));

    assertThat(denied.status()).isEqualTo(403);
    assertThat(body(denied).path("reason").asText()).isEqualTo("INSUFFICIENT_ROLE");
    assertThat(allowed.status()).isNotEqualTo(403);
  }
}

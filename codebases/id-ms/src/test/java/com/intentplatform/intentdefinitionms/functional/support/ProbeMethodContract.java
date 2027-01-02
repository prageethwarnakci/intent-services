package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Reply;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Request;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Any method other than GET on a probe is checked like any other route (a token, and under group
 * mode enforce a group header) and then answers 405 METHOD_NOT_ALLOWED with the common error body
 * (acceptance criterion ID-AC-033; ID MS specification sections 2.3 and 3.15). HEAD is included.
 * GET stays open in every mode.
 */
public interface ProbeMethodContract {

  Reply sendOnce(String method, String target, Request request);

  Mode mode();

  private static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), "probe-method-caller");
  }

  @ParameterizedTest(name = "{0} on a probe with no token is 401")
  @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"})
  @DisplayName("aNonGetMethodOnAProbeWithoutATokenIs401")
  default void aNonGetMethodOnAProbeWithoutATokenIs401(String method) {
    for (String target : List.of("/health", "/ready")) {
      Reply reply = sendOnce(method, target, Request.with(null).group("g1"));
      assertThat(reply.status()).as("%s %s", method, target).isEqualTo(401);
    }
  }

  @ParameterizedTest(name = "{0} on a probe with a token and a valid group is 405")
  @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE", "OPTIONS"})
  @DisplayName("aNonGetMethodOnAProbeWithATokenIs405")
  default void aNonGetMethodOnAProbeWithATokenIs405(String method) {
    for (String target : List.of("/health", "/ready")) {
      Reply reply = sendOnce(method, target, Request.with(busops()).group("g1"));
      assertThat(reply.status()).as("%s %s: %s", method, target, reply.shortBody()).isEqualTo(405);
    }
  }

  @Test
  @DisplayName("headOnAProbeWithATokenIs405")
  default void headOnAProbeWithATokenIs405() {
    for (String target : List.of("/health", "/ready")) {
      Reply reply = sendOnce("HEAD", target, Request.with(busops()).group("g1"));
      assertThat(reply.status()).as("HEAD %s", target).isEqualTo(405);
    }
  }

  @Test
  @DisplayName("underEnforceANonGetProbeWithoutAHeaderIs403GroupContextRequired")
  default void underEnforceANonGetProbeWithoutAHeaderIs403GroupContextRequired() {
    if (mode() != Mode.ENFORCE) {
      return;
    }
    for (String method : List.of("POST", "PUT", "PATCH", "DELETE", "OPTIONS")) {
      Reply reply = sendOnce(method, "/health", Request.with(busops()));
      assertThat(reply.status()).as(method).isEqualTo(403);
      assertThat(reply.body()).contains("GROUP_CONTEXT_REQUIRED");
    }
    Reply head = sendOnce("HEAD", "/ready", Request.with(busops()));
    assertThat(head.status()).as("HEAD").isEqualTo(403);
  }

  @ParameterizedTest(name = "GET {0} stays open with no token and no header")
  @ValueSource(strings = {"/health", "/ready"})
  @DisplayName("getProbesStayOpenInEveryMode")
  default void getProbesStayOpenInEveryMode(String target) {
    Reply reply = sendOnce("GET", target, Request.with(null));
    assertThat(reply.status()).as("GET %s", target).isNotIn(401, 403, 405);
  }

  @Test
  @DisplayName("the405CarriesTheCommonErrorBody")
  default void the405CarriesTheCommonErrorBody() {
    Reply reply = sendOnce("POST", "/health", Request.with(busops()).group("g1"));
    assertThat(reply.status()).isEqualTo(405);
    JsonNode body = readBody(reply);
    assertThat(body.path("code").asText()).isEqualTo("METHOD_NOT_ALLOWED");
    assertThat(body.path("reason").asText()).isEqualTo("METHOD_NOT_ALLOWED");
    assertThat(body.path("status").asInt()).isEqualTo(405);
    assertThat(body.path("@type").asText()).isEqualTo("Error");
    assertThat(body.path("message").asText()).isNotBlank();
    assertThat(reply.header("Allow")).contains("GET");
  }

  private static JsonNode readBody(Reply reply) {
    try {
      return new com.fasterxml.jackson.databind.ObjectMapper().readTree(reply.body());
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }
}

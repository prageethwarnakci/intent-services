package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

/**
 * Real-HTTP coverage of a {@code HEAD} request on the specification and hub routes (ID MS
 * specification 2.1, ID-AC-014): it is authorised by the role rule of the {@code GET} of the same
 * route and answered as that {@code GET}, with no body. The servlet container drops the body of a
 * {@code HEAD} response, which an in-process request does not show, so the empty body is asserted
 * here; the role rules themselves are covered request by request in {@code SecurityConfigTest}.
 */
class HeadRequestsFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  static Stream<Arguments> callersWithListedRole() {
    return Stream.of(
        Arguments.of(SPEC_BASE, "busops"),
        Arguments.of(SPEC_BASE, "devops"),
        Arguments.of(SPEC_BASE + "/draft/head-fixture-1", "busops"),
        Arguments.of(SPEC_BASE + "/draft/head-fixture-1", "devops"),
        Arguments.of(SPEC_BASE + "/head-fixture-1", "busops"),
        Arguments.of(SPEC_BASE + "/head-fixture-1", "devops"),
        Arguments.of(SPEC_BASE + "/hub/head-fixture-1", "hubops"),
        Arguments.of(SPEC_BASE + "/hub/head-fixture-1", "devops"));
  }

  static Stream<Arguments> callersWithoutListedRole() {
    return Stream.of(
        Arguments.of(SPEC_BASE, "hubops"),
        Arguments.of(SPEC_BASE, "readonly"),
        Arguments.of(SPEC_BASE + "/draft/head-fixture-1", "hubops"),
        Arguments.of(SPEC_BASE + "/draft/head-fixture-1", "readonly"),
        Arguments.of(SPEC_BASE + "/head-fixture-1", "hubops"),
        Arguments.of(SPEC_BASE + "/head-fixture-1", "readonly"),
        Arguments.of(SPEC_BASE + "/hub/head-fixture-1", "busops"),
        Arguments.of(SPEC_BASE + "/hub/head-fixture-1", "readonly"));
  }

  static Stream<String> readPaths() {
    return Stream.of(
        SPEC_BASE,
        SPEC_BASE + "/draft/head-fixture-1",
        SPEC_BASE + "/head-fixture-1",
        SPEC_BASE + "/hub/head-fixture-1");
  }

  @ParameterizedTest(name = "HEAD {0} by {1} has the status of GET and no body")
  @MethodSource("callersWithListedRole")
  void headByCallerWithListedRoleHasTheStatusOfGetAndNoBody(String path, String role) {
    ResponseEntity<String> getResponse = exchange(HttpMethod.GET, path, role);
    ResponseEntity<String> headResponse = exchange(HttpMethod.HEAD, path, role);

    assertThat(getResponse.getStatusCode().value()).as("GET status").isNotIn(401, 403);
    assertThat(getResponse.getBody()).as("GET body").isNotEmpty();
    assertThat(headResponse.getStatusCode())
        .as("HEAD status")
        .isEqualTo(getResponse.getStatusCode());
    assertThat(headResponse.getBody()).as("HEAD body").isNullOrEmpty();
    for (String name :
        List.of(
            HttpHeaders.CONTENT_TYPE,
            HttpHeaders.CONTENT_LANGUAGE,
            "X-Platform-Extension",
            "X-Total-Count")) {
      assertThat(headResponse.getHeaders().getFirst(name))
          .as("HEAD header %s", name)
          .isEqualTo(getResponse.getHeaders().getFirst(name));
    }
  }

  @ParameterizedTest(name = "HEAD {0} by {1} is refused like GET, with no body")
  @MethodSource("callersWithoutListedRole")
  void headByCallerWithoutListedRoleIsRefusedLikeGetWithNoBody(String path, String role) {
    ResponseEntity<String> getResponse = exchange(HttpMethod.GET, path, role);
    ResponseEntity<String> headResponse = exchange(HttpMethod.HEAD, path, role);

    assertThat(getResponse.getStatusCode().value()).as("GET status").isEqualTo(403);
    assertThat(headResponse.getStatusCode().value()).as("HEAD status").isEqualTo(403);
    assertThat(headResponse.getHeaders().getFirst("X-Platform-Extension"))
        .as("HEAD X-Platform-Extension")
        .isEqualTo("true");
    assertThat(headResponse.getHeaders().getFirst("X-Total-Count"))
        .as("HEAD X-Total-Count")
        .isNull();
    assertThat(headResponse.getBody()).as("HEAD body").isNullOrEmpty();
  }

  @ParameterizedTest(name = "HEAD {0} without a token is refused like GET")
  @MethodSource("readPaths")
  void headWithoutTokenIsRefusedLikeGet(String path) {
    ResponseEntity<String> getResponse = exchange(HttpMethod.GET, path, null);
    ResponseEntity<String> headResponse = exchange(HttpMethod.HEAD, path, null);

    assertThat(getResponse.getStatusCode().value()).as("GET status").isEqualTo(401);
    assertThat(headResponse.getStatusCode().value()).as("HEAD status").isEqualTo(401);
    assertThat(headResponse.getBody()).as("HEAD body").isNullOrEmpty();
  }

  /** Sends the request as a caller with the given role; a null role sends no token. */
  private ResponseEntity<String> exchange(HttpMethod method, String path, String role) {
    HttpEntity<?> request =
        role == null ? HttpEntity.EMPTY : withAuth(FunctionalTestJwtSupport.token(List.of(role)));
    return restTemplate.exchange(url(path), method, request, String.class);
  }
}

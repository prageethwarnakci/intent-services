package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupOffFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;

/**
 * A {@code HEAD} on the paths {@code /intentSpecification/hub} and {@code
 * /intentSpecification/draft} is answered as the {@code GET} of the same path (ID MS specification
 * 2.1, ID-AC-014; OpenSpec change {@code id-ms-head-requests-role-rules}, task 4.1). Neither path
 * is a route of its own for a read: each is one segment under the specification base, so it meets
 * the rule of {@code /intentSpecification/{id}} (the identifier is the word {@code hub} or {@code
 * draft}), which lists {@code busops} and {@code devops}. The paths with a second segment ({@code
 * /hub/{id}} and {@code /draft/{draftId}}) have rules of their own that the one-segment paths do
 * not meet, which is what these cases pin for {@code HEAD} as for {@code GET}.
 *
 * <p>The application runs with the {@code roles-off} rules, so the token's roles decide.
 */
class HeadRequestsSingleSegmentPathsFunctionalTest extends GroupOffFunctionalTestBase {

  private static final String CALLER = "head-single-segment-caller";

  static Stream<Arguments> pathsAndCallers() {
    return Stream.of("hub", "draft")
        .flatMap(
            segment ->
                Stream.of(
                    // The rule of /{id} lists busops and devops; a spec by that name does not
                    // exist.
                    Arguments.of(SPEC_BASE + "/" + segment, "busops", 404),
                    Arguments.of(SPEC_BASE + "/" + segment, "devops", 404),
                    Arguments.of(SPEC_BASE + "/" + segment, "hubops", 403),
                    Arguments.of(SPEC_BASE + "/" + segment, "readonly", 403)));
  }

  @ParameterizedTest(name = "HEAD {0} by {1} answers {2}, as GET does")
  @MethodSource("pathsAndCallers")
  void headOnASingleSegmentPathAnswersLikeGet(String path, String role, int status) {
    String token = GroupTestTokens.withRoles(List.of(role), CALLER);

    Reply get = send(HttpMethod.GET, path, Request.with(token));
    Reply head = send(HttpMethod.HEAD, path, Request.with(token));

    assertThat(get.status()).as("GET status: %s", get.shortBody()).isEqualTo(status);
    assertThat(head.status()).as("HEAD status").isEqualTo(status);
    assertThat(head.header("X-Platform-Extension")).isEqualTo(get.header("X-Platform-Extension"));
    assertThat(head.header("Content-Type")).isEqualTo(get.header("Content-Type"));
    assertThat(head.body()).as("HEAD body").isNullOrEmpty();
  }

  @ParameterizedTest(name = "HEAD {0} without a token is refused like GET")
  @ValueSource(strings = {SPEC_BASE + "/hub", SPEC_BASE + "/draft"})
  void headOnASingleSegmentPathWithoutATokenIsRefusedLikeGet(String path) {
    Reply get = send(HttpMethod.GET, path, Request.with(null));
    Reply head = send(HttpMethod.HEAD, path, Request.with(null));

    assertThat(get.status()).as("GET status").isEqualTo(401);
    assertThat(head.status()).as("HEAD status").isEqualTo(401);
    assertThat(head.body()).as("HEAD body").isNullOrEmpty();
  }
}

package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.functional.support.PlatformBindingFunctionalTestBase;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The platform group under {@code off} (issue 1774, step 4; ID MS Specification section 3.15,
 * "Modes"; ID-AC-033 off clause). There is no group check at all: the header is ignored, the
 * token's roles decide as before, and a read or list writes no audit record, whether or not the
 * token is bound to the platform entry it names.
 */
class GroupPlatformBindingOffFunctionalTest extends PlatformBindingFunctionalTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    registerRules(registry, "off");
  }

  static Stream<Arguments> tokens() {
    return Stream.of(
        Arguments.of("bound", boundToken()),
        Arguments.of("bound, with an extra role", boundToken(List.of("busops", "devops"))),
        Arguments.of("a sub not listed", personToken()),
        Arguments.of("iss differs from sub", issDiffersFromSubToken()),
        Arguments.of("another listed service", otherServiceToken()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("tokens")
  @DisplayName("Off: the platform header is ignored, the token's roles decide, no audit record")
  void underOffThePlatformHeaderIsIgnored(String description, String token) {
    Reply reply = list(Request.with(token).group(PLATFORM_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(rowsFor(reply.correlationId())).as("a list writes no audit record").isEmpty();
  }

  @Test
  @DisplayName(
      "Off: a token with no role is 403 INSUFFICIENT_ROLE whatever platform group it names")
  void underOffATokenWithNoRoleIsInsufficientRole() {
    Reply person =
        list(Request.with(GroupTestTokens.withoutRolesClaim(PERSON)).group(PLATFORM_GROUP));
    Reply service =
        list(Request.with(serviceTokenWithoutRolesClaim(PLATFORM_PEER)).group(PLATFORM_GROUP));

    assertSecurityErrorResponse(person, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    assertSecurityErrorResponse(service, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
  }

  @Test
  @DisplayName("Off: a person's devops token creates a key no entry names, the header ignored")
  void underOffACreateIsDecidedByTheTokenAlone() {
    String key = uniqueKey("off-platform");

    Reply reply =
        post(
            SPEC_BASE,
            Request.with(GroupTestTokens.withRoles(List.of("devops"), PERSON))
                .group(PLATFORM_GROUP)
                .body("{\"specKey\": \"" + key + "\", \"name\": \"Off Create\"}"));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
  }
}

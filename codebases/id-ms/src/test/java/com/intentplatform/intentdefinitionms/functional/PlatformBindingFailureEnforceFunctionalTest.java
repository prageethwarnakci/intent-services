package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.PLATFORM_GROUP;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.SERVICE;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.serviceToken;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.functional.support.GroupBindingFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.PlatformBindingFailureInjection;
import com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A runtime exception injected into the binding check under {@code enforce} (OpenSpec change {@code
 * id-ms-group-authorization-phase-4-peer-and-platform}, task 2.4).
 */
@Import(PlatformBindingFailureInjection.Config.class)
class PlatformBindingFailureEnforceFunctionalTest extends GroupBindingFunctionalTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    PlatformBindingRules.register(registry, PlatformBindingRules.ENFORCE);
  }

  @AfterEach
  void disarm() {
    PlatformBindingFailureInjection.disarm();
  }

  private static Request bound() {
    return Request.with(serviceToken(SERVICE, "devops")).group(PLATFORM_GROUP);
  }

  @Test
  @DisplayName("Failure under enforce: the governed 500, the platform group is not honoured")
  void aFailedCheckIsTheGovernedFiveHundred() {
    PlatformBindingFailureInjection.arm();

    Reply reply = list(bound());

    assertSecurityErrorResponse(reply, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    assertThat(PlatformBindingFailureInjection.reached()).isPositive();
    assertThat(reply.header("X-Total-Count")).as("no list was served").isNull();
    assertThat(reply.body()).doesNotContain("injected");
    List<ILoggingEvent> errors = logs.events("GroupContextFilter", Level.ERROR);
    assertThat(errors).hasSize(1);
    assertThat(errors.get(0).getFormattedMessage())
        .matches(
            "Group check failed, the request is refused: stage=token_binding errorType=InjectedFailure"
                + " correlationId="
                + reply.correlationId());
    assertThat(errors.get(0).getThrowableProxy()).isNull();
  }

  @Test
  @DisplayName("Failure under enforce: a create is refused and nothing is created")
  void aFailedCheckCreatesNothing() {
    long recordsBefore = recordRepository.count();
    PlatformBindingFailureInjection.arm();

    Reply reply =
        post(
            SPEC_BASE,
            bound().body(GroupAuthorizationFixtures.createBody(uniqueKey("platform-failure"))));

    assertSecurityErrorResponse(reply, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    assertThat(recordRepository.count()).isEqualTo(recordsBefore);
  }

  @Test
  @DisplayName("Failure under enforce: the control, nothing injected and the check is reached")
  void withNothingInjectedTheBoundRequestIsServed() {
    PlatformBindingFailureInjection.requireSeam();

    Reply reply = list(bound());

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(PlatformBindingFailureInjection.reached()).isPositive();
  }
}

package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.PLATFORM_GROUP;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.SERVICE;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.serviceToken;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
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
 * A runtime exception injected into the binding check under {@code observe} (OpenSpec change {@code
 * id-ms-group-authorization-phase-4-peer-and-platform}, task 2.4).
 */
@Import(PlatformBindingFailureInjection.Config.class)
class PlatformBindingFailureObserveFunctionalTest extends GroupBindingFunctionalTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    PlatformBindingRules.register(registry, PlatformBindingRules.OBSERVE);
  }

  @AfterEach
  void disarm() {
    PlatformBindingFailureInjection.disarm();
  }

  private static Request bound() {
    return Request.with(serviceToken(SERVICE, "devops")).group(PLATFORM_GROUP);
  }

  @Test
  @DisplayName("Failure under observe: the request is served as before and the failure is logged")
  void aFailedCheckIsLoggedAndTheRequestProceeds() {
    PlatformBindingFailureInjection.arm();

    Reply reply = list(bound());

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(PlatformBindingFailureInjection.reached()).isPositive();
    List<ILoggingEvent> warnings = logs.events("GroupContextFilter", Level.WARN);
    assertThat(warnings).hasSize(1);
    assertThat(warnings.get(0).getFormattedMessage())
        .matches(
            "Group check failed, the request goes on as before: stage=token_binding"
                + " errorType=InjectedFailure correlationId="
                + reply.correlationId());
    assertThat(warnings.get(0).getThrowableProxy()).isNull();
    assertThat(logs.events("GroupContextFilter", Level.ERROR)).isEmpty();
  }
}

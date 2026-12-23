package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection.Stage;
import com.intentplatform.intentdefinitionms.functional.support.GroupInjectionObserveFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * An unexpected failure in the evaluation under {@code observe} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.7; capability {@code
 * id-ms-group-context-filter}, requirement "An unexpected failure never continues as allowed",
 * scenario "Failure injected under observe"): the response is the one it was before the filter, the
 * failure is logged and the request is not refused. The authority replacement happens under {@code
 * enforce} only, so under {@code observe} its seam is never reached. The extra list count is in the
 * list tests (tasks 2.11 and 2.12).
 */
class GroupFilterFailureInjectionObserveFunctionalTest
    extends GroupInjectionObserveFunctionalTestBase {

  private static final String CALLER = "observe-injection-caller";

  private static String devops() {
    return GroupTestTokens.withRoles(List.of("devops"), CALLER);
  }

  private static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  @ParameterizedTest(name = "a failure in the {0} is logged and the read is served")
  @EnumSource(
      value = Stage.class,
      names = {"HEADER", "POLICY_LOOKUP", "ROLE_RESOLUTION"})
  @DisplayName("Observe: a failure in the evaluation is logged and the response is today's")
  void aFailureInTheEvaluationIsLoggedAndTheResponseIsTodays(Stage stage) {
    GroupFailureInjection.arm(stage);

    Reply reply = list(Request.with(busops()).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.body()).doesNotContain("INTERNAL_ERROR").doesNotContain("GROUP_");
    assertThat(GroupFailureInjection.reached(stage)).isPositive();
    assertThat(logs.failureLogged("InjectedFailure"))
        .as("the failure in the %s is logged at WARN or above", stage)
        .isTrue();
  }

  @ParameterizedTest(name = "a failure in the {0} does not stop a create")
  @EnumSource(
      value = Stage.class,
      names = {"HEADER", "POLICY_LOOKUP", "ROLE_RESOLUTION"})
  @DisplayName("Observe: a failure in the evaluation does not refuse a state change")
  void aFailureInTheEvaluationDoesNotRefuseAStateChange(Stage stage) {
    long recordsBefore = recordRepository.count();
    GroupFailureInjection.arm(stage);

    Reply created = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);

    assertThat(created.status()).as(created.shortBody()).isEqualTo(201);
    assertThat(recordRepository.count()).isEqualTo(recordsBefore + 1);
    assertThat(logs.failureLogged("InjectedFailure")).isTrue();
  }

  @ParameterizedTest(name = "a failure in the {0} is logged with its stage and class only")
  @EnumSource(
      value = Stage.class,
      names = {"HEADER", "POLICY_LOOKUP", "ROLE_RESOLUTION"})
  @DisplayName("Observe: the WARN line names the stage, the class and the correlation id only")
  void theWarnLineNamesTheStageTheClassAndTheCorrelationIdOnly(Stage stage) {
    GroupFailureInjection.arm(stage);

    Reply reply = list(Request.with(busops()).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    List<ILoggingEvent> warnings = logs.events("GroupContextFilter", Level.WARN);
    assertThat(warnings).as("one WARN line for the one failed evaluation").hasSize(1);
    // The whole message is compared, so nothing else is in it: no exception message, no group id,
    // no caller identity and no token role.
    assertThat(warnings.get(0).getFormattedMessage())
        .isEqualTo(
            "Group check failed, the request goes on as before: stage="
                + stageWord(stage)
                + " errorType=InjectedFailure correlationId="
                + reply.correlationId());
    assertThat(warnings.get(0).getThrowableProxy())
        .as("no stack trace, which would carry the exception message")
        .isNull();
    assertThat(logs.events("GroupContextFilter", Level.ERROR)).isEmpty();
    assertThat(logs.lines())
        .as("the message of the injected failure is nowhere in the log")
        .noneMatch(line -> line.contains("injected failure"));
  }

  private static String stageWord(Stage stage) {
    return switch (stage) {
      case HEADER -> "header";
      case POLICY_LOOKUP -> "lookup";
      case ROLE_RESOLUTION -> "roles";
      default -> throw new IllegalArgumentException(stage.name());
    };
  }

  @Test
  @DisplayName("Observe: the authorities are not replaced, so that seam is never reached")
  void theAuthorityReplacementIsNeverReached() {
    GroupFailureInjection.arm(Stage.AUTHORITY_REPLACEMENT);

    Reply reply = list(Request.with(busops()).group(GROUP_ONE));

    assertThat(reply.status()).isEqualTo(200);
    assertThat(GroupFailureInjection.reached(Stage.AUTHORITY_REPLACEMENT)).isZero();
  }

  @Test
  @DisplayName("Observe: with nothing injected the evaluation seams are on the request path")
  void withNothingInjectedTheEvaluationSeamsAreOnThePath() {
    Reply reply = list(Request.with(busops()).group(GROUP_ONE));

    assertThat(reply.status()).isEqualTo(200);
    for (Stage stage : List.of(Stage.HEADER, Stage.POLICY_LOOKUP, Stage.ROLE_RESOLUTION)) {
      GroupFailureInjection.requireSeam(stage);
      assertThat(GroupFailureInjection.reached(stage)).as("the %s stage", stage).isPositive();
    }
    assertThat(logs.failureLogged("InjectedFailure")).isFalse();
  }
}

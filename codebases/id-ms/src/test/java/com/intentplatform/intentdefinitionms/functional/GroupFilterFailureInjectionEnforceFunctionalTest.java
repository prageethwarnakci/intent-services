package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection.Stage;
import com.intentplatform.intentdefinitionms.functional.support.GroupInjectionEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * An unexpected failure in the group check under {@code enforce} never continues as allowed
 * (OpenSpec change {@code id-ms-group-authorization-phase-2-observe}, task 2.6; capability {@code
 * id-ms-group-context-filter}, requirement "An unexpected failure never continues as allowed",
 * scenario "Failure injected under enforce"; ADR-021 11.6 as amended; ID MS specification 3.15
 * "Failure responses" and 4.4). A runtime exception is injected, one stage at a time, into the
 * header processing, the policy lookup, the role resolution and the authority replacement (the
 * binding check is in the binding tests, task 2.6); each answer is the governed {@code 500
 * INTERNAL_ERROR} with reason {@code UNEXPECTED_ERROR} and the common headers, nothing is created
 * or changed, the request never reaches the controller and the container's error page never
 * appears.
 *
 * <p>The mechanism and the production seams it needs are described in {@link
 * GroupFailureInjection}. The positive half is the same requests with nothing injected: they are
 * served, and every seam is on the request path.
 */
class GroupFilterFailureInjectionEnforceFunctionalTest
    extends GroupInjectionEnforceFunctionalTestBase {

  private static final String CALLER = "failure-injection-caller";

  private static String devops() {
    return GroupTestTokens.withRoles(List.of("devops"), CALLER);
  }

  private static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  @ParameterizedTest(name = "a failure in the {0} stops a create")
  @EnumSource(
      value = Stage.class,
      names = {"HEADER", "POLICY_LOOKUP", "ROLE_RESOLUTION", "AUTHORITY_REPLACEMENT"})
  @DisplayName("Fail closed: each injected failure is the governed 500 and nothing is created")
  void anInjectedFailureStopsACreate(Stage stage) {
    long recordsBefore = recordRepository.count();
    GroupFailureInjection.arm(stage);

    Reply reply = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);

    assertSecurityErrorResponse(reply, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    assertThat(reply.body()).doesNotContain("injected").doesNotContain("InjectedFailure");
    assertThat(GroupFailureInjection.reached(stage))
        .as("the %s stage is on the request path", stage)
        .isPositive();
    assertThat(recordRepository.count()).as("nothing was created").isEqualTo(recordsBefore);
  }

  @ParameterizedTest(name = "a failure in the {0} stores one failure record")
  @EnumSource(
      value = Stage.class,
      names = {"HEADER", "POLICY_LOOKUP", "ROLE_RESOLUTION", "AUTHORITY_REPLACEMENT"})
  @DisplayName("Fail closed: the group check's own 500 stores one UNEXPECTED_ERROR failure record")
  void anInjectedFailureStoresOneFailureRecord(Stage stage) {
    GroupFailureInjection.arm(stage);

    Reply reply = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);

    assertSecurityErrorResponse(reply, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    // ID-AC-121: the check failed, so it has no decision (ID-AC-122 (i)) and the reason is the
    // server error's own.
    check(onlyRowFor(reply))
        .operation("CREATE_SPECIFICATION")
        .result("FAILURE")
        .reason("UNEXPECTED_ERROR")
        .decision(null)
        .group(null)
        .caller(CALLER);
  }

  @ParameterizedTest(name = "a failure in the {0} stops a read")
  @EnumSource(
      value = Stage.class,
      names = {"HEADER", "POLICY_LOOKUP", "ROLE_RESOLUTION", "AUTHORITY_REPLACEMENT"})
  @DisplayName("Fail closed: each injected failure stops a read, which is never served")
  void anInjectedFailureStopsARead(Stage stage) {
    GroupFailureInjection.arm(stage);

    Reply reply = list(Request.with(busops()).group(GROUP_ONE));

    assertSecurityErrorResponse(reply, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    assertThat(reply.header("X-Total-Count")).as("no list was served").isNull();
  }

  @ParameterizedTest(name = "a failure in the {0} leaves a draft unchanged")
  @EnumSource(
      value = Stage.class,
      names = {"HEADER", "POLICY_LOOKUP", "ROLE_RESOLUTION", "AUTHORITY_REPLACEMENT"})
  @DisplayName("Fail closed: an injected failure leaves an existing draft as it was")
  void anInjectedFailureLeavesADraftUnchanged(Stage stage) {
    Reply created = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    String draftId = draftIdOf(created);
    String etagBefore = created.header("ETag");
    GroupFailureInjection.arm(stage);

    Reply reply =
        send(
            org.springframework.http.HttpMethod.PUT,
            SPEC_BASE + "/draft/" + draftId,
            Request.with(devops())
                .group(GROUP_TWO)
                .ifMatch(etagBefore)
                .body("{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"Never Applied\"}"));

    assertSecurityErrorResponse(reply, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    GroupFailureInjection.disarm();
    Reply after = get(SPEC_BASE + "/draft/" + draftId, Request.with(devops()).group(GROUP_TWO));
    assertThat(after.status()).isEqualTo(200);
    assertThat(after.header("ETag")).isEqualTo(etagBefore);
    assertThat(json(after).path("name").asText()).isEqualTo("Group Test Spec");
  }

  @ParameterizedTest(name = "a failure in the {0} is logged with its stage and class only")
  @EnumSource(
      value = Stage.class,
      names = {"HEADER", "POLICY_LOOKUP", "ROLE_RESOLUTION", "AUTHORITY_REPLACEMENT"})
  @DisplayName("Fail closed: the ERROR line names the stage, the class and the correlation id only")
  void theErrorLineNamesTheStageTheClassAndTheCorrelationIdOnly(Stage stage) {
    GroupFailureInjection.arm(stage);

    Reply reply = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);

    assertSecurityErrorResponse(reply, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    List<ILoggingEvent> errors = logs.events("GroupContextFilter", Level.ERROR);
    assertThat(errors).as("one ERROR line for the one failed request").hasSize(1);
    // The whole message is compared, so nothing else is in it: no exception message, no group id,
    // no caller identity and no token role.
    assertThat(errors.get(0).getFormattedMessage())
        .isEqualTo(
            "Group check failed, the request is refused: stage="
                + stageWord(stage)
                + " errorType=InjectedFailure correlationId="
                + reply.correlationId());
    assertThat(errors.get(0).getThrowableProxy())
        .as("no stack trace, which would carry the exception message")
        .isNull();
    assertThat(logs.lines())
        .as("the message of the injected failure is nowhere in the log")
        .noneMatch(line -> line.contains("injected failure"));
  }

  private static String stageWord(Stage stage) {
    return switch (stage) {
      case HEADER -> "header";
      case POLICY_LOOKUP -> "lookup";
      case ROLE_RESOLUTION -> "roles";
      case AUTHORITY_REPLACEMENT -> "replacement";
      default -> throw new IllegalArgumentException(stage.name());
    };
  }

  @Test
  @DisplayName(
      "Fail closed: with nothing injected the same requests are served, through every seam")
  void withNothingInjectedTheSameRequestsAreServedThroughEverySeam() {
    long recordsBefore = recordRepository.count();

    Reply created = createDraftAs(devops(), GROUP_TWO, SHARED_KEY);
    Reply read = list(Request.with(busops()).group(GROUP_ONE));

    assertThat(created.status()).as(created.shortBody()).isEqualTo(201);
    assertThat(read.status()).isEqualTo(200);
    assertThat(recordRepository.count()).isEqualTo(recordsBefore + 1);
    for (Stage stage :
        List.of(
            Stage.HEADER,
            Stage.POLICY_LOOKUP,
            Stage.ROLE_RESOLUTION,
            Stage.AUTHORITY_REPLACEMENT)) {
      GroupFailureInjection.requireSeam(stage);
      assertThat(GroupFailureInjection.reached(stage))
          .as("the %s stage is on the request path of an enforced request", stage)
          .isPositive();
    }
  }

  @Test
  @DisplayName("Fail closed: a failure in one request does not affect the next")
  void aFailureInOneRequestDoesNotAffectTheNext() {
    GroupFailureInjection.arm(Stage.ROLE_RESOLUTION);
    Reply failed = list(Request.with(busops()).group(GROUP_ONE));
    GroupFailureInjection.disarm();

    Reply next = list(Request.with(busops()).group(GROUP_ONE));

    assertSecurityErrorResponse(failed, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    assertThat(next.status()).isEqualTo(200);
  }

  @Test
  @DisplayName(
      "Fail closed: a refusal that does not reach the failing stage is still its own answer")
  void aRefusalBeforeTheFailingStageIsStillItsOwnAnswer() {
    // A missing header is refused before any entry is looked up or any role resolved.
    GroupFailureInjection.arm(Stage.POLICY_LOOKUP);

    Reply reply = list(Request.with(busops()));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_CONTEXT_REQUIRED");
    assertThat(GroupFailureInjection.reached(Stage.POLICY_LOOKUP)).isZero();
  }
}

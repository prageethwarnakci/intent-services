package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_TWO;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.functional.support.GroupBindingEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection.Stage;
import com.intentplatform.intentdefinitionms.functional.support.GroupRepositoryProbe;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpMethod;

/**
 * Failure injection into the binding checks under {@code enforce} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.6, the binding part; capability {@code
 * id-ms-group-context-filter}, requirement "An unexpected failure never continues as allowed"). The
 * application runs with the {@code mode-enforce} rules, the failure-injection doubles and the
 * repository probe.
 *
 * <p>Two injection points are used. {@link Stage#BINDING} makes the one Spring bean that decides a
 * binding (the create check, the row check on a cached single item, the list filter) throw, so a
 * test can show each of the three checks fail closed; that seam does not exist yet, and arming it
 * fails the test with the name of the interface to create. The plain read of the key that a write
 * route makes before its locks goes through the specification record repository, so {@link
 * GroupRepositoryProbe#failPlainReadBeforeLocks} makes that read throw. Each answer is the governed
 * {@code 500} with reason {@code UNEXPECTED_ERROR} and the common headers; nothing is created or
 * changed; no container error page appears. The same request without the injection is served: the
 * negative half.
 */
class GroupBindingFailureInjectionEnforceFunctionalTest
    extends GroupBindingEnforceFunctionalTestBase {

  // ---- the binding bean ------------------------------------------------------------------------

  private enum Check {
    CREATE,
    RETRIEVE,
    LIST,
    REPLACE_DRAFT
  }

  private Reply send(Check check, Seeded row, String name) {
    return switch (check) {
      case CREATE ->
          post(
              SPEC_BASE,
              Request.with(busops())
                  .group(GROUP_ONE)
                  .body(GroupAuthorizationFixtures.createBody(KEY_OF_GROUP_ONE)));
      case RETRIEVE -> get(SPEC_BASE + "/" + row.specId(), Request.with(busops()).group(GROUP_ONE));
      case LIST ->
          get(
              SPEC_BASE + "?offset=0&limit=5&name=" + name,
              Request.with(busops()).group(GROUP_ONE));
      case REPLACE_DRAFT ->
          send(
              HttpMethod.PUT,
              SPEC_BASE + "/draft/" + row.draftId(),
              Request.with(busops())
                  .group(GROUP_ONE)
                  .ifMatch(row.draftEtag())
                  .body(
                      "{\"specKey\": \"" + KEY_OF_GROUP_ONE + "\", \"name\": \"Never Applied\"}"));
    };
  }

  private Seeded seedFor(Check check, String name) {
    return switch (check) {
      case REPLACE_DRAFT -> seedDraft(KEY_OF_GROUP_ONE, name);
      case RETRIEVE, LIST -> seedActive(KEY_OF_GROUP_ONE, name);
      case CREATE -> null;
    };
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Check.class)
  @DisplayName(
      "Binding failure: an unexpected failure in the binding is the governed 500, nothing changes")
  void anUnexpectedFailureInTheBindingIsTheGovernedFiveHundred(Check check) {
    String name = markerName("inject-binding");
    Seeded row = seedFor(check, name);
    RowState before = row == null ? null : stateOfDraft(row.draftId());
    long records = recordRepository.count();
    long outboxRows = outboxRepository.count();
    GroupFailureInjection.arm(Stage.BINDING);

    Reply reply = send(check, row, name);

    assertSecurityErrorResponse(reply, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    assertThat(GroupFailureInjection.reached(Stage.BINDING))
        .as("the binding bean was on the request path of %s", check)
        .isPositive();
    assertThat(reply.header("ETag")).isNull();
    assertThat(reply.header("Location")).isNull();
    assertThat(reply.header("X-Total-Count")).as("no list was served").isNull();
    assertThat(recordRepository.count()).as("nothing was created").isEqualTo(records);
    assertThat(outboxRepository.count()).as("no event").isEqualTo(outboxRows);
    if (row != null) {
      assertThat(stateOfDraft(row.draftId())).as("nothing was changed").isEqualTo(before);
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Check.class)
  @DisplayName("Binding failure: the same request is served when the binding does not fail")
  void theSameRequestIsServedWhenTheBindingDoesNotFail(Check check) {
    String name = markerName("inject-control");
    Seeded row = seedFor(check, name);

    Reply reply = send(check, row, name);

    assertThat(reply.status()).as(reply.shortBody()).isIn(200, 201);
  }

  // ---- the plain read of the key before the locks ----------------------------------------------

  private enum Write {
    REPLACE_DRAFT(GROUP_ONE, KEY_OF_GROUP_ONE, false, HttpMethod.PUT, "/draft/{draftId}", 200),
    ACTIVATE_BY_PUT(GROUP_TWO, KEY_OF_GROUP_TWO, false, HttpMethod.PUT, "/draft/{draftId}", 200),
    RETIRE(GROUP_TWO, KEY_OF_GROUP_TWO, true, HttpMethod.DELETE, "/{specId}", 204),
    DELETE_DRAFT(GROUP_TWO, KEY_OF_GROUP_TWO, false, HttpMethod.DELETE, "/draft/{draftId}", 204);

    final String group;
    final String key;
    final boolean activeRow;
    final HttpMethod method;
    final String template;
    final int successStatus;

    Write(
        String group,
        String key,
        boolean activeRow,
        HttpMethod method,
        String template,
        int successStatus) {
      this.group = group;
      this.key = key;
      this.activeRow = activeRow;
      this.method = method;
      this.template = template;
      this.successStatus = successStatus;
    }

    UnaryOperator<String> body() {
      return switch (this) {
        case REPLACE_DRAFT -> k -> "{\"specKey\": \"" + k + "\", \"name\": \"Never Applied\"}";
        case ACTIVATE_BY_PUT -> GroupBindingFailureInjectionEnforceFunctionalTest::activationFor;
        default -> null;
      };
    }
  }

  private static String activationFor(String key) {
    return activationBody(key);
  }

  private Request requestFor(Write write, Seeded row) {
    String token = GROUP_ONE.equals(write.group) ? busops() : devops();
    Request request =
        Request.with(token)
            .group(write.group)
            .ifMatch(write.activeRow ? row.activeEtag() : row.draftEtag());
    UnaryOperator<String> body = write.body();
    if (body != null) {
      request.body(body.apply(write.key));
    }
    return request;
  }

  private String pathFor(Write write, Seeded row) {
    return SPEC_BASE
        + write.template.replace("{draftId}", row.draftId()).replace("{specId}", row.specId());
  }

  private Seeded seedFor(Write write) {
    String name = markerName("inject-read");
    return write.activeRow ? seedActive(write.key, name) : seedDraft(write.key, name);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Write.class)
  @DisplayName(
      "Binding failure: a failing plain read of the key before the locks is the governed 500")
  void aFailingPlainReadOfTheKeyIsTheGovernedFiveHundred(Write write) {
    // The negative half first: the same write on a row of the same key is served.
    Seeded control = seedFor(write);
    Reply served = send(write.method, pathFor(write, control), requestFor(write, control));
    assertThat(served.status()).as(served.shortBody()).isEqualTo(write.successStatus);
    Seeded row = seedFor(write);
    RowState before = stateOfDraft(row.draftId());
    long records = recordRepository.count();
    long outboxRows = outboxRepository.count();
    Request armed = requestFor(write, row);
    GroupRepositoryProbe.failPlainReadBeforeLocks(armed.correlationId());

    Reply reply = send(write.method, pathFor(write, row), armed);

    assertSecurityErrorResponse(reply, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    assertThat(GroupRepositoryProbe.plainCalls(reply.correlationId()))
        .as("the plain read of the key went through the repository")
        .isNotEmpty();
    assertThat(GroupRepositoryProbe.lockingCalls(reply.correlationId()))
        .as("the request never reached its locks")
        .isEmpty();
    assertThat(stateOfDraft(row.draftId())).as("nothing was changed").isEqualTo(before);
    assertThat(recordRepository.count()).isEqualTo(records);
    assertThat(outboxRepository.count()).isEqualTo(outboxRows);
  }
}

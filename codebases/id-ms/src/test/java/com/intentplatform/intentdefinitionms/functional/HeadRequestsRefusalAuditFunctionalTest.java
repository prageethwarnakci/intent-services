package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupOffFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;

/**
 * A {@code HEAD} request refused for lack of a listed role writes the audit record that the {@code
 * GET} of the same route writes (ID MS specification 2.1, ID-AC-014; OpenSpec change {@code
 * id-ms-head-requests-role-rules}, task 4.1): exactly one record, with result {@code FAILURE} and
 * reason {@code INSUFFICIENT_ROLE}. The role rule of a {@code HEAD} is the one place that refuses
 * it, so without the rule the request would be answered and no record written.
 *
 * <p>The application runs with the {@code roles-off} rules, so the token's roles decide and the
 * group columns of the record are null. The {@code operation} column is not compared: it names the
 * method and the path of the request.
 */
class HeadRequestsRefusalAuditFunctionalTest extends GroupOffFunctionalTestBase {

  private static final String CALLER = "head-refusal-audit-caller";

  /** A read route and a role that no rule of the route lists. */
  static Stream<Arguments> refusedCallers() {
    return Stream.of(
        Arguments.of("list", SPEC_BASE, "hubops"),
        Arguments.of("list", SPEC_BASE, "readonly"),
        Arguments.of("draft", SPEC_BASE + "/draft/head-audit-draft", "hubops"),
        Arguments.of("by id", SPEC_BASE + "/head-audit-spec", "readonly"),
        Arguments.of("hub", SPEC_BASE + "/hub/head-audit-sub", "busops"),
        Arguments.of("hub", SPEC_BASE + "/hub/head-audit-sub", "readonly"));
  }

  @ParameterizedTest(name = "HEAD on the {0} route by {2} writes one INSUFFICIENT_ROLE record")
  @MethodSource("refusedCallers")
  void aRefusedHeadWritesTheOneFailureRecordOfGet(String route, String path, String role) {
    String token = GroupTestTokens.withRoles(List.of(role), CALLER);

    Reply get = send(HttpMethod.GET, path, Request.with(token));
    Reply head = send(HttpMethod.HEAD, path, Request.with(token));

    assertThat(get.status()).as("GET status: %s", get.shortBody()).isEqualTo(403);
    assertThat(head.status()).as("HEAD status").isEqualTo(403);
    assertThat(rowsFor(head.correlationId())).as("audit rows of the HEAD").hasSize(1);
    IdMsAuditRecord getRecord = onlyRowFor(get);
    IdMsAuditRecord headRecord = onlyRowFor(head);
    check(headRecord).result("FAILURE").reason("INSUFFICIENT_ROLE").caller(CALLER);
    assertThat(headRecord)
        .usingRecursiveComparison()
        .comparingOnlyFields(
            "result",
            "reasonCode",
            "callerIdentity",
            "resourceId",
            "specKey",
            "version",
            "groupId",
            "decision",
            "grantSource",
            "policyVersion",
            "tokenRoles",
            "derivedRoles")
        .isEqualTo(getRecord);
  }

  @ParameterizedTest(name = "HEAD on the list route by {0} writes no refusal record")
  @ValueSource(strings = {"busops", "devops"})
  void aHeadByACallerWithAListedRoleWritesNoRefusalRecord(String role) {
    String token = GroupTestTokens.withRoles(List.of(role), CALLER);

    Reply head = send(HttpMethod.HEAD, SPEC_BASE, Request.with(token));

    assertThat(head.status()).as("HEAD status").isEqualTo(200);
    assertThat(rowsFor(head.correlationId())).as("audit rows of the HEAD").isEmpty();
  }
}

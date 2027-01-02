package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Reply;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase.Request;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * A request that passes the group check and is then answered {@code 401} writes no audit record (ID
 * MS specification section 3.18, "Not recorded"; ID-AC-063). A signed-in token reaches the
 * group-context filter, which decides, and a route behind it then throws an authentication failure
 * that the error handling answers as {@code 401}. The decision log line is still written once; the
 * filter's completion of the decision must not store a decision or failure row for the request.
 *
 * <p>A test class implements this interface by extending one of the group bases and importing
 * {@link Config}; it runs the same cases in {@code observe} and {@code enforce}.
 */
public interface GroupAuthenticationRequiredContract {

  String ROUTE = "/test-authentication-required";
  String CALLER = "authentication-required-caller";

  Reply send(HttpMethod method, String path, Request request);

  List<IdMsAuditRecord> rowsFor(String correlationId);

  /** The log capture of the test. */
  GroupLogCapture capturedLogs();

  /**
   * The decision an allowed request carries in this mode: {@code ALLOW} or {@code OBSERVE_ALLOW}.
   */
  String allowDecision();

  @Test
  @DisplayName("401 after the group check: the answer is the governed 401 and no record is stored")
  default void aRequestAnswered401AfterTheGroupCheckWritesNoRecord() {
    Reply reply =
        send(
            HttpMethod.GET,
            ROUTE,
            Request.with(GroupTestTokens.withRoles(List.of("busops"), CALLER)).group("g1"));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(401);
    assertThat(reply.body()).contains("UNAUTHORIZED").contains("AUTHENTICATION_REQUIRED");
    assertThat(reply.header("WWW-Authenticate")).isEqualTo("Bearer");
    assertThat(rowsFor(reply.correlationId())).as("no audit record for a 401").isEmpty();
    List<String> decisionLines = capturedLogs().decisionLines(reply.correlationId());
    assertThat(decisionLines).as("the decision log line, once").hasSize(1);
    assertThat(decisionLines.get(0)).contains("decision=" + allowDecision()).contains("status=401");
  }

  /** A route behind the group check that fails authentication. */
  @TestConfiguration(proxyBeanMethods = false)
  class Config {

    @RestController
    static class AuthenticationRequiredController {
      @GetMapping(ROUTE)
      String fail() {
        throw new BadCredentialsException("test: authentication required");
      }
    }
  }
}

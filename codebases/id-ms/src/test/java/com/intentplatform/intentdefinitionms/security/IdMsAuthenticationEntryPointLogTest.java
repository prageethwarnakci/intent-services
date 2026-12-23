package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.web.CorrelationIdFilter;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.InsufficientAuthenticationException;

/**
 * The request path in the warning line of an authentication failure is bounded at 128 characters
 * and cleaned (design brief section 27.4; OpenSpec change {@code id-ms-log-uri-hygiene}, capability
 * {@code id-ms-log-request-path-hygiene}). The path is chosen by the caller, so it must neither
 * flood the log nor end the line early. A servlet container passes percent-encoded characters on
 * encoded and refuses raw control characters, and the request firewall refuses them too, so these
 * cases build the request by hand and call the entry point directly; the case over real HTTP is in
 * {@code IdMsAuthenticationEntryPointLogFunctionalTest}. In every case the answer and the audit
 * record are the ones the entry point has always written.
 */
@SpringBootTest
class IdMsAuthenticationEntryPointLogTest {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final String FAILURE_MESSAGE = "Full authentication is required";
  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired private IdMsAuthenticationEntryPoint entryPoint;

  @Autowired private IdMsAuditRepository auditRepository;

  private ListAppender<ILoggingEvent> logAppender;
  private String correlationId;

  @BeforeEach
  void attachLogCaptureAndCorrelationId() {
    correlationId = "corr-entry-point-" + UUID.randomUUID();
    MDC.put(CorrelationIdFilter.MDC_KEY, correlationId);
    logAppender = new ListAppender<>();
    logAppender.start();
    entryPointLogger().addAppender(logAppender);
  }

  @AfterEach
  void detachLogCaptureAndCorrelationId() {
    entryPointLogger().detachAppender(logAppender);
    MDC.remove(CorrelationIdFilter.MDC_KEY);
  }

  @Test
  void aLongRequestPathIsLoggedCutAtTheFirst128Characters() throws Exception {
    String path = pathOfLength(SPEC_BASE + "/", 1000);

    MockHttpServletResponse response = commenceFor(path);

    assertUnchangedChallenge(response);
    assertWarningFor(path.substring(0, 128));
    assertOneAuthenticationFailureRecord();
  }

  @Test
  void controlAndNonAsciiCharactersOfTheRequestPathAreLoggedAsQuestionMarks() throws Exception {
    // A line feed, a carriage return, a NUL and a character outside ASCII between printable ones.
    MockHttpServletResponse response = commenceFor(SPEC_BASE + "/a\nb\rc\0dée");

    assertUnchangedChallenge(response);
    assertWarningFor(SPEC_BASE + "/a?b?c?d?e");
    assertOneAuthenticationFailureRecord();
  }

  @Test
  void anOrdinaryRequestPathIsLoggedAsSent() throws Exception {
    String path = SPEC_BASE + "/draft/ispec-1";

    MockHttpServletResponse response = commenceFor(path);

    assertUnchangedChallenge(response);
    assertWarningFor(path);
    assertOneAuthenticationFailureRecord();
  }

  @Test
  void aSpaceAndAnEqualsSignOfTheRequestPathAreLoggedAsSent() throws Exception {
    // The line is free text, not a key=value pair, so these two stay as they were sent.
    String path = SPEC_BASE + "/a b=c";

    MockHttpServletResponse response = commenceFor(path);

    assertUnchangedChallenge(response);
    assertWarningFor(path);
    assertOneAuthenticationFailureRecord();
  }

  @Test
  void aRequestPathOfExactly128CharactersIsLoggedWhole() throws Exception {
    String path = pathOfLength(SPEC_BASE + "/", 128);

    MockHttpServletResponse response = commenceFor(path);

    assertThat(path).hasSize(128);
    assertUnchangedChallenge(response);
    assertWarningFor(path);
    assertOneAuthenticationFailureRecord();
  }

  private MockHttpServletResponse commenceFor(String path) throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
    MockHttpServletResponse response = new MockHttpServletResponse();
    entryPoint.commence(
        request, response, new InsufficientAuthenticationException(FAILURE_MESSAGE));
    return response;
  }

  /** A path of {@code length} characters: the route, then letters that change at every place. */
  private static String pathOfLength(String route, int length) {
    StringBuilder path = new StringBuilder(route);
    for (int i = 0; path.length() < length; i++) {
      path.append((char) ('a' + i % 26));
    }
    return path.toString();
  }

  private static void assertUnchangedChallenge(MockHttpServletResponse response) throws Exception {
    assertThat(response.getStatus()).isEqualTo(401);
    assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
    JsonNode body = JSON.readTree(response.getContentAsString());
    assertThat(body.path("code").asText()).isEqualTo("UNAUTHORIZED");
    assertThat(body.path("reason").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
    assertThat(body.path("status").asInt()).isEqualTo(401);
  }

  /** One warning, all on one line: the method, the path as it is to be logged, the reason. */
  private void assertWarningFor(String expectedPath) {
    List<ILoggingEvent> warnings =
        logAppender.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
    assertThat(warnings).hasSize(1);
    assertThat(warnings.get(0).getFormattedMessage())
        .isEqualTo("Authentication failed for GET " + expectedPath + ": " + FAILURE_MESSAGE);
  }

  private void assertOneAuthenticationFailureRecord() {
    assertThat(
            auditRepository.findAll().stream()
                .filter(record -> correlationId.equals(record.getCorrelationId()))
                .toList())
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getResult()).isEqualTo("FAILURE");
              assertThat(record.getReasonCode()).isEqualTo("AUTHENTICATION_REQUIRED");
            });
  }

  private static Logger entryPointLogger() {
    return (Logger) LoggerFactory.getLogger(IdMsAuthenticationEntryPoint.class);
  }
}

package com.intentplatform.intentdefinitionms.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditService;
import com.intentplatform.intentdefinitionms.web.CorrelationIdFilter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.ServletException;
import java.sql.SQLTransientConnectionException;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

@SpringBootTest
@AutoConfigureMockMvc
@Import(GlobalExceptionHandlerTest.TestController.class)
class GlobalExceptionHandlerTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired private MockMvc mockMvc;

  @Autowired private IdMsAuditRepository auditRepository;

  @Autowired private MeterRegistry meterRegistry;

  @Autowired private GlobalExceptionHandler exceptionHandler;

  private ListAppender<ILoggingEvent> logAppender;

  @AfterEach
  void detachLogAppender() {
    if (logAppender != null) {
      handlerLogger().detachAppender(logAppender);
      logAppender = null;
    }
  }

  @Test
  void serviceExceptionIsRenderedAsStructuredError() throws Exception {
    var result =
        mockMvc
            .perform(
                get("/boom")
                    .with(user("tester"))
                    .header(CorrelationIdFilter.HEADER_NAME, "corr-123")
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isBadRequest())
            .andExpect(header().string("Content-Language", "en-AU"))
            .andExpect(header().string("X-Platform-Extension", "true"))
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn();

    String body = result.getResponse().getContentAsString();
    assertThat(body).contains("\"code\":\"BAD_REQUEST\"");
    assertThat(body).contains("\"reason\":\"BAD_REQUEST\"");
    assertThat(body).contains("\"message\":\"boom\"");
    assertThat(body).contains("\"status\":400");
    assertThat(body)
        .contains("\"referenceError\":\"https://ime.example.com.au/errors/BAD_REQUEST\"");
    assertThat(body).contains("\"@type\":\"Error\"");
  }

  @Test
  void resourceNotFoundIsRenderedAsStructuredError() throws Exception {
    var result =
        mockMvc
            .perform(get("/missing").with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isNotFound())
            .andExpect(header().string("Content-Language", "en-AU"))
            .andExpect(header().string("X-Platform-Extension", "true"))
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn();

    String body = result.getResponse().getContentAsString();
    assertThat(body).contains("\"code\":\"RESOURCE_NOT_FOUND\"");
    assertThat(body).contains("\"reason\":\"INTENT_SPECIFICATION_NOT_FOUND\"");
    assertThat(body).contains("\"status\":404");
    assertThat(body)
        .contains("\"referenceError\":\"https://ime.example.com.au/errors/RESOURCE_NOT_FOUND\"");
    assertThat(body).contains("\"@type\":\"Error\"");
  }

  @Test
  void validationFailureIsRenderedAsStructuredError() throws Exception {
    var result =
        mockMvc
            .perform(get("/invalid").with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(header().string("Content-Language", "en-AU"))
            .andExpect(header().string("X-Platform-Extension", "true"))
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn();

    String body = result.getResponse().getContentAsString();
    assertThat(body).contains("\"code\":\"VALIDATION_FAILED\"");
    assertThat(body).contains("\"reason\":\"VALIDATION_FAILED\"");
    assertThat(body).contains("\"status\":422");
  }

  @Test
  void invalidLifecycleTransitionUsesConflictContract() throws Exception {
    // Retire-on-already-RETIRED-or-never-active is the InvalidLifecycleTransitionException
    // scenario exercised here. Per id_ms_specification.md #10.7.4 ("Already retired response")
    // the reason must be INTENT_SPECIFICATION_RETIREMENT_NOT_ALLOWED, not the activation reason,
    // so the handler must report the reason the exception carries.
    var result =
        mockMvc
            .perform(
                get("/invalid-lifecycle").with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isConflict())
            .andReturn();

    String body = result.getResponse().getContentAsString();
    assertThat(body).contains("\"code\":\"INVALID_LIFECYCLE_TRANSITION\"");
    assertThat(body).contains("\"reason\":\"INTENT_SPECIFICATION_RETIREMENT_NOT_ALLOWED\"");
    assertThat(auditRepository.findAll())
        .anyMatch(
            record -> "INTENT_SPECIFICATION_RETIREMENT_NOT_ALLOWED".equals(record.getReasonCode()));
  }

  @Test
  void genuineRepositoryDataAccessExceptionStillUses503Contract() throws Exception {
    // Regression guard for the id-ms Redis-resilience fix: IntentSpecificationReadCache must
    // start swallowing cache-backend DataAccessException subtypes (e.g.
    // RedisConnectionFailureException) so a Redis outage fails open to Postgres instead of
    // surfacing as ID_MS_DATABASE_UNAVAILABLE. This guard proves a genuine Postgres/repository
    // DataAccessException -- unrelated to the cache -- still maps to 503 /
    // ID_MS_DATABASE_UNAVAILABLE
    // so that fix does not over-broaden and swallow real database outages too. Must pass now and
    // keep passing after the fix.
    var result =
        mockMvc
            .perform(
                get("/repository-down").with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isServiceUnavailable())
            .andExpect(header().string("Retry-After", "30"))
            .andReturn();

    String body = result.getResponse().getContentAsString();
    assertThat(body).contains("\"code\":\"SERVICE_UNAVAILABLE\"");
    assertThat(body).contains("\"reason\":\"ID_MS_DATABASE_UNAVAILABLE\"");
  }

  @Test
  void versionConflictUses409Contract() throws Exception {
    var result =
        mockMvc
            .perform(
                get("/version-conflict").with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isConflict())
            .andReturn();

    assertThat(result.getResponse().getContentAsString())
        .contains("\"code\":\"VERSION_CONFLICT\"")
        .contains("\"reason\":\"VERSION_CONFLICT\"");
  }

  @Test
  void dataIntegrityViolationUses409RatherThanDependency503() throws Exception {
    var result =
        mockMvc
            .perform(
                get("/integrity-conflict").with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isConflict())
            .andExpect(header().doesNotExist("Retry-After"))
            .andReturn();

    assertThat(result.getResponse().getContentAsString()).contains("\"code\":\"VERSION_CONFLICT\"");
  }

  @Test
  void idAc019DataIntegrityViolationCarriesReasonVersionConflict() throws Exception {
    var result =
        mockMvc
            .perform(
                get("/integrity-conflict").with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isConflict())
            .andReturn();

    assertThat(result.getResponse().getContentAsString())
        .contains("\"code\":\"VERSION_CONFLICT\"")
        .contains("\"reason\":\"VERSION_CONFLICT\"")
        .contains("\"status\":409");
  }

  @Test
  void aPlainDataIntegrityViolationIsStillAnswered409VersionConflictWithOneFailureAudit()
      throws Exception {
    // Guard for the draft id and ETag limits: a value that does not fit is refused before it is
    // stored, with its own 422; any other integrity violation (for example a unique key violated
    // by a concurrent request) keeps the 409 the specification states for it.
    String correlationId = "corr-integrity-conflict";

    var result =
        mockMvc
            .perform(
                get("/integrity-conflict")
                    .with(user("tester"))
                    .header(CorrelationIdFilter.HEADER_NAME, correlationId)
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isConflict())
            .andExpect(header().doesNotExist("Retry-After"))
            .andReturn();

    JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
    assertThat(body.path("code").asText()).isEqualTo("VERSION_CONFLICT");
    assertThat(body.path("reason").asText()).isEqualTo("VERSION_CONFLICT");
    assertThat(body.path("status").asInt()).isEqualTo(409);
    assertThat(auditRowsFor(correlationId))
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getResult()).isEqualTo("FAILURE");
              assertThat(record.getReasonCode()).isEqualTo("VERSION_CONFLICT");
              assertThat(record.getCallerIdentity()).isEqualTo("tester");
            });
  }

  @Test
  void immutableResourceUsesImmutableContract() throws Exception {
    var result =
        mockMvc
            .perform(get("/immutable").with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isConflict())
            .andReturn();

    String body = result.getResponse().getContentAsString();
    assertThat(body).contains("\"code\":\"RESOURCE_IMMUTABLE\"");
    assertThat(body).contains("\"reason\":\"ACTIVE_OR_RETIRED_SPECIFICATION_IMMUTABLE\"");
  }

  @Test
  void dependencyUnavailableUses503Contract() throws Exception {
    var result =
        mockMvc
            .perform(get("/db-down").with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isServiceUnavailable())
            .andExpect(header().string("Retry-After", "30"))
            .andReturn();

    String body = result.getResponse().getContentAsString();
    assertThat(body).contains("\"code\":\"SERVICE_UNAVAILABLE\"");
    assertThat(body).contains("\"reason\":\"ID_MS_DATABASE_UNAVAILABLE\"");
  }

  private static final String CONCURRENT_MODIFICATION_MESSAGE =
      "The request conflicted with a concurrent change to the same IntentSpecification and was not"
          + " applied. Re-read the resource and retry with its current ETag.";

  @Test
  void lostRowLockReturns409ConcurrentModificationAndWritesAFailureAudit() throws Exception {
    // Specification section 4.7 / ID-AC-024: a lost row lock (Spring CannotAcquireLockException,
    // which is what H2's lock-wait timeout and deadlock victim both become) is a 409, not the
    // 500/UNEXPECTED_ERROR C1 gave it and not the 503 database-outage response. It is audited as a
    // FAILURE and does not move the database-outage signals.
    assertLostLockContract("/lock-contention", "corr-lost-lock-subclass");
  }

  @Test
  void plainPessimisticLockingFailureReturns409ConcurrentModificationAndWritesAFailureAudit()
      throws Exception {
    assertLostLockContract("/lock-contention-plain", "corr-lost-lock-plain");
  }

  private void assertLostLockContract(String route, String correlationId) throws Exception {
    double dbErrorCountBefore = counterValue("id_ms_db_error_count");
    double dbCircuitBreakerOpenCountBefore = counterValue("id_ms_db_circuit_breaker_open_count");

    var result =
        mockMvc
            .perform(
                get(route)
                    .with(user("tester"))
                    .header(CorrelationIdFilter.HEADER_NAME, correlationId)
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isConflict())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(header().string("Content-Language", "en-AU"))
            .andExpect(header().string("X-Platform-Extension", "true"))
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(header().doesNotExist("Retry-After"))
            .andReturn();

    JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
    assertThat(body.path("code").asText()).isEqualTo("CONCURRENT_MODIFICATION");
    assertThat(body.path("reason").asText()).isEqualTo("CONCURRENT_MODIFICATION");
    assertThat(body.path("message").asText()).isEqualTo(CONCURRENT_MODIFICATION_MESSAGE);
    assertThat(body.path("status").asInt()).isEqualTo(409);
    assertThat(body.path("referenceError").asText())
        .isEqualTo("https://ime.example.com.au/errors/CONCURRENT_MODIFICATION");
    assertThat(body.path("@type").asText()).isEqualTo("Error");
    assertThat(counterValue("id_ms_db_error_count")).isEqualTo(dbErrorCountBefore);
    assertThat(counterValue("id_ms_db_circuit_breaker_open_count"))
        .isEqualTo(dbCircuitBreakerOpenCountBefore);
    assertThat(auditRowsFor(correlationId))
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getResult()).isEqualTo("FAILURE");
              assertThat(record.getReasonCode()).isEqualTo("CONCURRENT_MODIFICATION");
              assertThat(record.getCallerIdentity()).isEqualTo("tester");
              assertThat(record.getSpecKey()).isNull();
              assertThat(record.getVersion()).isNull();
              assertThat(record.getPreviousLifecycleStatus()).isNull();
              assertThat(record.getNewLifecycleStatus()).isNull();
            });
  }

  @Test
  void nonLockRuntimeExceptionReturns500UnexpectedErrorAndStoresOneFailureRecord()
      throws Exception {
    // ID-AC-121: only a pessimistic lock failure is the 409. Any other unexpected exception keeps
    // the generic 500 and, for a signed-in caller, stores one FAILURE record with reason
    // UNEXPECTED_ERROR (specification section 3.18, "A server error").
    String correlationId = "corr-unexpected-runtime";

    var result =
        mockMvc
            .perform(
                get("/unexpected-runtime")
                    .with(user("tester"))
                    .header(CorrelationIdFilter.HEADER_NAME, correlationId)
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isInternalServerError())
            .andExpect(header().doesNotExist("Retry-After"))
            .andReturn();

    JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
    assertThat(body.path("code").asText()).isEqualTo("INTERNAL_ERROR");
    assertThat(body.path("reason").asText()).isEqualTo("UNEXPECTED_ERROR");
    assertThat(auditRowsFor(correlationId))
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getResult()).isEqualTo("FAILURE");
              assertThat(record.getReasonCode()).isEqualTo("UNEXPECTED_ERROR");
              assertThat(record.getCallerIdentity()).isEqualTo("tester");
              assertThat(record.getPreviousLifecycleStatus()).isNull();
              assertThat(record.getNewLifecycleStatus()).isNull();
            });
  }

  @Test
  void aRequestWithNoSignedInCallerIs401AndWritesNoAuditRecord() throws Exception {
    // ID-AC-063: a request answered 401 writes no record, so the catch-all's new record is only
    // for a caller that passed authentication.
    String correlationId = "corr-unexpected-runtime-anonymous";

    mockMvc
        .perform(
            get("/unexpected-runtime")
                .header(CorrelationIdFilter.HEADER_NAME, correlationId)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    assertThat(auditRowsFor(correlationId)).isEmpty();
  }

  @Test
  void anAuthenticationFailureRaisedInTheControllerIs401AndWritesNoAuditRecord() throws Exception {
    String correlationId = "corr-auth-required-handler";

    var result =
        mockMvc
            .perform(
                get("/auth-required")
                    .with(user("tester"))
                    .header(CorrelationIdFilter.HEADER_NAME, correlationId)
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isUnauthorized())
            .andExpect(header().string("WWW-Authenticate", "Bearer"))
            .andReturn();

    JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
    assertThat(body.path("code").asText()).isEqualTo("UNAUTHORIZED");
    assertThat(body.path("reason").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
    assertThat(auditRowsFor(correlationId)).isEmpty();
  }

  @Test
  void aServerErrorAfterACommittedChangeKeepsItsSuccessRecordAndWritesNoFailureRecord()
      throws Exception {
    // ID-AC-121: a state change already committed with its success record stays as it is; the 500
    // that follows writes no second record.
    String correlationId = "corr-committed-then-500";

    mockMvc
        .perform(
            get("/committed-then-unexpected")
                .with(user("tester"))
                .header(CorrelationIdFilter.HEADER_NAME, correlationId)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isInternalServerError());

    assertThat(auditRowsFor(correlationId))
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getResult()).isEqualTo("SUCCESS");
              assertThat(record.getOperation()).isEqualTo("CREATE_HUB_SUBSCRIPTION");
            });
  }

  @Test
  void aServerErrorAfterARolledBackChangeStoresOneFailureRecordAndNoSuccessRecord()
      throws Exception {
    // The change and its success record are rolled back together, so nothing is committed: the
    // 500 is the only trace and is recorded.
    String correlationId = "corr-rolled-back-then-500";

    mockMvc
        .perform(
            get("/rolled-back-then-unexpected")
                .with(user("tester"))
                .header(CorrelationIdFilter.HEADER_NAME, correlationId)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isInternalServerError());

    assertThat(auditRowsFor(correlationId))
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getResult()).isEqualTo("FAILURE");
              assertThat(record.getReasonCode()).isEqualTo("UNEXPECTED_ERROR");
            });
  }

  @Test
  void unexpectedExceptionIsLoggedOnceAtErrorWithClassMethodPathAndStackTrace() throws Exception {
    // Design brief section 27.4: the 500 UNEXPECTED_ERROR catch-all logs at error level with the
    // request method and path and the class names and stack frames of the exception and its
    // causes, without exception messages.
    logAppender = attachLogCapture();

    mockMvc
        .perform(
            get("/unexpected-runtime")
                .with(user("tester"))
                .header(CorrelationIdFilter.HEADER_NAME, "corr-log-500")
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isInternalServerError());

    assertThat(logAppender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList())
        .singleElement()
        .satisfies(
            event ->
                assertThat(render(event))
                    .contains("IllegalStateException")
                    .contains("GET")
                    .contains("/unexpected-runtime")
                    .contains("unexpectedRuntime"));
  }

  // ---- The request path in the error line is bounded at 128 characters and cleaned -----------
  // Design brief section 27.4: the path is chosen by the caller, so it must neither flood the log
  // nor end the line early. A servlet container passes percent-encoded characters on encoded and
  // refuses raw control characters, and the request firewall refuses them too, so the cases with
  // such characters build the request by hand and give it to the handler directly; the others go
  // through MockMvc and the real handler resolution.

  @Test
  void unexpectedExceptionLogCutsALongRequestPathAtTheFirst128Characters() throws Exception {
    String path = pathOfLength("/log-path/", 1000);
    logAppender = attachLogCapture();

    var result =
        mockMvc
            .perform(get(path).with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isInternalServerError())
            .andReturn();

    assertUnexpectedErrorBody(JSON.readTree(result.getResponse().getContentAsString()));
    assertErrorLogHeadline(path.substring(0, 128));
  }

  @Test
  void unexpectedExceptionLogReplacesControlAndNonAsciiCharactersOfTheRequestPath() {
    logAppender = attachLogCapture();
    // A line feed, a carriage return, a NUL and a character outside ASCII between printable ones.
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/log-path/a\nb\rc\0dée");

    ResponseEntity<ApiErrorResponse> response =
        exceptionHandler.handleUnexpectedException(
            new IllegalStateException("something else broke"), request);

    assertThat(response.getStatusCode().value()).isEqualTo(500);
    assertUnexpectedErrorBody(JSON.valueToTree(response.getBody()));
    assertErrorLogHeadline("/log-path/a?b?c?d?e");
  }

  @Test
  void unexpectedExceptionLogKeepsAnOrdinaryRequestPathAsSent() throws Exception {
    // The path of this line is free text, not a key=value pair, so an = stays as it was sent.
    String path = "/log-path/key=value-1";
    logAppender = attachLogCapture();

    var result =
        mockMvc
            .perform(get(path).with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isInternalServerError())
            .andReturn();

    assertUnexpectedErrorBody(JSON.readTree(result.getResponse().getContentAsString()));
    assertErrorLogHeadline(path);
  }

  @Test
  void unexpectedExceptionLogKeepsASpaceAndAnEqualsSignOfTheRequestPathAsSent() {
    logAppender = attachLogCapture();
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/log-path/a b=c");

    ResponseEntity<ApiErrorResponse> response =
        exceptionHandler.handleUnexpectedException(
            new IllegalStateException("something else broke"), request);

    assertThat(response.getStatusCode().value()).isEqualTo(500);
    assertUnexpectedErrorBody(JSON.valueToTree(response.getBody()));
    assertErrorLogHeadline("/log-path/a b=c");
  }

  @Test
  void unexpectedExceptionLogKeepsARequestPathOfExactly128CharactersWhole() throws Exception {
    String path = pathOfLength("/log-path/", 128);
    logAppender = attachLogCapture();

    var result =
        mockMvc
            .perform(get(path).with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isInternalServerError())
            .andReturn();

    assertUnexpectedErrorBody(JSON.readTree(result.getResponse().getContentAsString()));
    assertThat(path).hasSize(128);
    assertErrorLogHeadline(path);
  }

  /** A path of {@code length} characters: the route, then letters that change at every place. */
  private static String pathOfLength(String route, int length) {
    StringBuilder path = new StringBuilder(route);
    for (int i = 0; path.length() < length; i++) {
      path.append((char) ('a' + i % 26));
    }
    return path.toString();
  }

  private static void assertUnexpectedErrorBody(JsonNode body) {
    assertThat(body.path("code").asText()).isEqualTo("INTERNAL_ERROR");
    assertThat(body.path("reason").asText()).isEqualTo("UNEXPECTED_ERROR");
    assertThat(body.path("status").asInt()).isEqualTo(500);
  }

  /**
   * The error event is one headline, then the class names and frames of the exception on lines of
   * their own, so the path fills the headline exactly and a line break inside it would show.
   */
  private void assertErrorLogHeadline(String expectedPath) {
    List<ILoggingEvent> errors =
        logAppender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
    assertThat(errors).hasSize(1);
    String message = errors.get(0).getFormattedMessage();
    List<String> lines = message.lines().toList();
    assertThat(lines.get(0)).isEqualTo("Unexpected error handling GET " + expectedPath + ": ");
    assertThat(lines.get(1)).isEqualTo(IllegalStateException.class.getName());
    assertThat(message).doesNotContain("\r").doesNotContain("\0");
  }

  @Test
  void secretInTheTopLevelExceptionMessageIsNeverLogged() throws Exception {
    assertSecretNeverLogged("/log-secret/top", "s3cret-top", null);
  }

  @Test
  void secretInANestedCauseMessageIsNeverLoggedButTheCauseClassIs() throws Exception {
    assertSecretNeverLogged("/log-secret/nested", "s3cret-nested", "IllegalArgumentException");
  }

  @Test
  void secretInASuppressedExceptionMessageIsNeverLogged() throws Exception {
    assertSecretNeverLogged(
        "/log-secret/suppressed", "s3cret-suppressed", "UnsupportedOperationException");
  }

  private void assertSecretNeverLogged(String route, String secret, String expectedClassName)
      throws Exception {
    logAppender = attachLogCapture();

    mockMvc
        .perform(get(route).with(user("tester")).accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isInternalServerError());

    assertThat(logAppender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList())
        .singleElement()
        .satisfies(
            event -> {
              String rendered = render(event);
              assertThat(rendered).doesNotContain(secret).doesNotContain("password=");
              if (expectedClassName != null) {
                assertThat(rendered).contains(expectedClassName);
              }
            });
  }

  @Test
  void wideSuppressedFanOutDoesNotCrowdOutTheCauseChain() throws Exception {
    // Design brief section 27.4: causes are rendered before suppressed exceptions, so 40
    // suppressed exceptions cannot push the root cause out of the bounded log text.
    String rendered = loggedDescription("/log-bound/wide");

    assertThat(rendered)
        .contains("IllegalStateException")
        .contains("IllegalArgumentException")
        .contains("ArithmeticException")
        .doesNotContain(BOUND_MARKER);
  }

  // Budget semantics: at most 128 suppressed references are inspected in total; the omission note
  // appears only when more references remain beyond the 128th.
  @Test
  void duplicateHeavySuppressedListIsBoundedAndNotesTheOmission() throws Exception {
    long start = System.nanoTime();
    String rendered = loggedDescription("/log-bound/dup-100000");
    long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

    assertThat(elapsedMillis).isLessThan(5_000);
    assertThat(rendered)
        .contains("UnsupportedOperationException")
        .contains("further exceptions omitted")
        .doesNotContain(BOUND_MARKER);
  }

  @Test
  void exactlyOneHundredTwentyEightSuppressedReferencesProduceNoOmissionNote() throws Exception {
    String rendered = loggedDescription("/log-bound/dup-128");

    assertThat(rendered).contains("UnsupportedOperationException").doesNotContain("omitted");
    assertThat(rendered).doesNotContain(BOUND_MARKER);
  }

  @Test
  void oneHundredTwentyNineSuppressedReferencesProduceTheOmissionNote() throws Exception {
    String rendered = loggedDescription("/log-bound/dup-129");

    assertThat(rendered)
        .contains("UnsupportedOperationException")
        .contains("further exceptions omitted")
        .doesNotContain(BOUND_MARKER);
  }

  @Test
  void causeChainOfExactlyThirtyTwoExceptionsIsRenderedWithoutAnOmissionNote() throws Exception {
    String rendered = loggedDescription("/log-bound/chain-32");

    assertThat(exceptionHeaderCount(rendered)).isEqualTo(32);
    assertThat(rendered).doesNotContain("omitted").doesNotContain(BOUND_MARKER);
  }

  @Test
  void causeChainOfFortyExceptionsIsBoundedToThirtyTwoWithAnOmissionNote() throws Exception {
    String rendered = loggedDescription("/log-bound/chain-40");

    assertThat(exceptionHeaderCount(rendered)).isLessThanOrEqualTo(32);
    assertThat(rendered.lines().filter(line -> line.contains("omitted"))).isNotEmpty();
    assertThat(rendered).doesNotContain(BOUND_MARKER);
  }

  @Test
  void deepCauseChainTerminatesAndKeepsTheOuterAndEarlyCauses() throws Exception {
    String rendered = loggedDescription("/log-bound/deep");

    assertThat(rendered)
        .startsWith("Unexpected error handling GET /log-bound/deep")
        .contains("IllegalStateException")
        .contains("RuntimeException")
        .doesNotContain(BOUND_MARKER);
    assertThat(exceptionHeaderCount(rendered)).isLessThanOrEqualTo(32);
  }

  private static final String BOUND_MARKER = "marker-bound-7f3a91";

  private String loggedDescription(String route) throws Exception {
    logAppender = attachLogCapture();

    mockMvc
        .perform(get(route).with(user("tester")).accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isInternalServerError());

    return logAppender.list.stream()
        .filter(e -> e.getLevel() == Level.ERROR)
        .map(ILoggingEvent::getFormattedMessage)
        .reduce(
            (first, second) -> {
              throw new AssertionError("expected a single ERROR event");
            })
        .orElseThrow();
  }

  /** Counts the exception header lines: neither the leading message, frames nor the note. */
  private static long exceptionHeaderCount(String rendered) {
    return rendered
        .lines()
        .skip(1)
        .filter(line -> !line.isBlank() && !line.startsWith("\t") && !line.contains("omitted"))
        .count();
  }

  /** Renders the event the way a log appender would: message, arguments and full throwable text. */
  private static String render(ILoggingEvent event) {
    StringBuilder text = new StringBuilder(event.getFormattedMessage());
    if (event.getArgumentArray() != null) {
      text.append(' ').append(java.util.Arrays.toString(event.getArgumentArray()));
    }
    if (event.getThrowableProxy() != null) {
      text.append('\n').append(ThrowableProxyUtil.asString(event.getThrowableProxy()));
    }
    return text.toString();
  }

  @Test
  void unexpectedExceptionLogCarriesNoRequestHeaderValuesOrBody() throws Exception {
    logAppender = attachLogCapture();

    mockMvc
        .perform(
            get("/unexpected-runtime")
                .with(user("tester"))
                // Non-Bearer scheme: a Bearer value would be rejected 401 by the resource-server
                // filter
                // before reaching the handler under test.
                .header("Authorization", "Token secret-token-value")
                .header("X-Api-Key", "secret-api-key-value")
                .header("Cookie", "session=secret-cookie-value")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\"secret-body-value\"}")
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isInternalServerError());

    assertThat(logAppender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList())
        .singleElement()
        .satisfies(
            event -> {
              String logged =
                  event.getFormattedMessage()
                      + " "
                      + (event.getThrowableProxy() == null
                          ? ""
                          : event.getThrowableProxy().getMessage());
              assertThat(logged)
                  .doesNotContain("secret-token-value")
                  .doesNotContain("secret-api-key-value")
                  .doesNotContain("secret-cookie-value")
                  .doesNotContain("secret-body-value");
              assertThat(
                      event.getArgumentArray() == null
                          ? ""
                          : java.util.Arrays.toString(event.getArgumentArray()))
                  .doesNotContain("secret-");
            });
  }

  @Test
  void lostLockReachingTheCatchAllStill409WithNoErrorLogFromTheHandler() throws Exception {
    logAppender = attachLogCapture();

    assertLostLockContract("/wrapped-lock/runtime", "corr-lost-lock-no-log");

    assertThat(logAppender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList())
        .isEmpty();
  }

  @Test
  void unexpectedErrorResponseBodyExposesNoExceptionDetail() throws Exception {
    var result =
        mockMvc
            .perform(
                get("/unexpected-runtime").with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isInternalServerError())
            .andReturn();

    String body = result.getResponse().getContentAsString();
    JsonNode json = JSON.readTree(body);
    assertThat(json.path("code").asText()).isEqualTo("INTERNAL_ERROR");
    assertThat(json.path("reason").asText()).isEqualTo("UNEXPECTED_ERROR");
    assertThat(json.path("status").asInt()).isEqualTo(500);
    assertThat(body)
        .doesNotContain("something else broke")
        .doesNotContain("IllegalStateException")
        .doesNotContain("java.lang");
  }

  private ListAppender<ILoggingEvent> attachLogCapture() {
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    handlerLogger().addAppender(appender);
    return appender;
  }

  private Logger handlerLogger() {
    return (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
  }

  @Test
  void queryTimeoutStillUses503DatabaseUnavailableContract() throws Exception {
    // A PostgreSQL statement_timeout cancels a long lock wait as a QueryTimeoutException, which is
    // not a PessimisticLockingFailureException, so it is the 503 outage response (ID-AC-114).
    double dbErrorCountBefore = counterValue("id_ms_db_error_count");

    var result =
        mockMvc
            .perform(get("/query-timeout").with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isServiceUnavailable())
            .andExpect(header().string("Retry-After", "30"))
            .andReturn();

    JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
    assertThat(body.path("code").asText()).isEqualTo("SERVICE_UNAVAILABLE");
    assertThat(body.path("reason").asText()).isEqualTo("ID_MS_DATABASE_UNAVAILABLE");
    assertThat(counterValue("id_ms_db_error_count")).isEqualTo(dbErrorCountBefore + 1);
  }

  @Test
  void optimisticLockingFailureIsNotTheConcurrentModificationResponse() throws Exception {
    // The 409 is scoped to a lost pessimistic row lock (specification section 4.7). ID MS uses no
    // optimistic locking, so this pins the scope: widening the mapping to every
    // ConcurrencyFailureException must be a deliberate, specified change.
    String correlationId = "corr-optimistic-locking";

    var result =
        mockMvc
            .perform(
                get("/optimistic-locking")
                    .with(user("tester"))
                    .header(CorrelationIdFilter.HEADER_NAME, correlationId)
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isServiceUnavailable())
            .andExpect(header().string("Retry-After", "30"))
            .andReturn();

    JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
    assertThat(body.path("code").asText()).isEqualTo("SERVICE_UNAVAILABLE");
    assertThat(body.path("reason").asText()).isEqualTo("ID_MS_DATABASE_UNAVAILABLE");
    assertThat(body.path("code").asText()).isNotEqualTo("CONCURRENT_MODIFICATION");
    assertThat(auditRowsFor(correlationId))
        .noneMatch(record -> "CONCURRENT_MODIFICATION".equals(record.getReasonCode()));
  }

  // ---- Codex CR-001: a lost row lock that reaches the advice WRAPPED in another exception ----
  // Spring resolves the outermost exception's type first and only walks getCause() when no handler
  // matches that type, so the wrappers below reach the JpaSystemException 503 handler or the
  // catch-all 500 handler today. Specification section 4.7 / ID-AC-024: every lost row lock or
  // deadlock victim is the 409 CONCURRENT_MODIFICATION, however it is wrapped.

  @Test
  void lostRowLockWrappedInJpaSystemExceptionReturns409NotTheDatabase503() throws Exception {
    assertLostLockContract("/wrapped-lock/jpa-system", "corr-wrapped-jpa-system");
  }

  @Test
  void lostRowLockAsTheCauseOfATransactionSystemExceptionReturns409() throws Exception {
    // Spring's JpaTransactionManager commit path builds
    // new TransactionSystemException("Could not commit JPA transaction", cause).
    assertLostLockContract("/wrapped-lock/transaction-system", "corr-wrapped-tx-system");
  }

  @Test
  void lostRowLockAsTheCauseOfAnUnexpectedRollbackExceptionReturns409() throws Exception {
    assertLostLockContract("/wrapped-lock/unexpected-rollback", "corr-wrapped-unexpected-rollback");
  }

  @Test
  void lostRowLockAsTheCauseOfAServletExceptionReturns409() throws Exception {
    assertLostLockContract("/wrapped-lock/servlet", "corr-wrapped-servlet");
  }

  @Test
  void lostRowLockAsTheCauseOfAGenericRuntimeExceptionReturns409() throws Exception {
    assertLostLockContract("/wrapped-lock/runtime", "corr-wrapped-runtime");
  }

  @Test
  void lostRowLockNestedTwoWrappersDeepUnderAnOuterTransactionSystemExceptionReturns409()
      throws Exception {
    // TransactionSystemException -> JpaSystemException -> DeadlockLoserDataAccessException.
    assertLostLockContract("/wrapped-lock/nested-tx-jpa", "corr-wrapped-nested-tx-jpa");
  }

  @Test
  void lostRowLockNestedTwoWrappersDeepUnderAnOuterJpaSystemExceptionReturns409() throws Exception {
    // JpaSystemException -> RuntimeException -> CannotAcquireLockException.
    assertLostLockContract("/wrapped-lock/nested-jpa-runtime", "corr-wrapped-nested-jpa-runtime");
  }

  @Test
  void lostRowLockTenWrappersDeepIsStillFoundReturns409() throws Exception {
    // Pins the lower bound of the cause-chain walk: at least ten levels are followed.
    assertLostLockContract("/wrapped-lock/deep-10", "corr-wrapped-deep-10");
  }

  @Test
  void jpaSystemExceptionWithoutALockFailureCauseStillUses503DatabaseUnavailable()
      throws Exception {
    // Guard: only a lock failure in the cause chain is the 409. Every other JpaSystemException
    // keeps the 503 outage response, its Retry-After, both outage counters and its audit reason.
    String correlationId = "corr-guard-jpa-system-plain";
    double dbErrorCountBefore = counterValue("id_ms_db_error_count");
    double dbCircuitBreakerOpenCountBefore = counterValue("id_ms_db_circuit_breaker_open_count");

    var result =
        mockMvc
            .perform(
                get("/wrapped-lock/jpa-system-no-lock")
                    .with(user("tester"))
                    .header(CorrelationIdFilter.HEADER_NAME, correlationId)
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isServiceUnavailable())
            .andExpect(header().string("Retry-After", "30"))
            .andReturn();

    JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
    assertThat(body.path("code").asText()).isEqualTo("SERVICE_UNAVAILABLE");
    assertThat(body.path("reason").asText()).isEqualTo("ID_MS_DATABASE_UNAVAILABLE");
    assertThat(counterValue("id_ms_db_error_count")).isEqualTo(dbErrorCountBefore + 1);
    assertThat(counterValue("id_ms_db_circuit_breaker_open_count"))
        .isEqualTo(dbCircuitBreakerOpenCountBefore + 1);
    assertThat(auditRowsFor(correlationId))
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getResult()).isEqualTo("FAILURE");
              assertThat(record.getReasonCode()).isEqualTo("ID_MS_DATABASE_UNAVAILABLE");
            });
  }

  @Test
  void transactionSystemExceptionWithoutALockFailureCauseStillReturns500AndStoresOneFailureRecord()
      throws Exception {
    assertStillUnexpected500("/wrapped-lock/transaction-system-no-lock", "corr-guard-tx-plain");
  }

  @Test
  void wrapperOfAnOptimisticLockingFailureKeepsItsCurrentResponseNotTheConflict() throws Exception {
    // Guard: the cause match is scoped to PessimisticLockingFailureException, not to every
    // ConcurrencyFailureException (specification section 4.7).
    assertStillDependency503("/wrapped-lock/jpa-system-optimistic", "corr-guard-jpa-optimistic");
    assertStillUnexpected500(
        "/wrapped-lock/transaction-system-optimistic", "corr-guard-tx-optimistic");
  }

  @Test
  void aQueryTimeoutInTheChainIsTheDatabaseUnavailableResponseNotTheConflictNorThe500()
      throws Exception {
    // A statement cancelled by the PostgreSQL statement_timeout is a QueryTimeoutException, which
    // is not a lost lock, so it is never the conflict. Wrapped in a failed commit it is still the
    // 503 ID_MS_DATABASE_UNAVAILABLE response (ID-AC-114), not the generic 500.
    assertStillDependency503("/wrapped-lock/jpa-system-query-timeout", "corr-guard-jpa-timeout");
    assertStillDependency503(
        "/wrapped-lock/transaction-system-query-timeout", "corr-guard-tx-timeout");
  }

  @Test
  void lostRowLockHeldOnlyAsATransactionsApplicationExceptionIsNotUnwrappedToday()
      throws Exception {
    // Recorded limit, not a requirement. When a rollback (or a commit after a non-rollback
    // exception) fails, Spring attaches the application's own exception to the
    // TransactionSystemException through initApplicationException; it is not in the getCause()
    // chain, which is the rollback failure. The lost-lock walk follows getCause() only, so a lock
    // failure held only there keeps the generic 500 today.
    assertStillUnexpected500(
        "/wrapped-lock/transaction-system-application-exception",
        "corr-limit-tx-application-exception");
  }

  @Test
  void aVeryDeepCauseChainIsWalkedWithABoundAndDoesNotHangOrOverflow() throws Exception {
    // Guard: the walk is bounded. A 1000-level chain with the lock failure at the bottom must not
    // hang or overflow the stack. The chosen bound is at least 10 (see the deep-10 test above) and
    // below 1000, so the lock failure this deep is not found and the request keeps the generic 500.
    assertStillUnexpected500("/wrapped-lock/deep-1000", "corr-guard-deep-1000");
  }

  private void assertStillUnexpected500(String route, String correlationId) throws Exception {
    double dbErrorCountBefore = counterValue("id_ms_db_error_count");

    var result =
        mockMvc
            .perform(
                get(route)
                    .with(user("tester"))
                    .header(CorrelationIdFilter.HEADER_NAME, correlationId)
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isInternalServerError())
            .andExpect(header().doesNotExist("Retry-After"))
            .andReturn();

    JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
    assertThat(body.path("code").asText()).isEqualTo("INTERNAL_ERROR");
    assertThat(body.path("reason").asText()).isEqualTo("UNEXPECTED_ERROR");
    assertThat(counterValue("id_ms_db_error_count")).isEqualTo(dbErrorCountBefore);
    assertOneServerErrorRecord(correlationId);
  }

  private void assertStillDependency503(String route, String correlationId) throws Exception {
    var result =
        mockMvc
            .perform(
                get(route)
                    .with(user("tester"))
                    .header(CorrelationIdFilter.HEADER_NAME, correlationId)
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isServiceUnavailable())
            .andExpect(header().string("Retry-After", "30"))
            .andReturn();

    JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
    assertThat(body.path("code").asText()).isEqualTo("SERVICE_UNAVAILABLE");
    assertThat(body.path("reason").asText()).isEqualTo("ID_MS_DATABASE_UNAVAILABLE");
    assertThat(auditRowsFor(correlationId))
        .noneMatch(record -> "CONCURRENT_MODIFICATION".equals(record.getReasonCode()));
  }

  // ---- Issue 686 / ID-AC-058: a request that cannot get a pooled connection is the 503 ----------
  // A request that cannot get a connection from the pool within the connection wait fails with a
  // Spring CannotCreateTransactionException (a TransactionException, not a DataAccessException)
  // whose cause is Hikari's SQLTransientConnectionException. Specification section 15: it is the
  // 503 ID_MS_DATABASE_UNAVAILABLE response, counted as an outage. The guards below keep the
  // mapping narrow: a lost lock wrapped in it stays the 409, and any other transaction failure
  // stays the generic 500.

  @Test
  void aPoolConnectionTimeoutReturns503DatabaseUnavailableCountsAnOutageAndWritesAFailureAudit()
      throws Exception {
    String correlationId = "corr-pool-connection-timeout";
    double dbErrorCountBefore = counterValue("id_ms_db_error_count");
    double dbCircuitBreakerOpenCountBefore = counterValue("id_ms_db_circuit_breaker_open_count");

    var result =
        mockMvc
            .perform(
                get("/transaction-failure/pool-timeout")
                    .with(user("tester"))
                    .header(CorrelationIdFilter.HEADER_NAME, correlationId)
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isServiceUnavailable())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(header().string("Retry-After", "30"))
            .andExpect(header().string("Content-Language", "en-AU"))
            .andExpect(header().string("X-Platform-Extension", "true"))
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn();

    JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
    assertThat(body.path("code").asText()).isEqualTo("SERVICE_UNAVAILABLE");
    assertThat(body.path("reason").asText()).isEqualTo("ID_MS_DATABASE_UNAVAILABLE");
    assertThat(body.path("status").asInt()).isEqualTo(503);
    assertThat(body.path("referenceError").asText())
        .isEqualTo("https://ime.example.com.au/errors/SERVICE_UNAVAILABLE");
    assertThat(body.path("@type").asText()).isEqualTo("Error");
    assertThat(counterValue("id_ms_db_error_count")).isEqualTo(dbErrorCountBefore + 1);
    assertThat(counterValue("id_ms_db_circuit_breaker_open_count"))
        .isEqualTo(dbCircuitBreakerOpenCountBefore + 1);
    assertThat(auditRowsFor(correlationId))
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getResult()).isEqualTo("FAILURE");
              assertThat(record.getReasonCode()).isEqualTo("ID_MS_DATABASE_UNAVAILABLE");
              assertThat(record.getCallerIdentity()).isEqualTo("tester");
            });
  }

  @Test
  void
      aLostLockSubclassWrappedInACannotCreateTransactionExceptionIsStillTheConcurrentModification409()
          throws Exception {
    // Guard: the lost-lock check runs first, so a lost lock found anywhere in the cause chain is
    // the 409 with no Retry-After and no outage count, even when the wrapper is the new type.
    assertLostLockContract(
        "/transaction-failure/lost-lock-subclass", "corr-create-tx-lock-subclass");
  }

  @Test
  void aPlainPessimisticLockFailureWrappedInACannotCreateTransactionExceptionIsStillThe409()
      throws Exception {
    assertLostLockContract("/transaction-failure/lost-lock-plain", "corr-create-tx-lock-plain");
  }

  @Test
  void anUnexpectedRollbackExceptionStillReturns500UnexpectedErrorWithBothCountersUnchanged()
      throws Exception {
    // Guard: only a missing connection is the 503. UnexpectedRollbackException is a
    // TransactionException too, but the transaction had a connection, so it is not an outage.
    assertUnrelatedTransactionFailureStays500(
        "unexpected-rollback", "corr-guard-unexpected-rollback");
  }

  @Test
  void aTransactionTimedOutExceptionStillReturns500UnexpectedErrorWithBothCountersUnchanged()
      throws Exception {
    // Guard: the mapping is by the missing-connection type, not by every TransactionException.
    assertUnrelatedTransactionFailureStays500("transaction-timed-out", "corr-guard-tx-timed-out");
  }

  @Test
  void anIllegalTransactionStateExceptionStillReturns500UnexpectedErrorWithBothCountersUnchanged()
      throws Exception {
    // Guard: same scope check as above, for the third TransactionException subtype that is not a
    // missing connection.
    assertUnrelatedTransactionFailureStays500(
        "illegal-transaction-state", "corr-guard-illegal-tx-state");
  }

  private void assertUnrelatedTransactionFailureStays500(String kind, String correlationId)
      throws Exception {
    double dbErrorCountBefore = counterValue("id_ms_db_error_count");
    double dbCircuitBreakerOpenCountBefore = counterValue("id_ms_db_circuit_breaker_open_count");

    var result =
        mockMvc
            .perform(
                get("/transaction-failure/" + kind)
                    .with(user("tester"))
                    .header(CorrelationIdFilter.HEADER_NAME, correlationId)
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isInternalServerError())
            .andExpect(header().doesNotExist("Retry-After"))
            .andReturn();

    JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
    assertThat(body.path("code").asText()).isEqualTo("INTERNAL_ERROR");
    assertThat(body.path("reason").asText()).isEqualTo("UNEXPECTED_ERROR");
    assertThat(body.path("status").asInt()).isEqualTo(500);
    assertThat(counterValue("id_ms_db_error_count")).isEqualTo(dbErrorCountBefore);
    assertThat(counterValue("id_ms_db_circuit_breaker_open_count"))
        .isEqualTo(dbCircuitBreakerOpenCountBefore);
    assertOneServerErrorRecord(correlationId);
  }

  /** ID-AC-121: a 500 of a signed-in caller stores one FAILURE record, reason UNEXPECTED_ERROR. */
  private void assertOneServerErrorRecord(String correlationId) {
    assertThat(auditRowsFor(correlationId))
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getResult()).isEqualTo("FAILURE");
              assertThat(record.getReasonCode()).isEqualTo("UNEXPECTED_ERROR");
            });
  }

  private List<IdMsAuditRecord> auditRowsFor(String correlationId) {
    return auditRepository.findAll().stream()
        .filter(record -> correlationId.equals(record.getCorrelationId()))
        .toList();
  }

  private double counterValue(String meterName) {
    Counter counter = meterRegistry.find(meterName).counter();
    return counter == null ? 0d : counter.count();
  }

  @org.springframework.web.bind.annotation.RestController
  static class TestController {

    @Autowired private PlatformTransactionManager transactionManager;

    @Autowired private IdMsAuditService auditService;

    @GetMapping("/boom")
    String boom() {
      throw new ServiceException("boom");
    }

    @GetMapping("/missing")
    String missing() {
      throw new ResourceNotFoundException("missing");
    }

    @GetMapping("/invalid")
    String invalid() {
      throw new ValidationFailedException("invalid");
    }

    @GetMapping("/invalid-lifecycle")
    String invalidLifecycle() {
      throw new InvalidLifecycleTransitionException("invalid lifecycle");
    }

    @GetMapping("/immutable")
    String immutable() {
      throw new ImmutableResourceException("immutable");
    }

    @GetMapping("/db-down")
    String dbDown() {
      throw new DependencyUnavailableException("db unavailable");
    }

    @GetMapping("/version-conflict")
    String versionConflict() {
      throw new VersionConflictException("conflict");
    }

    @GetMapping("/integrity-conflict")
    String integrityConflict() {
      throw new DataIntegrityViolationException("duplicate");
    }

    @GetMapping("/repository-down")
    String repositoryDown() {
      throw new DataAccessResourceFailureException("Postgres unavailable");
    }

    @GetMapping("/lock-contention")
    String lockContention() {
      throw new CannotAcquireLockException("row lock acquisition timed out");
    }

    @GetMapping("/lock-contention-plain")
    String lockContentionPlain() {
      throw new PessimisticLockingFailureException("row lock lost");
    }

    @GetMapping("/optimistic-locking")
    String optimisticLocking() {
      throw new OptimisticLockingFailureException("stale version");
    }

    @GetMapping("/query-timeout")
    String queryTimeout() {
      throw new QueryTimeoutException("statement timed out");
    }

    @GetMapping("/auth-required")
    String authRequired() {
      throw new BadCredentialsException("credentials are not usable");
    }

    @GetMapping("/committed-then-unexpected")
    String committedThenUnexpected() {
      // A change and its success record commit; a later step of the same request then fails.
      new TransactionTemplate(transactionManager)
          .executeWithoutResult(
              status ->
                  auditService.recordSubscriptionSuccess(
                      "CREATE_HUB_SUBSCRIPTION", "sub-committed", "SUBSCRIPTION_CREATED"));
      throw new IllegalStateException("after the commit");
    }

    @GetMapping("/rolled-back-then-unexpected")
    String rolledBackThenUnexpected() {
      // The success record is inserted, then the change fails and the transaction rolls back.
      new TransactionTemplate(transactionManager)
          .executeWithoutResult(
              status -> {
                auditService.recordSubscriptionSuccess(
                    "CREATE_HUB_SUBSCRIPTION", "sub-rolled-back", "SUBSCRIPTION_CREATED");
                throw new IllegalStateException("the change failed");
              });
      return "unreachable";
    }

    @GetMapping("/unexpected-runtime")
    String unexpectedRuntime() {
      throw new IllegalStateException("something else broke");
    }

    @GetMapping("/log-path/**")
    String logPath() {
      throw new IllegalStateException("something else broke");
    }

    @GetMapping("/log-secret/{kind}")
    String logSecret(@PathVariable String kind) {
      String url = "jdbc:postgresql://db.internal:5432/id?user=svc&password=s3cret-";
      switch (kind) {
        case "top":
          throw new IllegalStateException(url + "top");
        case "nested":
          throw new IllegalStateException(
              "outer failure",
              new RuntimeException("middle failure", new IllegalArgumentException(url + "nested")));
        default:
          IllegalStateException failure = new IllegalStateException("outer failure");
          failure.addSuppressed(new UnsupportedOperationException(url + "suppressed"));
          throw failure;
      }
    }

    @GetMapping("/log-bound/{kind}")
    String logBound(@PathVariable String kind) {
      String marker = "marker-bound-7f3a91";
      switch (kind) {
        case "wide":
          IllegalStateException wide =
              new IllegalStateException(
                  "outer", new IllegalArgumentException(marker, new ArithmeticException(marker)));
          for (int i = 0; i < 40; i++) {
            wide.addSuppressed(new UnsupportedOperationException(marker + i));
          }
          throw wide;
        case "dup-100000":
          throw duplicateSuppressed(100_000, marker);
        case "dup-128":
          throw duplicateSuppressed(128, marker);
        case "dup-129":
          throw duplicateSuppressed(129, marker);
        case "chain-32":
          throw boundChain(32, marker);
        case "chain-40":
          throw boundChain(40, marker);
        case "deep":
          throw boundChain(40, marker);
        default:
          throw new IllegalArgumentException(kind);
      }
    }

    // One suppressed exception listed many times: Java does not deduplicate addSuppressed.
    private static RuntimeException duplicateSuppressed(int references, String secret) {
      IllegalStateException failure = new IllegalStateException(secret);
      UnsupportedOperationException repeated = new UnsupportedOperationException(secret);
      for (int i = 0; i < references; i++) {
        failure.addSuppressed(repeated);
      }
      return failure;
    }

    private static RuntimeException boundChain(int total, String secret) {
      Throwable current = new IllegalArgumentException(secret);
      for (int level = 2; level < total; level++) {
        current = new RuntimeException(secret, current);
      }
      return new IllegalStateException(secret, current);
    }

    @GetMapping("/wrapped-lock/{kind}")
    String wrappedLock(@PathVariable String kind) throws Exception {
      CannotAcquireLockException lock =
          new CannotAcquireLockException("row lock acquisition timed out");
      switch (kind) {
        case "jpa-system":
          throw new JpaSystemException(
              new PessimisticLockingFailureException("row lock lost", lock));
        case "transaction-system":
          throw new TransactionSystemException("Could not commit JPA transaction", lock);
        case "unexpected-rollback":
          throw new UnexpectedRollbackException("Transaction rolled back", lock);
        case "servlet":
          throw new ServletException("wrapped", lock);
        case "runtime":
          throw new RuntimeException("wrapper", lock);
        case "nested-tx-jpa":
          throw new TransactionSystemException(
              "Could not commit JPA transaction",
              new JpaSystemException(
                  new DeadlockLoserDataAccessException("deadlock victim", lock)));
        case "nested-jpa-runtime":
          throw new JpaSystemException(new RuntimeException("inner wrapper", lock));
        case "deep-10":
          throw chain(10, lock);
        case "deep-1000":
          throw chain(1000, lock);
        case "jpa-system-no-lock":
          throw new JpaSystemException(new RuntimeException("flush failed"));
        case "transaction-system-no-lock":
          throw new TransactionSystemException(
              "Could not commit JPA transaction", new RuntimeException("commit failed"));
        case "jpa-system-optimistic":
          throw new JpaSystemException(new OptimisticLockingFailureException("stale version"));
        case "transaction-system-optimistic":
          throw new TransactionSystemException(
              "Could not commit JPA transaction",
              new OptimisticLockingFailureException("stale version"));
        case "transaction-system-application-exception":
          TransactionSystemException rollbackFailed =
              new TransactionSystemException(
                  "Could not roll back JPA transaction", new RuntimeException("rollback failed"));
          rollbackFailed.initApplicationException(lock);
          throw rollbackFailed;
        case "jpa-system-query-timeout":
          throw new JpaSystemException(new QueryTimeoutException("statement timed out"));
        case "transaction-system-query-timeout":
          throw new TransactionSystemException(
              "Could not commit JPA transaction", new QueryTimeoutException("statement timed out"));
        default:
          throw new IllegalArgumentException(kind);
      }
    }

    @GetMapping("/transaction-failure/{kind}")
    String transactionFailure(@PathVariable String kind) {
      switch (kind) {
        case "pool-timeout":
          // What the transaction manager raises when the pool gives no connection in time.
          throw new CannotCreateTransactionException(
              "Could not open JPA EntityManager for transaction",
              new SQLTransientConnectionException(
                  "HikariPool-1 - Connection is not available, request timed out after 300ms"
                      + " (total=1, active=1, idle=0, waiting=0)"));
        case "lost-lock-subclass":
          throw new CannotCreateTransactionException(
              "Could not open JPA EntityManager for transaction",
              new CannotAcquireLockException("row lock acquisition timed out"));
        case "lost-lock-plain":
          throw new CannotCreateTransactionException(
              "Could not open JPA EntityManager for transaction",
              new PessimisticLockingFailureException("row lock lost"));
        case "unexpected-rollback":
          throw new UnexpectedRollbackException(
              "Transaction silently rolled back because it has been marked as rollback-only");
        case "transaction-timed-out":
          throw new TransactionTimedOutException("Transaction timed out: deadline was in the past");
        case "illegal-transaction-state":
          throw new IllegalTransactionStateException(
              "Pre-bound JDBC Connection found! JpaTransactionManager does not support running"
                  + " within DataSourceTransactionManager");
        default:
          throw new IllegalArgumentException(kind);
      }
    }

    private static RuntimeException chain(int wrappers, Throwable bottom) {
      RuntimeException top = new RuntimeException("wrapper 1", bottom);
      for (int level = 2; level <= wrappers; level++) {
        top = new RuntimeException("wrapper " + level, top);
      }
      return top;
    }
  }
}

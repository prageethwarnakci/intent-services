package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.core.JsonGenerationException;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.error.GlobalExceptionHandler;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * ID-AC-092: a server-side defect (a stored specification payload that cannot be read, a payload
 * that cannot be serialized) is {@code 500 INTERNAL_ERROR} with reason {@code UNEXPECTED_ERROR} and
 * the body of specification section 4.4, never {@code 400}; a caller mistake keeps its {@code 4xx}.
 * The response carries no internal text, the cause is logged at {@code ERROR} and the request
 * writes a failure record with reason {@code UNEXPECTED_ERROR} (specification section 3.18).
 */
class ServerDefectFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final String GENERIC_MESSAGE =
      "An unexpected server error occurred while processing the request.";

  @MockitoSpyBean private ObjectMapper objectMapper;
  @Autowired private IntentSpecificationRecordRepository repository;
  @Autowired private IdMsAuditRepository auditRepository;

  private final AtomicBoolean failSerialization = new AtomicBoolean();
  private ListAppender<ILoggingEvent> logAppender;

  @BeforeEach
  void installFaultAndLogCapture() throws Exception {
    failSerialization.set(false);
    doAnswer(
            invocation -> {
              if (failSerialization.get()
                  && invocation.getArgument(0) instanceof ObjectNode node
                  && node.has("specKey")) {
                throw new JsonGenerationException("serializer defect", (JsonGenerator) null);
              }
              return invocation.callRealMethod();
            })
        .when(objectMapper)
        .writeValueAsString(any());
    Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
    logAppender = new ListAppender<>();
    logAppender.start();
    logger.addAppender(logAppender);
  }

  @AfterEach
  void removeFaultAndLogCapture() {
    failSerialization.set(false);
    ((Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class)).detachAppender(logAppender);
  }

  @Test
  void corruptStoredPayloadOnReadByIdIsA500WithAFailureRecordAndAnErrorLog() {
    String draftId = "draft-defect-read";
    saveCorruptRow("ispec-defect-read", draftId, "defect-read", "1");
    long before = unexpectedFailureRecords();
    try {
      ResponseEntity<String> response =
          restTemplate.exchange(
              url(SPEC_BASE + "/ispec-defect-read"),
              HttpMethod.GET,
              withAuth(FunctionalTestJwtSupport.devopsToken()),
              String.class);

      assertInternalError(response);
      assertThat(unexpectedFailureRecords()).isEqualTo(before + 1);
      assertThat(errorLines())
          .singleElement()
          .satisfies(
              line ->
                  assertThat(line)
                      .contains("GET")
                      .contains("JsonParseException")
                      .doesNotContain("not-valid-json"));
    } finally {
      repository.deleteById(draftId);
    }
  }

  @Test
  void corruptStoredPayloadOnListIsA500() {
    String draftId = "draft-defect-list";
    saveCorruptRow("ispec-defect-list", draftId, "defect-list", "v9.8.7");
    try {
      ResponseEntity<String> response =
          restTemplate.exchange(
              url(SPEC_BASE + "?offset=0&limit=5&version=v9.8.7"),
              HttpMethod.GET,
              withAuth(FunctionalTestJwtSupport.devopsToken()),
              String.class);

      assertInternalError(response);
      assertThat(errorLines())
          .singleElement()
          .satisfies(line -> assertThat(line).doesNotContain("not-valid-json"));
    } finally {
      repository.deleteById(draftId);
    }
  }

  @ParameterizedTest(name = "stored body {0} read by id is a 500")
  @ValueSource(strings = {"[]", "null", "42"})
  void storedBodyThatIsNotAJsonObjectOnReadByIdIsA500(String storedBody) {
    String draftId = "draft-defect-shape-read";
    saveRow("ispec-defect-shape-read", draftId, "defect-shape-read", "1", storedBody);
    long before = unexpectedFailureRecords();
    try {
      ResponseEntity<String> response =
          restTemplate.exchange(
              url(SPEC_BASE + "/ispec-defect-shape-read"),
              HttpMethod.GET,
              withAuth(FunctionalTestJwtSupport.devopsToken()),
              String.class);

      assertInternalError(response);
      assertThat(unexpectedFailureRecords()).isEqualTo(before + 1);
      assertThat(errorLines())
          .singleElement()
          .satisfies(
              line ->
                  assertThat(line)
                      .contains("GET")
                      .contains("InternalFaultException")
                      .satisfies(
                          text ->
                              assertThat(leaksStoredBody(text, storedBody))
                                  .as("error log line leaks the stored body %s", storedBody)
                                  .isFalse()));
    } finally {
      repository.deleteById(draftId);
    }
  }

  @ParameterizedTest(name = "stored body {0} read through the list is a 500")
  @ValueSource(strings = {"[]", "null", "42"})
  void storedBodyThatIsNotAJsonObjectOnListIsA500(String storedBody) {
    String draftId = "draft-defect-shape-list";
    saveRow("ispec-defect-shape-list", draftId, "defect-shape-list", "v9.8.6", storedBody);
    long before = unexpectedFailureRecords();
    try {
      ResponseEntity<String> response =
          restTemplate.exchange(
              url(SPEC_BASE + "?offset=0&limit=5&version=v9.8.6"),
              HttpMethod.GET,
              withAuth(FunctionalTestJwtSupport.devopsToken()),
              String.class);

      assertInternalError(response);
      assertThat(unexpectedFailureRecords()).isEqualTo(before + 1);
      assertThat(errorLines())
          .singleElement()
          .satisfies(
              line ->
                  assertThat(line)
                      .contains("GET")
                      .satisfies(
                          text ->
                              assertThat(leaksStoredBody(text, storedBody))
                                  .as("error log line leaks the stored body %s", storedBody)
                                  .isFalse()));
    } finally {
      repository.deleteById(draftId);
    }
  }

  @Test
  void serializationFailureOnCreateIsA500AndStoresNothing() {
    long before = unexpectedFailureRecords();
    failSerialization.set(true);

    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE),
            HttpMethod.POST,
            withAuth(
                FunctionalTestJwtSupport.devopsToken(),
                "{\"specKey\": \"defect-create\", \"name\": \"Defect\"}"),
            String.class);
    failSerialization.set(false);

    assertInternalError(response);
    assertThat(repository.findAll().stream().map(IntentSpecificationRecord::getSpecKey))
        .doesNotContain("defect-create");
    assertThat(unexpectedFailureRecords()).isEqualTo(before + 1);
    assertThat(errorLines())
        .singleElement()
        .satisfies(line -> assertThat(line).doesNotContain("defect-create"));
  }

  @Test
  void serializationFailureOnEditIsA500() {
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), "defect-edit");
    long before = unexpectedFailureRecords();
    failSerialization.set(true);

    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()),
            HttpMethod.PUT,
            withAuthAndIfMatch(
                FunctionalTestJwtSupport.devopsToken(),
                draft.etag(),
                "{\"specKey\": \"defect-edit\", \"name\": \"Edited\"}"),
            String.class);
    failSerialization.set(false);

    assertInternalError(response);
    assertThat(unexpectedFailureRecords()).isEqualTo(before + 1);
  }

  @Test
  void unknownLifecycleStatusFilterKeepsItsBadRequest() {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "?offset=0&limit=5&lifecycleStatus=bogus"),
            HttpMethod.GET,
            withAuth(FunctionalTestJwtSupport.devopsToken()),
            String.class);

    assertBadRequest(response);
    assertThat(errorLines()).isEmpty();
  }

  @Test
  void serverManagedFieldOnCreateKeepsItsBadRequest() {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE),
            HttpMethod.POST,
            withAuth(
                FunctionalTestJwtSupport.devopsToken(),
                "{\"specKey\": \"defect-forbidden\", \"name\": \"X\", \"id\": \"client-id\"}"),
            String.class);

    assertBadRequest(response);
  }

  @Test
  void changedSpecKeyOnEditKeepsItsBadRequest() {
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), "defect-speckey");

    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()),
            HttpMethod.PUT,
            withAuthAndIfMatch(
                FunctionalTestJwtSupport.devopsToken(),
                draft.etag(),
                "{\"specKey\": \"another-key\", \"name\": \"X\"}"),
            String.class);

    assertBadRequest(response);
  }

  @Test
  void badHubCallbackKeepsItsBadRequest() {
    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "/hub"),
            HttpMethod.POST,
            withAuth(
                FunctionalTestJwtSupport.hubopsToken(),
                "{\"callback\": \"http://ime.example.com/listener/defect\", \"query\": \"\"}"),
            String.class);

    assertBadRequest(response);
  }

  private void saveCorruptRow(String id, String draftId, String specKey, String version) {
    saveRow(id, draftId, specKey, version, "not-valid-json");
  }

  private void saveRow(
      String id, String draftId, String specKey, String version, String storedBody) {
    repository.save(
        new IntentSpecificationRecord(
            id,
            specKey,
            draftId,
            version,
            SpecificationLifecycleStatus.ACTIVE,
            id,
            "etag-" + specKey,
            storedBody,
            Instant.now(),
            null,
            NaasFixtures.naasIdFor(specKey),
            BigInteger.ONE));
  }

  private void assertInternalError(ResponseEntity<String> response) {
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    assertThat(response.getHeaders().getFirst("Content-Language")).isEqualTo("en-AU");
    assertThat(response.getHeaders().getFirst("X-Platform-Extension")).isEqualTo("true");
    assertThat(response.getHeaders().getFirst("Cache-Control")).isEqualTo("no-store");
    JsonNode body = readTree(response.getBody());
    assertThat(body.path("code").asText()).isEqualTo("INTERNAL_ERROR");
    assertThat(body.path("reason").asText()).isEqualTo("UNEXPECTED_ERROR");
    assertThat(body.path("message").asText()).isEqualTo(GENERIC_MESSAGE);
    assertThat(body.path("status").asInt()).isEqualTo(500);
    assertThat(body.path("referenceError").asText())
        .isEqualTo("https://ime.example.com.au/errors/INTERNAL_ERROR");
    assertThat(body.path("@type").asText()).isEqualTo("Error");
    assertThat(response.getBody())
        .doesNotContain("Stored specification payload")
        .doesNotContain("Unable to serialize")
        .doesNotContain("not-valid-json");
  }

  private void assertBadRequest(ResponseEntity<String> response) {
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    JsonNode body = readTree(response.getBody());
    assertThat(body.path("code").asText()).isEqualTo("BAD_REQUEST");
    assertThat(body.path("reason").asText()).isEqualTo("BAD_REQUEST");
  }

  private long unexpectedFailureRecords() {
    List<IdMsAuditRecord> rows = auditRepository.findAll();
    return rows.stream()
        .filter(row -> "FAILURE".equals(row.getResult()))
        .filter(row -> "UNEXPECTED_ERROR".equals(row.getReasonCode()))
        .count();
  }

  private static final java.util.regex.Pattern STACK_FRAME_ENTRY =
      java.util.regex.Pattern.compile("^\\s*at\\s+\\S+\\(.*\\)\\s*$");
  private static final java.util.regex.Pattern STACK_OMITTED_SUMMARY =
      java.util.regex.Pattern.compile("^\\s*\\.\\.\\. \\d+ (more|common frames omitted)\\s*$");

  // True when the stored text appears in the log text outside real stack trace entries. Only whole
  // lines that are a frame entry ("at pkg.Class.method(File.java:42)") or the omitted-frames
  // summary
  // are dropped, because a line number there can equal the stored body by chance; every other line,
  // including "Caused by:" and "Suppressed:" headers, is message text and is checked in full.
  private static boolean leaksStoredBody(String line, String storedBody) {
    String remaining =
        line.lines()
            .filter(text -> !STACK_FRAME_ENTRY.matcher(text).matches())
            .filter(text -> !STACK_OMITTED_SUMMARY.matcher(text).matches())
            .collect(java.util.stream.Collectors.joining("\n"));
    return remaining.contains(storedBody);
  }

  @ParameterizedTest(name = "location-shaped message line {0} is flagged")
  @ValueSource(
      strings = {
        "invalid payload (Payload.java:42)",
        "Stored body rejected at (Loader.java:42)",
        "Caused by: java.lang.IllegalStateException: stored body 42 (Reader.java:7)"
      })
  void theStoredBodyGuardFlagsMessageTextNextToALocation(String messageLine) {
    String text = messageLine + "\n\tat com.example.Filter.doFilterInternal(Filter.java:9)";
    assertThat(leaksStoredBody(text, "42")).isTrue();
  }

  @ParameterizedTest(name = "synthetic leaky line {0} is flagged")
  @ValueSource(
      strings = {
        "Stored specification payload is invalid: 42",
        "stored body [] rejected",
        "Invalid stored payload: []",
        "payload=null",
        "Unexpected error handling GET /x: body=42"
      })
  void theStoredBodyGuardFlagsALeakedBody(String leakyLine) {
    String frame = "\tat com.example.Filter.doFilterInternal(Filter.java:42)";
    boolean flagged =
        leaksStoredBody(leakyLine + "\n" + frame, "42")
            || leaksStoredBody(leakyLine + "\n" + frame, "[]")
            || leaksStoredBody(leakyLine + "\n" + frame, "null");
    assertThat(flagged).isTrue();
  }

  @Test
  void theStoredBodyGuardIgnoresLineNumbersInStackFrames() {
    String clean =
        "Unexpected error handling GET /intentManagement/v5/intentSpecification/x: \n"
            + "com.example.InternalFaultException\n"
            + "\tat com.example.Filter.doFilterInternal(Filter.java:42)\n"
            + "\tat com.example.Proxy.call(<generated>)";
    assertThat(leaksStoredBody(clean, "42")).isFalse();
    assertThat(leaksStoredBody(clean, "[]")).isFalse();
    assertThat(leaksStoredBody(clean, "null")).isFalse();
  }

  private List<String> errorLines() {
    return logAppender.list.stream()
        .filter(event -> event.getLevel() == Level.ERROR)
        .map(ServerDefectFunctionalTest::render)
        .toList();
  }

  private static String render(ILoggingEvent event) {
    StringBuilder text = new StringBuilder(event.getFormattedMessage());
    if (event.getArgumentArray() != null) {
      text.append(' ').append(java.util.Arrays.toString(event.getArgumentArray()));
    }
    return text.toString();
  }
}

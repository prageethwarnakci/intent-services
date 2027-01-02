package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * ID-AC-082 over real HTTP and a socket, so the bytes of a header are the ones the test chose: the
 * accepted values (1 to 128 characters of ASCII letters, digits, {@code .}, {@code _} and {@code
 * -}), the generated version 4 UUID for an absent, empty, too long or other value, the spellings of
 * the header name, the value in the response of {@code 401}, {@code 403}, {@code 413} and {@code
 * 415}, in the log context of the request and in every audit record it writes. Every non-ASCII
 * character is a unicode escape.
 */
class CorrelationIdFunctionalTest extends FunctionalTestBase {

  private static final String BASE = "/intentManagement/v5/intentSpecification";
  private static final Pattern UUID_V4 =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");

  @Autowired private IdMsAuditRepository auditRepository;

  /** The status and the headers (lower-case names, first value) of one answer. */
  private record Reply(int status, Map<String, String> headers) {
    String correlationId() {
      return headers.get("x-correlation-id");
    }
  }

  /** One request over a socket; {@code headerLines} are written as given (bytes, no checks). */
  private Reply raw(String method, String target, List<byte[]> headerLines, byte[] body) {
    ByteArrayOutputStream request = new ByteArrayOutputStream();
    request.writeBytes(
        (method + " " + target + " HTTP/1.1\r\n").getBytes(StandardCharsets.US_ASCII));
    request.writeBytes(("Host: localhost:" + port + "\r\n").getBytes(StandardCharsets.US_ASCII));
    for (byte[] line : headerLines) {
      request.writeBytes(line);
      request.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
    }
    if (body != null) {
      request.writeBytes(
          ("Content-Length: " + body.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
    }
    request.writeBytes("Connection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
    if (body != null) {
      request.writeBytes(body);
    }
    try (Socket socket = new Socket("localhost", port)) {
      socket.setSoTimeout(15_000);
      socket.getOutputStream().write(request.toByteArray());
      socket.getOutputStream().flush();
      String text = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
      String head = text.substring(0, text.indexOf("\r\n\r\n"));
      String[] lines = head.split("\r\n");
      int status = Integer.parseInt(lines[0].split(" ")[1]);
      Map<String, String> headers = new TreeMap<>();
      for (int i = 1; i < lines.length; i++) {
        int colon = lines[i].indexOf(':');
        headers.putIfAbsent(
            lines[i].substring(0, colon).toLowerCase(Locale.ROOT),
            lines[i].substring(colon + 1).trim());
      }
      return new Reply(status, headers);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static byte[] line(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] latin1(String text) {
    return text.getBytes(StandardCharsets.ISO_8859_1);
  }

  private static byte[] bearer() {
    return line("Authorization: Bearer " + FunctionalTestJwtSupport.devopsToken());
  }

  private Reply health(byte[] correlationHeader) {
    return raw(
        "GET", "/health", correlationHeader == null ? List.of() : List.of(correlationHeader), null);
  }

  private static void assertGeneratedVersion4(String value) {
    assertThat(value).matches(UUID_V4);
    UUID parsed = UUID.fromString(value);
    assertThat(parsed.version()).isEqualTo(4);
    assertThat(parsed.variant()).isEqualTo(2);
  }

  // --- accepted values -------------------------------------------------------------------------

  @ParameterizedTest(name = "a value of {0} characters is returned as sent")
  @ValueSource(ints = {1, 2, 127, 128})
  void aValueOf1To128AcceptedCharactersIsReturnedAsSent(int length) {
    String value = "aZ09._-".repeat(20).substring(0, length);

    Reply reply = health(line("X-Correlation-Id: " + value));

    assertThat(reply.status()).isEqualTo(200);
    assertThat(reply.correlationId()).isEqualTo(value);
  }

  @ParameterizedTest(name = "the character {0} is accepted")
  @ValueSource(strings = {".", "_", "-", "A", "z", "0", "9"})
  void everyAcceptedCharacterIsReturnedAsSent(String character) {
    String value = "x" + character + "y";

    assertThat(health(line("X-Correlation-Id: " + value)).correlationId()).isEqualTo(value);
  }

  // --- values that are replaced by a generated UUID --------------------------------------------

  @Test
  void aValueOf129CharactersIsReplacedByAVersion4Uuid() {
    String tooLong = "a".repeat(129);

    Reply reply = health(line("X-Correlation-Id: " + tooLong));

    assertThat(reply.status()).isEqualTo(200);
    assertThat(reply.correlationId()).isNotEqualTo(tooLong);
    assertGeneratedVersion4(reply.correlationId());
  }

  @Test
  void anAbsentHeaderGivesAVersion4Uuid() {
    Reply first = health(null);
    Reply second = health(null);

    assertGeneratedVersion4(first.correlationId());
    assertGeneratedVersion4(second.correlationId());
    assertThat(first.correlationId())
        .as("a fresh value for each request")
        .isNotEqualTo(second.correlationId());
  }

  @Test
  void anEmptyValueGivesAVersion4Uuid() {
    Reply reply = health(line("X-Correlation-Id:"));

    assertThat(reply.status()).isEqualTo(200);
    assertGeneratedVersion4(reply.correlationId());
  }

  static Stream<Arguments> valuesOfOtherCharacters() {
    return Stream.of(
        Arguments.of("a non-ASCII letter as UTF-8", line("X-Correlation-Id: caf\u00e9")),
        Arguments.of(
            "a non-ASCII letter as one Latin-1 byte", latin1("X-Correlation-Id: caf\u00e9")),
        Arguments.of("a non-ASCII digit as UTF-8", line("X-Correlation-Id: a\u0663b")),
        Arguments.of("a fullwidth letter as UTF-8", line("X-Correlation-Id: \uff21bc")),
        Arguments.of(
            "a 128-character value with one non-ASCII letter at its end",
            line("X-Correlation-Id: " + "a".repeat(127) + "\u00e9")),
        Arguments.of("a space inside", line("X-Correlation-Id: ab cd")),
        Arguments.of("a colon", line("X-Correlation-Id: ab:cd")),
        Arguments.of("a slash", line("X-Correlation-Id: ab/cd")),
        Arguments.of("a plus sign", line("X-Correlation-Id: ab+cd")),
        Arguments.of("a semicolon", line("X-Correlation-Id: ab;cd")),
        Arguments.of("a comma", line("X-Correlation-Id: ab,cd")));
  }

  @ParameterizedTest(name = "{0} gives a version 4 UUID")
  @MethodSource("valuesOfOtherCharacters")
  void aValueWithAnyOtherCharacterIsReplacedByAVersion4Uuid(String label, byte[] headerLine) {
    Reply reply = health(headerLine);

    assertThat(reply.status()).as(label).isEqualTo(200);
    assertGeneratedVersion4(reply.correlationId());
  }

  // --- the spelling of the header name ---------------------------------------------------------

  @ParameterizedTest(name = "the name spelled {0} is read the same way")
  @ValueSource(
      strings = {"X-Correlation-ID", "x-correlation-id", "X-CORRELATION-ID", "X-Correlation-Id"})
  void theHeaderNameIsReadInAnyLetterCase(String spelling) {
    Reply accepted = health(line(spelling + ": spelled-ok-1"));
    Reply rejected = health(line(spelling + ": " + "b".repeat(129)));

    assertThat(accepted.correlationId()).isEqualTo("spelled-ok-1");
    assertGeneratedVersion4(rejected.correlationId());
  }

  // --- every response, 401, 403, 413 and 415 included ------------------------------------------

  private record Refusal(String label, int status, Reply reply) {}

  private Reply refusal(int status, List<byte[]> extra, byte[] correlation) {
    List<byte[]> headers = new java.util.ArrayList<>(extra);
    if (correlation != null) {
      headers.add(correlation);
    }
    Reply reply =
        switch (status) {
          case 401 -> raw("GET", BASE, headers, null);
          case 403 ->
              raw(
                  "DELETE",
                  BASE + "/ispec-anything",
                  withBearer(headers, FunctionalTestJwtSupport.busopsToken()),
                  null);
          case 413 ->
              raw(
                  "POST",
                  BASE,
                  withBearer(
                      withType(headers, "application/json"),
                      FunctionalTestJwtSupport.devopsToken()),
                  "{\"specKey\": \"k\", \"pad\": \""
                      .concat("p".repeat(1_048_600))
                      .concat("\"}")
                      .getBytes(StandardCharsets.UTF_8));
          case 415 ->
              raw(
                  "POST",
                  BASE,
                  withBearer(
                      withType(headers, "text/plain"), FunctionalTestJwtSupport.devopsToken()),
                  "{}".getBytes(StandardCharsets.UTF_8));
          default -> throw new IllegalArgumentException("status " + status);
        };
    assertThat(reply.status()).isEqualTo(status);
    return reply;
  }

  private static List<byte[]> withBearer(List<byte[]> headers, String token) {
    List<byte[]> all = new java.util.ArrayList<>(headers);
    all.add(line("Authorization: Bearer " + token));
    return all;
  }

  private static List<byte[]> withType(List<byte[]> headers, String type) {
    List<byte[]> all = new java.util.ArrayList<>(headers);
    all.add(line("Content-Type: " + type));
    return all;
  }

  @ParameterizedTest(name = "a {0} response carries the value sent")
  @ValueSource(ints = {401, 403, 413, 415})
  void aRefusalCarriesTheValueTheRequestSent(int status) {
    String value = "refusal-" + status + "-" + UUID.randomUUID();

    Reply reply = refusal(status, List.of(), line("X-Correlation-Id: " + value));

    assertThat(reply.correlationId()).isEqualTo(value);
  }

  @ParameterizedTest(name = "a {0} response carries a generated version 4 UUID when none is sent")
  @ValueSource(ints = {401, 403, 413, 415})
  void aRefusalCarriesAGeneratedValueWhenNoneIsSent(int status) {
    Reply reply = refusal(status, List.of(), null);

    assertGeneratedVersion4(reply.correlationId());
  }

  @ParameterizedTest(
      name = "a {0} response carries a generated version 4 UUID for an invalid value")
  @ValueSource(ints = {401, 403, 413, 415})
  void aRefusalReplacesAnInvalidValue(int status) {
    Reply reply = refusal(status, List.of(), line("X-Correlation-Id: " + "c".repeat(129)));

    assertGeneratedVersion4(reply.correlationId());
  }

  // --- the log context and the audit records ---------------------------------------------------

  @Test
  void theValueIsInTheLogContextOfTheRequestThatLogs() {
    String value = "log-context-" + UUID.randomUUID();

    try (GroupLogCapture logs = new GroupLogCapture()) {
      Reply reply =
          raw(
              "GET",
              BASE,
              List.of(line("X-Correlation-Id: " + value)),
              null); // 401: the entry point logs

      assertThat(reply.status()).isEqualTo(401);
      List<ILoggingEvent> warnings = logs.events("IdMsAuthenticationEntryPoint", Level.WARN);
      assertThat(warnings).isNotEmpty();
      assertThat(warnings)
          .allSatisfy(
              event -> assertThat(event.getMDCPropertyMap()).containsEntry("correlationId", value));
    }
  }

  @Test
  void aGeneratedValueIsInTheLogContextToo() {
    try (GroupLogCapture logs = new GroupLogCapture()) {
      Reply reply = raw("GET", BASE, List.of(), null);

      assertThat(reply.status()).isEqualTo(401);
      assertThat(logs.events("IdMsAuthenticationEntryPoint", Level.WARN))
          .isNotEmpty()
          .allSatisfy(
              event ->
                  assertThat(event.getMDCPropertyMap())
                      .containsEntry("correlationId", reply.correlationId()));
    }
  }

  @Test
  void theLogContextEndsWithTheRequestAndTheNextRequestHasItsOwn() {
    String first = "ctx-first-" + UUID.randomUUID();
    String second = "ctx-second-" + UUID.randomUUID();

    try (GroupLogCapture logs = new GroupLogCapture()) {
      raw("GET", BASE, List.of(line("X-Correlation-Id: " + first)), null);
      raw("GET", BASE, List.of(line("X-Correlation-Id: " + second)), null);

      List<String> contexts =
          logs.events("IdMsAuthenticationEntryPoint", Level.WARN).stream()
              .map(event -> event.getMDCPropertyMap().get("correlationId"))
              .toList();
      assertThat(contexts).containsExactly(first, second);
    }
  }

  @Test
  void everyAuditRecordOfARequestCarriesTheValueSuccessAndFailureAlike() {
    String key = "cid-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    String token = FunctionalTestJwtSupport.devopsToken();
    String createId = "audit-create-" + UUID.randomUUID();
    String refusedId = "audit-refused-" + UUID.randomUUID();
    String notFoundId = "audit-notfound-" + UUID.randomUUID();
    Set<String> before = auditIds();

    Reply created =
        raw(
            "POST",
            BASE,
            List.of(
                line("Authorization: Bearer " + token),
                line("Content-Type: application/json"),
                line("X-Correlation-Id: " + createId)),
            NaasFixtures.createBody(key, "n").getBytes(StandardCharsets.UTF_8));
    Reply refused =
        raw(
            "POST",
            BASE,
            List.of(
                line("Authorization: Bearer " + token),
                line("Content-Type: application/json"),
                line("X-Correlation-Id: " + refusedId)),
            "{\"name\": \"no specKey\"}".getBytes(StandardCharsets.UTF_8));
    Reply missing =
        raw(
            "DELETE",
            BASE + "/draft/id-draft-does-not-exist",
            List.of(
                line("Authorization: Bearer " + token),
                line("If-Match: \"x\""),
                line("X-Correlation-Id: " + notFoundId)),
            null);

    assertThat(created.status()).isEqualTo(201);
    assertThat(refused.status()).isEqualTo(422);
    assertThat(missing.status()).isEqualTo(404);
    List<IdMsAuditRecord> added =
        auditRepository.findAll().stream().filter(row -> !before.contains(row.getId())).toList();
    assertThat(added).hasSize(3);
    assertThat(added)
        .extracting(IdMsAuditRecord::getCorrelationId)
        .containsExactlyInAnyOrder(createId, refusedId, notFoundId);
    assertThat(added)
        .extracting(IdMsAuditRecord::getResult)
        .containsExactlyInAnyOrder("SUCCESS", "FAILURE", "FAILURE");
  }

  @Test
  void aGeneratedValueIsInTheAuditRecordOfTheRequest() {
    String key = "cid-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    Set<String> before = auditIds();

    Reply created =
        raw(
            "POST",
            BASE,
            List.of(
                line("Authorization: Bearer " + FunctionalTestJwtSupport.devopsToken()),
                line("Content-Type: application/json"),
                line("X-Correlation-Id: " + "d".repeat(129))),
            NaasFixtures.createBody(key, "n").getBytes(StandardCharsets.UTF_8));

    assertThat(created.status()).isEqualTo(201);
    assertGeneratedVersion4(created.correlationId());
    assertThat(
            auditRepository.findAll().stream()
                .filter(row -> !before.contains(row.getId()))
                .map(IdMsAuditRecord::getCorrelationId))
        .containsExactly(created.correlationId());
  }

  private Set<String> auditIds() {
    Set<String> ids = new HashSet<>();
    auditRepository.findAll().forEach(row -> ids.add(row.getId()));
    return ids;
  }
}

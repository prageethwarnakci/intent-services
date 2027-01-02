package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Shared base of the group authorisation functional tests (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}): the real application on a random port, a request
 * builder that sends zero, one or several {@code x-group-id} lines, the audit rows of one request
 * (found by the correlation identifier the test chose), the log capture, and the assertion of a
 * group failure response. A subclass or one of the mode bases starts the application with a rules
 * file.
 *
 * <p>H2 in PostgreSQL mode, like the rest of the suite: the audit rows are read with the
 * repository, so what is asserted is the persistence mapping, not the production database.
 */
public abstract class GroupFunctionalTestBase extends FunctionalTestBase {

  public static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  public static final String GROUP_HEADER = "x-group-id";

  @Autowired protected IdMsAuditRepository auditRepository;
  @Autowired protected IntentSpecificationRecordRepository recordRepository;

  protected GroupLogCapture logs;

  @BeforeEach
  void captureLogs() {
    logs = new GroupLogCapture();
  }

  @AfterEach
  void releaseLogs() {
    logs.close();
  }

  // ---- a request -------------------------------------------------------------------------------

  /** One request: the token, the {@code x-group-id} lines, and the optional extras. */
  public static final class Request {
    private String token;
    private final List<String> groupLines = new ArrayList<>();
    private String ifMatch;
    private String body;
    private String contentType;
    private String correlationId = "gt-" + UUID.randomUUID();
    private final Map<String, String> extraHeaders = new LinkedHashMap<>();

    public static Request with(String token) {
      Request request = new Request();
      request.token = token;
      return request;
    }

    /** Adds one {@code x-group-id} line per value; none adds no line. */
    public Request group(String... values) {
      groupLines.addAll(Arrays.asList(values));
      return this;
    }

    public Request ifMatch(String value) {
      this.ifMatch = value;
      return this;
    }

    public Request body(String json) {
      this.body = json;
      return this;
    }

    /** Sends the body with this {@code Content-Type} in place of the route's own. */
    public Request contentType(String value) {
      this.contentType = value;
      return this;
    }

    /** Replaces the generated correlation identifier, for requests a test wants to find in bulk. */
    public Request correlation(String id) {
      this.correlationId = id;
      return this;
    }

    /** Adds one more header, for the test-only seams that read a header of their own. */
    public Request header(String name, String value) {
      extraHeaders.put(name, value);
      return this;
    }

    public String correlationId() {
      return correlationId;
    }

    HttpEntity<String> toEntity() {
      HttpHeaders headers = new HttpHeaders();
      if (token != null) {
        headers.setBearerAuth(token);
      }
      for (String line : groupLines) {
        headers.add(GROUP_HEADER, line);
      }
      if (ifMatch != null) {
        headers.set(HttpHeaders.IF_MATCH, ifMatch);
      }
      headers.set("X-Correlation-Id", correlationId);
      extraHeaders.forEach(headers::set);
      if (body != null) {
        headers.setContentType(
            contentType == null
                ? MediaType.APPLICATION_JSON
                : MediaType.parseMediaType(contentType));
      }
      return new HttpEntity<>(body, headers);
    }
  }

  /** What came back, with the correlation identifier the request carried. */
  public record Reply(ResponseEntity<String> response, String correlationId) {

    public int status() {
      return response.getStatusCode().value();
    }

    public String header(String name) {
      return response.getHeaders().getFirst(name);
    }

    public String body() {
      return response.getBody();
    }

    /** The body cut for an assertion message, so a failing list does not print every row. */
    public String shortBody() {
      String body = response.getBody();
      return body == null || body.length() <= 300 ? body : body.substring(0, 300) + "...";
    }
  }

  public Reply send(HttpMethod method, String path, Request request) {
    HttpEntity<String> entity = request.toEntity();
    if (HttpMethod.PATCH.equals(method) && request.body != null && request.contentType == null) {
      HttpHeaders patchHeaders = new HttpHeaders();
      patchHeaders.putAll(entity.getHeaders());
      patchHeaders.setContentType(MediaType.parseMediaType("application/merge-patch+json"));
      entity = new HttpEntity<>(request.body, patchHeaders);
    }
    ResponseEntity<String> response =
        restTemplate.exchange(url(path), method, entity, String.class);
    return new Reply(response, request.correlationId());
  }

  /**
   * The request sent exactly once over a socket, to a target the HTTP client would rewrite (a
   * percent escape, which it encodes again) or retry (a {@code 503} that carries {@code
   * Retry-After}). The target is written as given.
   */
  public Reply sendOnce(String method, String target, Request request) {
    HttpEntity<String> entity = request.toEntity();
    return GroupRawWire.sendOnce(
        port, method, target, entity.getHeaders(), request.body, request.correlationId());
  }

  /** A response read off a raw socket: the status, the header block and the body as text. */
  public record RawReply(int status, String headers, String body) {}

  /**
   * Sends {@code GET target} over a raw socket, so that a request target the HTTP client would
   * rewrite (an invalid percent escape, which the container refuses before any servlet runs and
   * answers through its error dispatch to {@code /error}) reaches the container as written.
   */
  public RawReply rawGet(String target, String token) {
    StringBuilder request = new StringBuilder();
    request.append("GET ").append(target).append(" HTTP/1.1\r\n");
    request.append("Host: localhost:").append(port).append("\r\n");
    if (token != null) {
      request.append("Authorization: Bearer ").append(token).append("\r\n");
    }
    request.append("Connection: close\r\n\r\n");
    try (java.net.Socket socket = new java.net.Socket("localhost", port)) {
      socket.setSoTimeout(10_000);
      socket
          .getOutputStream()
          .write(request.toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
      socket.getOutputStream().flush();
      String all =
          new String(
              socket.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      int split = all.indexOf("\r\n\r\n");
      String head = split < 0 ? all : all.substring(0, split);
      String body = split < 0 ? "" : all.substring(split + 4);
      int status = Integer.parseInt(head.split(" ", 3)[1]);
      return new RawReply(status, head, body);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  protected Reply get(String path, Request request) {
    return send(HttpMethod.GET, path, request);
  }

  protected Reply list(Request request) {
    return get(SPEC_BASE + "?offset=0&limit=20", request);
  }

  protected Reply post(String path, Request request) {
    return send(HttpMethod.POST, path, request);
  }

  protected Reply createDraftAs(String token, String group, String specKey) {
    return post(
        SPEC_BASE,
        Request.with(token)
            .group(group)
            .body("{\"specKey\": \"" + specKey + "\", \"name\": \"Group Test Spec\"}"));
  }

  /** A payload that activates a draft of {@code specKey}: the governed activation fields. */
  protected static String activationBody(String specKey) {
    return """
        {
          "specKey": "%s",
          "name": "Group Test Spec",
          "lifecycleStatus": "ACTIVE",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {
            "expressionLanguage": "JSON-LD",
            "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
          },
          "targetEntitySchema": {
            "@schemaLocation": "https://ime.example.com/schema.json",
            "schemaHash": "sha256:abcdef"
          }
        }
        """
        .formatted(specKey);
  }

  /** {@code PUT} activation of a draft, with the {@code ETag} the create answered. */
  protected Reply activateDraftAs(
      String token, String group, String draftId, String etag, String specKey) {
    return send(
        HttpMethod.PUT,
        SPEC_BASE + "/draft/" + draftId,
        Request.with(token).group(group).ifMatch(etag).body(activationBody(specKey)));
  }

  /**
   * The draft id of a draft created through {@link #createDraftAs}, which must have answered 201.
   */
  protected String draftIdOf(Reply created) {
    assertThat(created.status()).as("create draft: %s", created.body()).isEqualTo(201);
    return readTree(created.body()).path("draftId").asText();
  }

  protected String uniqueKey(String prefix) {
    return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
  }

  /**
   * Retires the active version of {@code specKey}, if the shared database holds one, through the
   * API. The next activation of the key is then its first one and writes one audit row, whatever
   * the other tests of the shared database have activated. A group bound to a key list can only
   * create the keys on that list, so a test that needs a fresh active version of a bound key
   * retires the earlier one instead of choosing a key of its own.
   */
  protected void retireActiveVersionOf(String specKey, String token, String group) {
    recordRepository
        .findFirstBySpecKeyAndLifecycleStatusOrderByActivatedAtDesc(
            specKey, SpecificationLifecycleStatus.ACTIVE)
        .ifPresent(
            active -> {
              Reply retired =
                  send(
                      HttpMethod.DELETE,
                      SPEC_BASE + "/" + active.getSpecId(),
                      Request.with(token).group(group).ifMatch(active.getEtag()));
              assertThat(retired.status())
                  .as("retire the active version of %s: %s", specKey, retired.shortBody())
                  .isEqualTo(204);
            });
  }

  protected JsonNode json(Reply reply) {
    return readTree(reply.body());
  }

  // ---- the audit rows of one request -----------------------------------------------------------

  /** The number of audit rows in the test database. */
  public long auditRowCount() {
    return auditRepository.count();
  }

  /** Every audit row written under {@code correlationId}. */
  public List<IdMsAuditRecord> rowsFor(String correlationId) {
    return auditRepository.findAll().stream()
        .filter(row -> correlationId.equals(row.getCorrelationId()))
        .toList();
  }

  /** The one audit row of the request; fails when there are none or several. */
  protected IdMsAuditRecord onlyRowFor(Reply reply) {
    List<IdMsAuditRecord> rows = rowsFor(reply.correlationId());
    assertThat(rows)
        .as("audit rows of one request (status %s, body %s)", reply.status(), reply.shortBody())
        .hasSize(1);
    return rows.get(0);
  }

  /** Chained checks on the group columns of one audit row; each check names what it asserts. */
  protected static final class RowCheck {
    private final IdMsAuditRecord row;

    private RowCheck(IdMsAuditRecord row) {
      this.row = row;
    }

    public RowCheck decision(String expected) {
      assertThat(row.getDecision()).as("decision").isEqualTo(expected);
      return this;
    }

    public RowCheck reason(String expected) {
      assertThat(row.getReasonCode()).as("reason_code").isEqualTo(expected);
      return this;
    }

    public RowCheck result(String expected) {
      assertThat(row.getResult()).as("result").isEqualTo(expected);
      return this;
    }

    /** The group id as stored: the value as received when well formed, else {@code null}. */
    public RowCheck group(String expected) {
      assertThat(row.getGroupId()).as("group_id").isEqualTo(expected);
      return this;
    }

    public RowCheck grantSource(String expected) {
      assertThat(row.getGrantSource()).as("grant_source").isEqualTo(expected);
      return this;
    }

    public RowCheck policyVersion(String expected) {
      assertThat(row.getPolicyVersion()).as("policy_version").isEqualTo(expected);
      return this;
    }

    public RowCheck caller(String expected) {
      assertThat(row.getCallerIdentity()).as("caller_identity").isEqualTo(expected);
      return this;
    }

    /**
     * The token roles as a set of lower-case names; the order of the joined string is not fixed.
     */
    public RowCheck tokenRoles(String... expected) {
      assertThat(roleSet(row.getTokenRoles()))
          .as("token_roles %s", row.getTokenRoles())
          .isEqualTo(Set.of(expected));
      return this;
    }

    /**
     * The derived roles as a set of lower-case names; the order of the joined string is not fixed.
     */
    public RowCheck derivedRoles(String... expected) {
      assertThat(roleSet(row.getDerivedRoles()))
          .as("derived_roles %s", row.getDerivedRoles())
          .isEqualTo(Set.of(expected));
      return this;
    }

    public RowCheck operation(String expected) {
      assertThat(row.getOperation()).as("operation").isEqualTo(expected);
      return this;
    }
  }

  protected static RowCheck check(IdMsAuditRecord row) {
    return new RowCheck(row);
  }

  protected static Set<String> roleSet(String joined) {
    if (joined == null) {
      return null;
    }
    if (joined.isEmpty()) {
      return Set.of();
    }
    return Arrays.stream(joined.split(","))
        .map(role -> role.toLowerCase(Locale.ROOT))
        .collect(Collectors.toUnmodifiableSet());
  }

  // ---- the response of a group failure ---------------------------------------------------------

  /**
   * The security error response of ID MS specification 3.15 "Failure responses": the status, the
   * code and the reason in the common error body, and the headers every error keeps. It is also
   * never the servlet container's error page and never carries a challenge.
   */
  protected void assertSecurityErrorResponse(Reply reply, int status, String code, String reason) {
    assertThat(reply.status()).as("status of %s", reply.shortBody()).isEqualTo(status);
    JsonNode body = json(reply);
    assertThat(body.path("code").asText()).isEqualTo(code);
    assertThat(body.path("reason").asText()).isEqualTo(reason);
    assertThat(body.path("status").asInt()).isEqualTo(status);
    assertThat(body.path("@type").asText()).isEqualTo("Error");
    assertThat(body.path("message").asText()).isNotBlank();
    assertThat(body.path("referenceError").asText()).isNotBlank();
    // The container's error page has none of the platform error body's fields.
    assertThat(reply.body()).doesNotContain("<html").doesNotContain("Whitelabel");
    assertThat(reply.header(HttpHeaders.CONTENT_TYPE)).startsWith(MediaType.APPLICATION_JSON_VALUE);
    assertThat(reply.header(HttpHeaders.CONTENT_LANGUAGE)).isEqualTo("en-AU");
    assertThat(reply.header("X-Platform-Extension")).isEqualTo("true");
    assertThat(reply.header(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
    assertThat(reply.header("X-Correlation-Id")).isEqualTo(reply.correlationId());
    assertThat(reply.header(HttpHeaders.WWW_AUTHENTICATE)).isNull();
  }

  /**
   * No response header is {@code x-group-id} and nothing in the response repeats a given value. The
   * search is only sound for a value that no fixed word of an answer holds and the random
   * correlation id cannot (a hyphenated marker, not {@code a} or {@code -ab}); for any other value,
   * compare the answer with the answer to a marker instead.
   */
  protected void assertGroupIdNotEchoed(Reply reply, String... receivedValues) {
    assertThat(reply.response().getHeaders().headerNames())
        .noneMatch(name -> GROUP_HEADER.equalsIgnoreCase(name));
    String everything =
        reply.body() == null ? "" : reply.body() + reply.response().getHeaders().toString();
    for (String value : receivedValues) {
      assertThat(everything).doesNotContain(value);
    }
  }
}

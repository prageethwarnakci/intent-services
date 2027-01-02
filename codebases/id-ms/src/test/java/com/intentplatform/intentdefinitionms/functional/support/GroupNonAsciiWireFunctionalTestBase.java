package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.functional.support.GroupRawWire.HeaderValue;
import com.intentplatform.intentdefinitionms.persistence.WebhookDeliveryOutboxRepository;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Shared base of the tests of the ASCII-only lower-casing of the group id (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.20, answer 12 and option A): the requests that
 * carry a non-ASCII header value as bytes on a socket (see {@link GroupRawWire}), and the check
 * that the raw value is in no response, no log line and no audit row. A subclass starts the
 * application with one of the {@code ASCII_LOOKUP_*} rules files, which hold the entry {@link
 * GroupAuthorizationFixtures#KELVIN_GROUP}, whose id the Kelvin sign would reach if it were folded
 * into {@code k}.
 */
public abstract class GroupNonAsciiWireFunctionalTestBase extends GroupFunctionalTestBase {

  protected static final String CALLER = "ascii-lowercase-caller";

  @Autowired protected JdbcTemplate jdbc;
  @Autowired protected WebhookDeliveryOutboxRepository outboxRepository;

  protected String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  /** The list route, with the group header value sent as the bytes given. */
  protected Reply rawList(HeaderValue group) {
    return GroupRawWire.get(
        port, SPEC_BASE + "?offset=0&limit=20", busops(), "gt-" + UUID.randomUUID(), group);
  }

  /** A create of {@code specKey}, with the group header value sent as the bytes given. */
  protected Reply rawCreate(HeaderValue group, String specKey) {
    return GroupRawWire.post(
        port,
        SPEC_BASE,
        busops(),
        "gt-" + UUID.randomUUID(),
        group,
        NaasFixtures.completeCreate(
            naasFixtureJdbc,
            "{\"specKey\": \"" + specKey + "\", \"name\": \"Ascii Lower Case Spec\"}"));
  }

  /** The values of the lower-casing decision, as the argument source of a parameterized test. */
  protected static Stream<org.junit.jupiter.params.provider.Arguments> nonAsciiValues() {
    return GroupRawWire.nonAsciiValues();
  }

  /**
   * The raw value is in no response header, no response body, no captured log line at INFO or
   * above, and no column of the audit rows of the request. The value is searched for as the service
   * can see it: as Latin-1 (how the container decodes a header) and as UTF-8 (how the client wrote
   * it). A request that is refused as malformed never has its value echoed, logged or stored (ID MS
   * specification 3.15 "Header contract"; the audit delta, requirement "The audit table gains seven
   * nullable columns and nothing else changes").
   */
  protected void assertRawValueNowhere(Reply reply, HeaderValue value) {
    List<String> forms =
        List.of(
            new String(value.bytes(), StandardCharsets.ISO_8859_1),
            new String(value.bytes(), StandardCharsets.UTF_8));
    String headers = reply.response().getHeaders().toString();
    String body = reply.body() == null ? "" : reply.body();
    String logLines = String.join("\n", logs.lines());
    String rows =
        jdbc.queryForList(
                "select * from id_ms_audit where correlation_id = ?", reply.correlationId())
            .toString();
    for (String form : forms) {
      assertThat(headers).as("response headers").doesNotContain(form);
      assertThat(body).as("response body").doesNotContain(form);
      assertThat(logLines).as("log lines").doesNotContain(form);
      assertThat(rows).as("audit rows of the request").doesNotContain(form);
    }
  }
}

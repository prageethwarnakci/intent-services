package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.GroupNonAsciiWireFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupRawWire;
import com.intentplatform.intentdefinitionms.functional.support.GroupRawWire.HeaderValue;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A header value with a non-ASCII character, sent as bytes on a socket, under {@code off} (OpenSpec
 * change {@code id-ms-group-authorization-phase-2-observe}, task 2.20, answer 12 and option A;
 * capability {@code id-ms-group-context-filter}, requirement "One mode rule": {@code off} ignores
 * any, no or a malformed header and writes no group record). The application runs with the {@code
 * ascii-lookup-off} rules.
 *
 * <p>Such a header is ignored: the request is answered as before the filter existed, the seven
 * group columns of any record it writes are null, and the raw value is in no response, no log line
 * and no row. These cases hold today and must keep holding.
 */
class GroupNonAsciiWireOffFunctionalTest extends GroupNonAsciiWireFunctionalTestBase {

  private static final Fixture FIXTURE = Fixture.ASCII_LOOKUP_OFF;

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, FIXTURE);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("nonAsciiValues")
  @DisplayName("Wire, off: a non-ASCII header is ignored and writes no group record")
  void aNonAsciiHeaderIsIgnored(HeaderValue value) {
    Reply reply = rawList(value);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.body()).doesNotContain("GROUP_").doesNotContain("INTERNAL_ERROR");
    assertThat(rowsFor(reply.correlationId())).as("a read writes no audit row in off").isEmpty();
    assertRawValueNowhere(reply, value);
  }

  @Test
  @DisplayName("Wire, off: a create succeeds and its row has no group fields")
  void aCreateSucceedsWithNoGroupFields() {
    Reply reply = rawCreate(GroupRawWire.KELVIN_IN_ENTRY_ID, uniqueKey("ascii-off"));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    IdMsAuditRecord row = onlyRowFor(reply);
    assertThat(row.getResult()).isEqualTo("SUCCESS");
    assertThat(row.getGroupId()).isNull();
    assertThat(row.getDerivedRoles()).isNull();
    assertThat(row.getTokenRoles()).isNull();
    assertThat(row.getPeerIdentity()).isNull();
    assertThat(row.getDecision()).isNull();
    assertThat(row.getGrantSource()).isNull();
    assertThat(row.getPolicyVersion()).isNull();
    assertRawValueNowhere(reply, GroupRawWire.KELVIN_IN_ENTRY_ID);
  }
}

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
 * A header value with a non-ASCII character, sent as bytes on a socket, under {@code observe}
 * (OpenSpec change {@code id-ms-group-authorization-phase-2-observe}, task 2.20, answer 12 and
 * option A; capability {@code id-ms-group-context-filter}, requirement "One mode rule"; capability
 * {@code id-ms-group-audit}, requirement "One record per checked request carries the group
 * decision"). The application runs with the {@code ascii-lookup-observe} rules, which hold an entry
 * {@code gk1} next to {@code g1}.
 *
 * <p>Under {@code observe} such a header is answered as before the filter existed, and one record
 * carries the decision {@code OBSERVE_DENY} with the would-be reason {@code GROUP_HEADER_MALFORMED}
 * and a null {@code group_id}; the raw value is in no response, no log line and no row. See {@link
 * GroupNonAsciiWireEnforceFunctionalTest} for why the UTF-8 forms of the Kelvin sign and of a
 * katakana word fail today on the wire before any lower-casing: the container hands the filter
 * control characters, the firewall refuses the value, the filter's guard logs it and, under {@code
 * observe}, lets the request go on with no record.
 */
class GroupNonAsciiWireObserveFunctionalTest extends GroupNonAsciiWireFunctionalTestBase {

  private static final Fixture FIXTURE = Fixture.ASCII_LOOKUP_OBSERVE;

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, FIXTURE);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("nonAsciiValues")
  @DisplayName("Wire, observe: a non-ASCII header is answered as before and recorded as malformed")
  void aNonAsciiHeaderIsAnsweredAsBeforeAndRecorded(HeaderValue value) {
    Reply reply = rawList(value);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.body()).doesNotContain("GROUP_").doesNotContain("INTERNAL_ERROR");
    assertThat(reply.header("X-Platform-Extension")).isEqualTo("true");
    check(onlyRowFor(reply))
        .decision("OBSERVE_DENY")
        .reason("GROUP_HEADER_MALFORMED")
        .group(null)
        .tokenRoles("busops")
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
    assertRawValueNowhere(reply, value);
  }

  @Test
  @DisplayName("Wire, observe: the Kelvin sign is not recorded as an allowed request of gk1")
  void theKelvinSignIsNotRecordedAsTheEntryItFoldsTo() {
    // The control: the entry exists, and its ASCII spelling is recorded as an allowed request.
    Reply served = rawList(GroupRawWire.ascii("gk1"));
    check(onlyRowFor(served)).decision("OBSERVE_ALLOW").grantSource("group").group("gk1");

    Reply reply = rawList(GroupRawWire.KELVIN_IN_ENTRY_ID);

    assertThat(reply.status()).isEqualTo(200);
    IdMsAuditRecord row = onlyRowFor(reply);
    assertThat(row.getDecision()).isEqualTo("OBSERVE_DENY");
    assertThat(row.getGrantSource()).as("no lookup, so no grant source").isNull();
    assertThat(row.getDerivedRoles()).as("no lookup, so no derived roles").isNull();
    assertThat(row.getGroupId()).isNull();
    assertRawValueNowhere(reply, GroupRawWire.KELVIN_IN_ENTRY_ID);
  }

  @Test
  @DisplayName("Wire, observe: a create succeeds as before, with the would-be record on its row")
  void aCreateIsAnsweredAsBeforeWithTheWouldBeRecord() {
    Reply reply = rawCreate(GroupRawWire.KELVIN_IN_ENTRY_ID, uniqueKey("ascii-observe"));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    check(onlyRowFor(reply))
        .result("SUCCESS")
        .decision("OBSERVE_DENY")
        .reason("GROUP_HEADER_MALFORMED")
        .group(null)
        .policyVersion(FIXTURE.sha256());
    assertRawValueNowhere(reply, GroupRawWire.KELVIN_IN_ENTRY_ID);
  }
}

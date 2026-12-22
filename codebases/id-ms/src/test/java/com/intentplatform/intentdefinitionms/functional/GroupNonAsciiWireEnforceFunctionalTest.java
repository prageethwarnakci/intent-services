package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KELVIN_GROUP;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_KELVIN_GROUP;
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
 * A header value with a non-ASCII character, sent as bytes on a socket, under {@code enforce}
 * (OpenSpec change {@code id-ms-group-authorization-phase-2-observe}, task 2.20, answer 12 and
 * option A; capability {@code id-ms-group-context-filter}, requirement "The header contract and the
 * routes outside the check", scenario "A non-ASCII look-alike"; ID MS specification 3.15 "Header
 * contract", row "Syntax"; ADR-021 section 10.1, row "Value"). The application runs with the {@code
 * ascii-lookup-enforce} rules, which hold an entry {@code gk1} next to {@code g1}.
 *
 * <p>The decision says that any non-ASCII character makes the header malformed: {@code 400
 * BAD_REQUEST}, reason {@code GROUP_HEADER_MALFORMED}, the common headers, one failure record with
 * a null {@code group_id}, and the raw value in no response, no log line and no row. These tests
 * ask for that over the wire, where a client sends the UTF-8 form of a character (the Kelvin sign,
 * U+212A, is the bytes E2 84 AA) or one Latin-1 byte.
 *
 * <p>What the container hands the filter is not the character: it decodes header bytes as Latin-1,
 * so the Kelvin sign arrives as three characters of which one is a C1 control character, and Spring
 * Security's request firewall refuses a header value that holds one when the filter reads it
 * ({@code RequestRejectedException}). The filter's guard turns that failure into the governed
 * {@code 500 UNEXPECTED_ERROR} under {@code enforce} (and, under {@code observe}, into a logged
 * failure and no record). So these cases fail before any lower-casing and are not closed by the
 * change in {@code GroupIdSyntax} alone; the cases whose Latin-1 form holds printable characters
 * only (the dotted capital I, a fullwidth letter, one Latin-1 byte) reach the syntax check and are
 * already {@code 400}. The folding itself is tested where the filter is handed the character (the
 * filter test of this task).
 */
class GroupNonAsciiWireEnforceFunctionalTest extends GroupNonAsciiWireFunctionalTestBase {

  private static final Fixture FIXTURE = Fixture.ASCII_LOOKUP_ENFORCE;

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, FIXTURE);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("nonAsciiValues")
  @DisplayName(
      "Wire, enforce: a header holding a non-ASCII character is 400 GROUP_HEADER_MALFORMED")
  void aNonAsciiHeaderIsMalformed(HeaderValue value) {
    Reply reply = rawList(value);

    assertSecurityErrorResponse(reply, 400, "BAD_REQUEST", "GROUP_HEADER_MALFORMED");
    check(onlyRowFor(reply))
        .result("FAILURE")
        .decision("DENY")
        .reason("GROUP_HEADER_MALFORMED")
        .group(null)
        .tokenRoles("busops")
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
    assertRawValueNowhere(reply, value);
  }

  @Test
  @DisplayName("Wire, enforce: the Kelvin sign is not served as gk1, which is served as ASCII")
  void theKelvinSignIsNotServedAsTheEntryItFoldsTo() {
    // The control: the entry exists, and its ASCII spellings (any case) are served as that group.
    for (String ascii : new String[] {"gk1", "GK1", "gK1"}) {
      Reply served = rawList(GroupRawWire.ascii(ascii));

      assertThat(served.status()).as("%s: %s", ascii, served.shortBody()).isEqualTo(200);
      IdMsAuditRecord row = onlyRowFor(served);
      check(row)
          .decision("ALLOW")
          .grantSource("group")
          .derivedRoles("busops")
          .tokenRoles("busops")
          .policyVersion(FIXTURE.sha256());
      assertThat(row.getGroupId()).isEqualToIgnoringCase(KELVIN_GROUP);
    }

    // The look-alike would fold into that entry; it is refused before any lookup.
    Reply refused = rawList(GroupRawWire.KELVIN_IN_ENTRY_ID);

    assertSecurityErrorResponse(refused, 400, "BAD_REQUEST", "GROUP_HEADER_MALFORMED");
    IdMsAuditRecord row = onlyRowFor(refused);
    assertThat(row.getGrantSource()).as("no lookup, so no grant source").isNull();
    assertThat(row.getDerivedRoles()).as("no lookup, so no derived roles").isNull();
    check(row).decision("DENY").reason("GROUP_HEADER_MALFORMED").group(null);
    assertRawValueNowhere(refused, GroupRawWire.KELVIN_IN_ENTRY_ID);
  }

  @Test
  @DisplayName("Wire, enforce: a create with the Kelvin header is refused and stores nothing")
  void aCreateWithTheKelvinHeaderStoresNothing() {
    long specifications = recordRepository.count();
    long outboxRows = outboxRepository.count();

    Reply reply = rawCreate(GroupRawWire.KELVIN_IN_ENTRY_ID, KEY_OF_KELVIN_GROUP);

    assertSecurityErrorResponse(reply, 400, "BAD_REQUEST", "GROUP_HEADER_MALFORMED");
    assertThat(recordRepository.count()).as("no specification is stored").isEqualTo(specifications);
    assertThat(outboxRepository.count()).as("no webhook outbox row").isEqualTo(outboxRows);
    check(onlyRowFor(reply))
        .result("FAILURE")
        .decision("DENY")
        .reason("GROUP_HEADER_MALFORMED")
        .group(null);
    assertRawValueNowhere(reply, GroupRawWire.KELVIN_IN_ENTRY_ID);
  }
}

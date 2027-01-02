package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert.GATEWAY_IDENTITY;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.support.PlatformRulesFixture;
import com.intentplatform.intentdefinitionms.functional.support.GatewayProbe;
import com.intentplatform.intentdefinitionms.functional.support.GatewaySpecificationProbe;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * No rules file (issue 1774, step 5; ID-AC-027, "given any other profile and no rules path, then
 * group checks are off for token calls and every gateway call is refused"; ID-AC-143; ID MS
 * Specification section 3.15, "Configuration"; decision D4 of the OpenSpec change: the refusal
 * follows the normal order). The application runs with no rules path and with the gateway identity
 * set. A gateway call without the header is {@code 403 GROUP_CONTEXT_REQUIRED}; with a well-formed
 * header it names a group the empty policy does not hold, so it is {@code 403
 * GROUP_NOT_AUTHORIZED}; a malformed header keeps its {@code 400}. A token call is served as under
 * group mode {@code off}.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "intent.security.gateway.identity=" + GATEWAY_IDENTITY)
@Import({GatewayProbe.Config.class, GatewaySpecificationProbe.Config.class})
class GatewayCallNoRulesFileFunctionalTest extends GroupFunctionalTestBase {

  private static Request gateway() {
    return Request.with(null)
        .header(XForwardedClientCert.HEADER, XForwardedClientCert.oneElement(GATEWAY_IDENTITY));
  }

  /** The same call on a read, a write and a list route, each with its own correlation id. */
  private List<Reply> everyRoute(Supplier<Request> request) {
    return List.of(
        get(GatewayProbe.READ, request.get()),
        post(GatewayProbe.WRITE, request.get()),
        get(GatewaySpecificationProbe.listPath("any"), request.get()));
  }

  @Test
  @DisplayName("No rules file: a gateway call without x-group-id is 403 GROUP_CONTEXT_REQUIRED")
  void noRulesFileRefusesAGatewayCallWithoutAHeader() {
    for (Reply reply : everyRoute(GatewayCallNoRulesFileFunctionalTest::gateway)) {
      assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_CONTEXT_REQUIRED");
    }
  }

  @Test
  @DisplayName("No rules file: every gateway call with a group is 403 GROUP_NOT_AUTHORIZED")
  void noRulesFileRefusesEveryGatewayCall() {
    for (String group :
        List.of(
            PlatformRulesFixture.ORDINARY_GROUP,
            PlatformRulesFixture.DEVOPS_GROUP,
            PlatformRulesFixture.PLATFORM_GROUP,
            "g1",
            "no-such-group")) {
      for (Reply reply : everyRoute(() -> gateway().group(group))) {
        assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
        assertThat(rowsFor(reply.correlationId())).as("one record").hasSize(1);
        IdMsAuditRecord row = rowsFor(reply.correlationId()).get(0);
        check(row).decision("DENY").reason("GROUP_NOT_AUTHORIZED").group(group).caller(group);
        assertThat(row.getPeerIdentity()).isEqualTo(GATEWAY_IDENTITY);
      }
    }
  }

  @Test
  @DisplayName("No rules file: a malformed x-group-id on a gateway call keeps its 400")
  void noRulesFileKeepsTheMalformedHeaderAnswer() {
    Reply reply = get(GatewayProbe.READ, gateway().group("-bad"));

    assertSecurityErrorResponse(reply, 400, "BAD_REQUEST", "GROUP_HEADER_MALFORMED");
  }

  @Test
  @DisplayName("Control: with no rules file a token call is served as under off, with no record")
  void aTokenCallIsServedAsUnderOff() {
    String token = GroupTestTokens.withRoles(List.of("busops"), "no-rules-caller");

    Reply noHeader = get(GatewayProbe.READ, Request.with(token));
    Reply anyGroup = get(GatewayProbe.READ, Request.with(token).group("no-such-group"));

    assertThat(noHeader.status()).as(noHeader.shortBody()).isEqualTo(200);
    assertThat(anyGroup.status()).isEqualTo(200);
    assertThat(rowsFor(noHeader.correlationId())).isEmpty();
    assertThat(rowsFor(anyGroup.correlationId())).isEmpty();
  }
}

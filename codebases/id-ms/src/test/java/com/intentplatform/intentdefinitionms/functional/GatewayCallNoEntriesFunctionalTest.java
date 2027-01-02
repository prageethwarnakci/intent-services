package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert.GATEWAY_IDENTITY;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.support.PlatformRulesFixture;
import com.intentplatform.intentdefinitionms.functional.support.GatewayProbe;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A rules file with no entries, in mode {@code off} (issue 1774, step 5; ID-AC-143, "given no rules
 * file or one with no entries, then every gateway call is refused"; decision D4 of the OpenSpec
 * change). The file is loaded through the start-up wiring. Every gateway call is refused by the
 * normal order, while a token call is served as under {@code off}. The other modes and both values
 * of {@code unconfiguredDefault} are in {@code GroupContextFilterGatewayCallTest}.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "intent.security.gateway.identity=" + GATEWAY_IDENTITY)
@Import(GatewayProbe.Config.class)
class GatewayCallNoEntriesFunctionalTest extends GroupFunctionalTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    try {
      Path directory = Files.createTempDirectory("gateway-no-entries-");
      directory.toFile().deleteOnExit();
      Path file = PlatformRulesFixture.writeNoEntriesTo(directory, "off");
      file.toFile().deleteOnExit();
      registry.add("intent.authorization.group.rules-path", file::toString);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Request gateway() {
    return Request.with(null)
        .header(XForwardedClientCert.HEADER, XForwardedClientCert.oneElement(GATEWAY_IDENTITY));
  }

  @Test
  @DisplayName("No entries: every gateway call is refused, 403 by the normal order")
  void aRulesFileWithNoEntriesRefusesEveryGatewayCall() {
    assertSecurityErrorResponse(
        get(GatewayProbe.READ, gateway()), 403, "FORBIDDEN", "GROUP_CONTEXT_REQUIRED");
    for (String group :
        List.of(PlatformRulesFixture.ORDINARY_GROUP, PlatformRulesFixture.PLATFORM_GROUP, "g1")) {
      assertSecurityErrorResponse(
          get(GatewayProbe.READ, gateway().group(group)), 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
      assertSecurityErrorResponse(
          post(GatewayProbe.WRITE, gateway().group(group)),
          403,
          "FORBIDDEN",
          "GROUP_NOT_AUTHORIZED");
    }
  }

  @Test
  @DisplayName("Control: with no entries a token call is served as under off")
  void aTokenCallIsServedAsUnderOff() {
    Reply reply =
        get(
            GatewayProbe.READ,
            Request.with(GroupTestTokens.withRoles(List.of("busops"), "no-entries-caller"))
                .group(PlatformRulesFixture.ORDINARY_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(rowsFor(reply.correlationId())).isEmpty();
  }
}

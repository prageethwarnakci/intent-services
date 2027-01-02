package com.intentplatform.intentdefinitionms.functional.support;

import static com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert.GATEWAY_IDENTITY;
import static com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert.OTHER_IDENTITY;

import com.intentplatform.intentdefinitionms.authorization.support.PlatformRulesFixture;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * The order of the checks of a gateway call, the same in every group mode (issue 1774, step 6;
 * ID-AC-113, "A gateway call has the group steps in every mode (ID-AC-143) and no token role step";
 * ID MS Specification section 3.15, "Evaluation order"). The routes are the test-only ones below
 * {@code /tmf-api/intentManagement/v5} ({@link GatewayProbe}, {@link GatewaySpecificationProbe});
 * the role rule of those routes is declared on them, as the private API's route table declares it
 * for the same operation. A subclass starts the application in one mode with the rules of {@link
 * PlatformRulesFixture}.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "intent.security.gateway.identity=" + GATEWAY_IDENTITY)
@Import({GatewayProbe.Config.class, GatewaySpecificationProbe.Config.class})
public abstract class GatewayCallOrderContract extends OrderOfChecksTestBase {

  /** Writes the rules of {@link PlatformRulesFixture} for {@code mode} and registers their path. */
  protected static void registerGatewayRules(DynamicPropertyRegistry registry, String mode) {
    try {
      Path directory = Files.createTempDirectory("gateway-order-" + mode + "-");
      directory.toFile().deleteOnExit();
      Path file = PlatformRulesFixture.writeTo(directory, mode);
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

  private static final String UNMEETABLE = "application/xml";
  private static final String TMF = "/tmf-api/intentManagement/v5";

  @Test
  @DisplayName("Gateway order: the group steps and no token role step, in every mode")
  void aGatewayCallHasTheGroupStepsAndNoTokenRoleStep() {
    Steps steps = new Steps();
    Seeded own = seedDraft(ORDINARY_KEY, markerName("gw-order"));
    Seeded hidden = seedDraft(uniqueKey("gw-hidden"), markerName("gw-order"));
    String unknownDraft = GatewaySpecificationProbe.BASE + "/draft/" + unknownRow().draftId();

    steps.expect(
        "413 before 401",
        post(GatewayProbe.WRITE, gateway().group(ORDINARY_GROUP).body(oversizedBody())),
        413,
        "PAYLOAD_TOO_LARGE");
    steps.expect(
        "401 before the group steps: a certificate of another peer, no token, no header",
        get(
            GatewayProbe.READ,
            Request.with(null)
                .header(
                    XForwardedClientCert.HEADER, XForwardedClientCert.oneElement(OTHER_IDENTITY))),
        401,
        null);
    steps.expect(
        "403 context before 406",
        post(GatewayProbe.WRITE, gateway().header("Accept", UNMEETABLE).body("{}")),
        403,
        "FORBIDDEN",
        "GROUP_CONTEXT_REQUIRED");
    steps.expect(
        "400 malformed before 406",
        post(GatewayProbe.WRITE, gateway().group("x").header("Accept", UNMEETABLE).body("{}")),
        400,
        "BAD_REQUEST",
        "GROUP_HEADER_MALFORMED");
    steps.expect(
        "403 platform group before 406",
        post(
            GatewayProbe.WRITE,
            gateway().group(PLATFORM_GROUP).header("Accept", UNMEETABLE).body("{}")),
        403,
        "FORBIDDEN",
        "GROUP_NOT_AUTHORIZED");
    steps.expect(
        "403 group with no entry before 406",
        post(
            GatewayProbe.WRITE,
            gateway().group("nogroup1").header("Accept", UNMEETABLE).body("{}")),
        403,
        "FORBIDDEN",
        "GROUP_NOT_AUTHORIZED");
    steps.expect(
        "403 entry role before the row is read",
        send(HttpMethod.DELETE, unknownDraft, gateway().group(ORDINARY_GROUP)),
        403,
        "FORBIDDEN",
        "INSUFFICIENT_ROLE");
    steps.expect(
        "403 create key before the validation of the body",
        post(
            GatewaySpecificationProbe.BASE,
            gateway()
                .group(ORDINARY_GROUP)
                .body("{\"specKey\": \"" + uniqueKey("gw-other") + "\"}")),
        403,
        "FORBIDDEN",
        "GROUP_NOT_AUTHORIZED");
    steps.expect(
        "404 stored key of a hidden row",
        get(
            GatewaySpecificationProbe.BASE + "/draft/" + hidden.draftId(),
            gateway().group(ORDINARY_GROUP)),
        404,
        "RESOURCE_NOT_FOUND");
    steps.served(
        "a row of the group's key is served",
        get(
            GatewaySpecificationProbe.BASE + "/draft/" + own.draftId(),
            gateway().group(ORDINARY_GROUP)),
        200);
    steps.expect(
        "406 after the group steps",
        post(
            GatewayProbe.WRITE,
            gateway().group(ORDINARY_GROUP).header("Accept", UNMEETABLE).body("{}")),
        406,
        "NOT_ACCEPTABLE");
    steps.expect(
        "a token in the Authorization header is not read: no token role step, no mismatch",
        get(
            GatewaySpecificationProbe.BASE + "/draft/" + own.draftId(),
            Request.with(GroupTestTokens.withRoles(List.of("busops", "devops"), PERSON))
                .header(
                    XForwardedClientCert.HEADER, XForwardedClientCert.oneElement(GATEWAY_IDENTITY))
                .group(ORDINARY_GROUP)),
        200,
        null);
    steps.expect(
        "a token's role does not give the entry's missing role",
        send(
            HttpMethod.DELETE,
            unknownDraft,
            Request.with(devopsPersonToken())
                .header(
                    XForwardedClientCert.HEADER, XForwardedClientCert.oneElement(GATEWAY_IDENTITY))
                .group(ORDINARY_GROUP)),
        403,
        "FORBIDDEN",
        "INSUFFICIENT_ROLE");
    steps.expect(
        "an unknown route passes authentication and the group steps first: no header",
        get(TMF + "/nothing-here", gateway()),
        403,
        "FORBIDDEN",
        "GROUP_CONTEXT_REQUIRED");
    steps.expect(
        "an unknown route, a valid group",
        get(TMF + "/nothing-here", gateway().group(ORDINARY_GROUP)),
        404,
        "RESOURCE_NOT_FOUND");
    steps.verify();
  }
}

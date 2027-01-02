package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert.GATEWAY_IDENTITY;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.support.PlatformRulesFixture;
import com.intentplatform.intentdefinitionms.functional.support.AuditRowReader;
import com.intentplatform.intentdefinitionms.functional.support.AuditRowReader.Row;
import com.intentplatform.intentdefinitionms.functional.support.GatewayProbe;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * ID-AC-011 and ID-AC-122 (a) on a gateway call (ID MS Design Brief section 7.7, {@code
 * derivedRoles}, {@code grantSource}, {@code callerIdentity}, {@code peerIdentity} and {@code
 * tokenRoles}): a gateway call whose group has no entry, or that names a platform group, ends the
 * group check before it resolves roles, so its record holds no derived roles and no grant source;
 * its caller is the group id in lower case, its peer the gateway identity and it has no token
 * roles. The application runs under {@code enforce} with the rules of {@link PlatformRulesFixture}
 * and the test-only gateway probe routes.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"intent.security.gateway.identity=" + GATEWAY_IDENTITY})
@Import(GatewayProbe.Config.class)
class AuditRolesGatewayCallFunctionalTest extends GroupFunctionalTestBase {

  /** An expectation that names the exact policy version of the running rules file. */
  private static AuditRowReader.Expect expect(String operation) {
    return AuditRowReader.expect(operation).decidedUnder(PlatformRulesFixture.sha256("enforce"));
  }

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    try {
      Path directory = Files.createTempDirectory("audit-roles-gateway-");
      directory.toFile().deleteOnExit();
      Path file = PlatformRulesFixture.writeTo(directory, "enforce");
      file.toFile().deleteOnExit();
      registry.add("intent.authorization.group.rules-path", file::toString);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Autowired private JdbcTemplate jdbc;

  private static Request gatewayOf(String group) {
    return Request.with(null)
        .header(XForwardedClientCert.HEADER, XForwardedClientCert.oneElement(GATEWAY_IDENTITY))
        .group(group);
  }

  @Test
  @DisplayName(
      "ID-AC-011: derived roles and grant source are null on a gateway call whose group has no entry or is a platform group")
  void derivedRolesAndGrantSourceAreNullOnAGatewayCallThatEndsEarly() {
    for (String group : List.of(UNCONFIGURED_GROUP, PlatformRulesFixture.PLATFORM_GROUP)) {
      Reply refused = get(GatewayProbe.READ, gatewayOf(group));

      assertSecurityErrorResponse(refused, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
      Row row = new AuditRowReader(jdbc).onlyOfCorrelation(refused.correlationId());
      assertThat(row.operation()).as("a request on the probe route").startsWith("GET ");
      expect(row.operation())
          .caller(group)
          .result("FAILURE", "GROUP_NOT_AUTHORIZED")
          .group(group, null, null, GATEWAY_IDENTITY)
          .decision("DENY", null)
          .matches(row);
    }
  }
}

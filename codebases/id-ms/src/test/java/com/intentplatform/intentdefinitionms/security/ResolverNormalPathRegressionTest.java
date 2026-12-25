package com.intentplatform.intentdefinitionms.security;

import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.PROTECTED_ROUTE;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.assertGovernedUnauthorized;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.intentplatform.intentdefinitionms.functional.support.ServiceTestTokens;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.web.CorrelationIdFilter;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * A bearer token with no {@code iss}, or with an {@code iss} that is not a string, is a governed
 * {@code 401} (OpenSpec change {@code kms-signed-service-jwt}, slice S1). Before the slice the
 * normal decoder itself refused such a token, while it read the claims or checked the issuer. Since
 * the slice the resource server picks the decoder by {@code iss} through the issuer-based
 * authentication manager resolver, which refuses a token it cannot read an issuer from before any
 * decoder runs. Who refuses it has moved; the answer has not: the same status, challenge, governed
 * headers and error body, and the same authentication-failure audit record, as every other
 * authentication failure.
 *
 * <p>Every refusal is paired with a control. The control is a normal token, the configured issuer
 * and audience and a usable subject, that is accepted; the refused token is that same token with
 * exactly one defect in {@code iss}. A refusal alone would also pass for a service that refuses
 * every token.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(SecurityConfigTest.PrivateController.class)
class ResolverNormalPathRegressionTest {

  private static final String NORMAL_ISSUER = "https://example-oex.test";
  private static final String AUTHENTICATION_REQUIRED = "AUTHENTICATION_REQUIRED";

  @Autowired private MockMvc mockMvc;
  @Autowired private IntentSecurityProperties securityProperties;
  @Autowired private IdMsAuditRepository auditRepository;

  /**
   * A normal token: the configured issuer and the configured normal audience, the role {@code
   * busops}, {@code iat} and {@code exp} one hour apart, and a usable {@code sub}. {@code
   * forService} only supplies the claims that the two overrides leave alone.
   */
  private ServiceTestTokens.Builder normalToken() {
    return ServiceTestTokens.forService("functional-tester")
        .issuer(NORMAL_ISSUER)
        .audience(securityProperties.audience());
  }

  /** Calls the protected route with a correlation id, which the audit record carries. */
  private ResultActions callWith(String token, String correlationId) throws Exception {
    return mockMvc.perform(
        get(PROTECTED_ROUTE)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
            .header(CorrelationIdFilter.HEADER_NAME, correlationId));
  }

  private List<IdMsAuditRecord> authenticationFailuresFor(String correlationId) {
    return auditRepository.findAll().stream()
        .filter(record -> correlationId.equals(record.getCorrelationId()))
        .filter(record -> "FAILURE".equals(record.getResult()))
        .filter(record -> AUTHENTICATION_REQUIRED.equals(record.getReasonCode()))
        .toList();
  }

  /**
   * The control is accepted and leaves no failure record; then the same token with the one defect
   * is a governed 401 and leaves exactly one authentication-failure record under its own
   * correlation id.
   */
  private void assertRefusedBecauseOf(UnaryOperator<ServiceTestTokens.Builder> defect)
      throws Exception {
    String controlId = "resolver-control-" + UUID.randomUUID();
    callWith(normalToken().build(), controlId).andExpect(status().isOk());
    assertThat(authenticationFailuresFor(controlId)).isEmpty();

    String refusedId = "resolver-refused-" + UUID.randomUUID();
    ResultActions refused = callWith(defect.apply(normalToken()).build(), refusedId);

    assertGovernedUnauthorized(refused);
    // The audit lookup is by this id, so the response must carry the id that the request sent.
    refused.andExpect(header().string(CorrelationIdFilter.HEADER_NAME, refusedId));
    assertThat(authenticationFailuresFor(refusedId))
        .as("one FAILURE AUTHENTICATION_REQUIRED audit record for the refused request")
        .hasSize(1);
  }

  @Test
  @DisplayName("Normal token: the configured issuer is accepted, with no challenge")
  void aNormalTokenWithTheConfiguredIssuerIsAccepted() throws Exception {
    callWith(normalToken().build(), "resolver-accepted-" + UUID.randomUUID())
        .andExpect(status().isOk())
        .andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE));
  }

  @Test
  @DisplayName("Normal token: a token with no iss is a governed 401 and an audited failure")
  void aNormalTokenWithoutAnIssuerIsRefused() throws Exception {
    assertRefusedBecauseOf(ServiceTestTokens.Builder::withoutIssuer);
  }

  @Test
  @DisplayName("Normal token: an iss that is a number is a governed 401 and an audited failure")
  void aNormalTokenWhoseIssuerIsANumberIsRefused() throws Exception {
    assertRefusedBecauseOf(token -> token.rawIssuer(12345));
  }
}

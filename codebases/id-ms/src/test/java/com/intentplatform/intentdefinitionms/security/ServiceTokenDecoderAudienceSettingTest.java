package com.intentplatform.intentdefinitionms.security;

import static com.intentplatform.intentdefinitionms.functional.support.ServiceTestTokens.SERVICE_AUDIENCE;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.assertAccepted;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.assertGovernedUnauthorized;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.callWith;

import com.intentplatform.intentdefinitionms.functional.support.ListedServiceIssuerNames;
import com.intentplatform.intentdefinitionms.functional.support.ServiceTestTokens;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The audience of a service token is the service decoder's own setting (OpenSpec change {@code
 * kms-signed-service-jwt}, slice S1, tasks 2.8 and 2.9; ID-AC-042): {@code
 * intent.security.service-jwt.audience}, environment variable {@code
 * INTENT_SECURITY_SERVICE_JWT_AUDIENCE}. {@code ServiceTokenDecoderTest} runs with the setting
 * unset, where the audience is {@code id-ms}; this test sets it to another value, so a decoder that
 * wrote {@code id-ms} into its code, or read {@code intent.security.audience} instead, is caught.
 */
@SpringBootTest(
    properties =
        "intent.security.service-jwt.audience="
            + ServiceTokenDecoderAudienceSettingTest.CONFIGURED_AUDIENCE)
@AutoConfigureMockMvc
@Import({SecurityConfigTest.PrivateController.class, ListedServiceIssuerNames.Config.class})
class ServiceTokenDecoderAudienceSettingTest {

  static final String CONFIGURED_AUDIENCE = "id-ms-from-the-setting";

  @Autowired private MockMvc mockMvc;
  @Autowired private IntentSecurityProperties securityProperties;

  private static ServiceTestTokens.Builder listedService() {
    return ServiceTestTokens.forService(ListedServiceIssuerNames.LISTED_SERVICE);
  }

  /** The control, a token for the configured audience, then the same token with another one. */
  private void assertRefusedBecauseOf(UnaryOperator<ServiceTestTokens.Builder> defect)
      throws Exception {
    assertAccepted(mockMvc, listedService().audience(CONFIGURED_AUDIENCE).build());
    assertGovernedUnauthorized(callWith(mockMvc, defect.apply(listedService()).build()));
  }

  @Test
  @DisplayName("Audience setting: a service token for the configured audience is accepted")
  void aTokenForTheConfiguredAudienceIsAccepted() throws Exception {
    assertAccepted(mockMvc, listedService().audience(CONFIGURED_AUDIENCE).build());
  }

  @Test
  @DisplayName("Audience setting: the default audience id-ms is 401 once the setting changes it")
  void theDefaultAudienceIsRefusedOnceTheSettingChangesIt() throws Exception {
    assertRefusedBecauseOf(token -> token.audience(SERVICE_AUDIENCE));
  }

  @Test
  @DisplayName("Audience setting: the audience of the normal decoder is still 401 for a service")
  void theNormalAudienceIsStillRefusedForAServiceToken() throws Exception {
    assertRefusedBecauseOf(token -> token.audience(securityProperties.audience()));
  }
}

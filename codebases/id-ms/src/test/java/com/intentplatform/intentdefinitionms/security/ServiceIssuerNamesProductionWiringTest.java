package com.intentplatform.intentdefinitionms.security;

import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.assertAccepted;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.assertGovernedUnauthorized;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.callWith;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.ServiceTestTokens;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The production seam, with no test seam imported (OpenSpec change {@code kms-signed-service-jwt},
 * slice S1, task 2.9). The listed names come from the {@code peerIdentities} of the loaded platform
 * entries. With no rules file, as here, the policy holds no entry, so no name is listed and every
 * token goes to the normal decoder: the slice changes nothing in production until a rules file with
 * a platform entry is mounted.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(SecurityConfigTest.PrivateController.class)
class ServiceIssuerNamesProductionWiringTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private ServiceIssuerNames serviceIssuerNames;
  @Autowired private GroupPolicy policy;

  @Test
  @DisplayName("Production seam: with no rules file the names come from the policy and are empty")
  void withNoRulesFileTheNamesComeFromThePolicyAndAreEmpty() {
    assertThat(policy.mode()).as("no rules file is configured").isEqualTo(GroupPolicy.Mode.OFF);
    assertThat(serviceIssuerNames).isInstanceOf(PolicyServiceIssuerNames.class);
    assertThat(serviceIssuerNames.names()).isEmpty();
  }

  @Test
  @DisplayName(
      "Production seam: a service-shaped token is 401 as today, a normal token is accepted")
  void aServiceShapedTokenGoesToTheNormalDecoderAndIsRefused() throws Exception {
    assertAccepted(mockMvc, FunctionalTestJwtSupport.busopsToken());

    assertGovernedUnauthorized(callWith(mockMvc, ServiceTestTokens.forService("ic-ms").build()));
  }
}

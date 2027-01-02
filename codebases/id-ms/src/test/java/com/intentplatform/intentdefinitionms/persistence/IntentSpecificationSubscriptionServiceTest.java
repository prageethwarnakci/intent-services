package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.config.HubDeliveryProperties;
import com.intentplatform.intentdefinitionms.error.ServiceException;
import java.net.InetAddress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

@ExtendWith(MockitoExtension.class)
class IntentSpecificationSubscriptionServiceTest {

  @Mock private IntentSpecificationSubscriptionRepository repository;

  @Mock private IdMsAuditService auditService;

  private final ObjectMapper objectMapper = new ObjectMapper();

  @BeforeEach
  void authenticateCaller() {
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken("service-test-caller", "ignored"));
  }

  @AfterEach
  void clearCaller() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void createSubscriptionRejectsDnsHostThatResolvesToLoopback() {
    IntentSpecificationSubscriptionService service =
        new IntentSpecificationSubscriptionService(
            repository,
            auditService,
            objectMapper,
            new CallbackUrlValidator(
                new HubDeliveryProperties(false, false, ""),
                hostname -> new InetAddress[] {InetAddress.getByName("127.0.0.1")}));
    ObjectNode request =
        objectMapper
            .createObjectNode()
            .put("callback", "https://callback.example.test/intent-events")
            .put("@type", "EventSubscription");

    assertThatThrownBy(() -> service.createSubscription(request))
        .isInstanceOf(ServiceException.class)
        .hasMessageContaining("allowed subscriber HTTPS URL");
  }
}

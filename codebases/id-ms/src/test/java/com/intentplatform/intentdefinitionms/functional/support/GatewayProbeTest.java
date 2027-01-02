package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

@SpringBootTest
@Import(GatewayProbe.Config.class)
class GatewayProbeTest {

  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  private RequestMappingHandlerMapping handlerMapping;

  @Test
  void theProbeRoutesAreMappedBelowTheGatewayPrefix() {
    Set<String> patterns =
        handlerMapping.getHandlerMethods().keySet().stream()
            .flatMap(info -> info.getPathPatternsCondition().getPatternValues().stream())
            .collect(Collectors.toSet());

    assertThat(patterns).contains(GatewayProbe.READ, GatewayProbe.WRITE);
    assertThat(GatewayProbe.READ).startsWith("/tmf-api/intentManagement/v5/");
  }
}

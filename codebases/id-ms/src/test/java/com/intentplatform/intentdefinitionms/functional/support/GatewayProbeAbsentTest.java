package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** A context that does not import the probe configuration serves no probe route. */
@SpringBootTest
class GatewayProbeAbsentTest {

  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  private RequestMappingHandlerMapping handlerMapping;

  @Test
  void aContextWithoutTheProbeConfigurationHasNoProbeRoute() {
    var patterns =
        handlerMapping.getHandlerMethods().keySet().stream()
            .flatMap(info -> info.getPathPatternsCondition().getPatternValues().stream())
            .collect(Collectors.toSet());

    assertThat(patterns).noneMatch(pattern -> pattern.startsWith("/tmf-api/"));
  }
}

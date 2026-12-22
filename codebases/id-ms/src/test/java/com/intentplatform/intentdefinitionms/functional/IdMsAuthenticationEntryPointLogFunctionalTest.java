package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;

/**
 * Real-HTTP coverage of the warning line of an authentication failure (design brief section 27.4;
 * OpenSpec change {@code id-ms-log-uri-hygiene}): an unauthenticated request with a very long path
 * goes through the servlet container and the whole filter chain to {@code
 * IdMsAuthenticationEntryPoint}, and the line holds the first 128 characters of the path and no
 * more. The cases with control characters are in {@code IdMsAuthenticationEntryPointLogTest},
 * because the container and the request firewall do not let such a path through.
 */
class IdMsAuthenticationEntryPointLogFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  @Test
  void anUnauthenticatedRequestWithALongPathIsLoggedWithTheFirst128CharactersOfIt() {
    StringBuilder builder = new StringBuilder(SPEC_BASE).append('/');
    for (int i = 0; builder.length() < 1000; i++) {
      builder.append((char) ('a' + i % 26));
    }
    String path = builder.toString();

    try (GroupLogCapture logs = new GroupLogCapture()) {
      ResponseEntity<String> response = restTemplate.getForEntity(url(path), String.class);

      assertThat(response.getStatusCode().value()).isEqualTo(401);
      assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
      List<ILoggingEvent> warnings = logs.events("IdMsAuthenticationEntryPoint", Level.WARN);
      assertThat(warnings).hasSize(1);
      assertThat(warnings.get(0).getFormattedMessage())
          .startsWith("Authentication failed for GET " + path.substring(0, 128) + ": ");
    }
  }
}

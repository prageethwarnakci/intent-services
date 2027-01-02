package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

/**
 * Edge cases of the production datasource URL guard (OpenSpec change {@code
 * cache-refresh-at-lifecycle}, task 2.4; ADR-020), called directly with a mock environment: how the
 * query string is parsed, and that the message never carries the URL.
 */
class ProdDatasourceUrlGuardEdgeCasesTest {

  private static void check(String url) {
    MockEnvironment environment = new MockEnvironment();
    if (url != null) {
      environment.setProperty("spring.datasource.url", url);
    }
    new ProdDatasourceUrlGuard(environment).afterPropertiesSet();
  }

  @Test
  @DisplayName("ADR-020: no datasource URL at all is accepted")
  void noUrlIsAccepted() {
    assertThatCode(() -> check(null)).doesNotThrowAnyException();
  }

  @Test
  @DisplayName("ADR-020: a URL without a query string is accepted")
  void aUrlWithoutAQueryStringIsAccepted() {
    assertThatCode(() -> check("jdbc:postgresql://db.internal:5432/icms"))
        .doesNotThrowAnyException();
  }

  @Test
  @DisplayName("ADR-020: a TLS parameter right after the question mark is rejected")
  void aTlsParameterAsTheFirstParameterIsRejected() {
    assertThatThrownBy(() -> check("jdbc:postgresql://db/icms?sslmode=disable"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("sslmode");
  }

  @Test
  @DisplayName(
      "ADR-020: a TLS parameter after other parameters, even one holding a '?', is rejected")
  void aTlsParameterAfterAValueWithAQuestionMarkIsRejected() {
    assertThatThrownBy(() -> check("jdbc:postgresql://db/icms?application=a?b&sslmode=disable"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("sslmode");
  }

  @Test
  @DisplayName("ADR-020: a TLS parameter with no value is rejected")
  void aTlsParameterWithoutAValueIsRejected() {
    assertThatThrownBy(() -> check("jdbc:postgresql://db/icms?user=icms&ssl"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ssl");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "jdbc:postgresql://db/icms?application=sslmode",
        "jdbc:postgresql://db/icms?sslmodex=1",
        "jdbc:postgresql://db/icms?mysslmode=1",
        "jdbc:postgresql://db/icms?sslcert=/x&sslkey=/y",
        "jdbc:postgresql://db/icms?user=icms&"
      })
  @DisplayName("ADR-020: names that only resemble a TLS parameter are accepted")
  void lookAlikeNamesAreAccepted(String url) {
    assertThatCode(() -> check(url)).doesNotThrowAnyException();
  }

  @Test
  @DisplayName("ADR-020: the message names the parameter and carries nothing else of the URL")
  void theMessageNeverCarriesTheUrl() {
    String url = "jdbc:postgresql://icms:s3cret@db.internal/icms?password=s3cret&sslmode=disable";

    assertThatThrownBy(() -> check(url))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(
            failure ->
                assertThat(failure.getMessage())
                    .contains("'sslmode'")
                    .doesNotContain("s3cret")
                    .doesNotContain("db.internal")
                    .doesNotContain("jdbc:"));
  }
}

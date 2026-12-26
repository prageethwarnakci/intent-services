package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

/**
 * ID-AC-071: the address test judges against {@code intent.expression-schema.project-url}. The
 * configured host does not resolve, so an activation that succeeds cannot have needed a fetch.
 */
@TestPropertySource(
    properties = "intent.expression-schema.project-url=https://schemas.invalid/group/schemas")
class ExpressionSchemaProjectUrlFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  @ParameterizedTest(name = "{0} gives {1}")
  @CsvSource({
    "https://schemas.invalid/group/schemas, 200",
    "https://git.example.com/example/group/ime/intents/intent-definition-schemas, 422"
  })
  void activationUsesTheConfiguredProjectUrl(String projectUrl, int expectedStatus) {
    String body =
        """
        {
          "specKey": "expression-project-url-%d",
          "name": "Expression Project Url",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {
            "expressionLanguage": "JSON-LD",
            "iri": "%s/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
          },
          "targetEntitySchema": {"@schemaLocation": "https://ime.example.com/schema.json"}%s
        }
        """;
    ResponseEntity<String> created =
        restTemplate.exchange(
            url(SPEC_BASE),
            HttpMethod.POST,
            withAuth(
                FunctionalTestJwtSupport.devopsToken(),
                body.formatted(expectedStatus, projectUrl, "")),
            String.class);
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);

    ResponseEntity<String> activated =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + readTree(created.getBody()).path("draftId").asText()),
            HttpMethod.PUT,
            withAuthAndIfMatch(
                FunctionalTestJwtSupport.devopsToken(),
                created.getHeaders().getETag(),
                body.formatted(expectedStatus, projectUrl, ", \"lifecycleStatus\": \"ACTIVE\"")),
            String.class);

    assertThat(activated.getStatusCode().value()).as(activated.getBody()).isEqualTo(expectedStatus);
  }
}

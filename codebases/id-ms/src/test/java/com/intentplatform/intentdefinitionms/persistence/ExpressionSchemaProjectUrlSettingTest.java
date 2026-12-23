package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The deployed application reads the project URL from its environment, with the real default. */
class ExpressionSchemaProjectUrlSettingTest {

  @Test
  void mainApplicationYamlBindsTheProjectUrlToItsEnvironmentVariable() {
    assertThat(
            MainApplicationYaml.binder()
                .bind("intent.expression-schema.project-url", String.class)
                .orElse(null))
        .isEqualTo(
            "${INTENT_EXPRESSION_SCHEMA_PROJECT_URL:"
                + "https://git.example.com/example/group/ime/intents/"
                + "intent-definition-schemas}");
  }
}

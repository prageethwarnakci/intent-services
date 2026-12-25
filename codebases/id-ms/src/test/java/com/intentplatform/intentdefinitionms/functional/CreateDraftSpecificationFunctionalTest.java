package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * Functional coverage for {@code POST /intentManagement/v5/intentSpecification} over real HTTP.
 * Mirrors the manual procedure in {@code sdd/validation/phase2-slice-02-review-checklist.md}.
 */
class CreateDraftSpecificationFunctionalTest extends FunctionalTestBase {

  private static final String CREATE_URL = "/intentManagement/v5/intentSpecification";

  @Test
  void busopsCallerCreatesDraftSuccessfully() {
    HttpEntity<String> request =
        withAuth(
            FunctionalTestJwtSupport.busopsToken(),
            """
            {
              "specKey": "functional-create-busops",
              "name": "Functional Create Busops"
            }
            """);

    ResponseEntity<String> response =
        restTemplate.exchange(url(CREATE_URL), HttpMethod.POST, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(response.getHeaders().getLocation()).isNotNull();
    assertThat(response.getHeaders().getETag()).isNotBlank();
    assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    assertThat(response.getBody()).contains("\"specKey\":\"functional-create-busops\"");
  }

  @Test
  void devopsCallerCreatesDraftSuccessfully() {
    HttpEntity<String> request =
        withAuth(
            FunctionalTestJwtSupport.devopsToken(),
            """
            {
              "specKey": "functional-create-devops",
              "name": "Functional Create Devops"
            }
            """);

    ResponseEntity<String> response =
        restTemplate.exchange(url(CREATE_URL), HttpMethod.POST, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
  }

  @Test
  void callerWithoutBusopsOrDevopsIsRejected() {
    HttpEntity<String> request =
        withAuth(
            FunctionalTestJwtSupport.negativeToken(),
            """
            {
              "specKey": "functional-create-negative",
              "name": "Functional Create Negative"
            }
            """);

    ResponseEntity<String> response =
        restTemplate.exchange(url(CREATE_URL), HttpMethod.POST, request, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void invalidGovernedPayloadIsRejectedWith422() {
    HttpEntity<String> request =
        withAuth(
            FunctionalTestJwtSupport.busopsToken(),
            """
            {
              "specKey": "functional-create-invalid",
              "name": "Invalid Payload",
              "targetEntitySchema": {
                "@schemaLocation": "https://ime.example.com/schema.json",
                "schemaHash": "sha256:REPLACE_WITH_PUBLISHED_SCHEMA_HASH"
              },
              "intentBehaviour": {
                "category": "BROKEN"
              }
            }
            """);

    ResponseEntity<String> response =
        restTemplate.exchange(url(CREATE_URL), HttpMethod.POST, request, String.class);

    // Spring Framework 7 renamed this HttpStatus constant (422's reason phrase text changed from
    // "Unprocessable Entity" to "Unprocessable Content"); the deprecated UNPROCESSABLE_ENTITY
    // constant is now a distinct enum value that no longer equals what the server actually
    // returns. The wire status code (422) and response body are unchanged.
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
    assertThat(response.getBody()).contains("\"reason\":\"VALIDATION_FAILED\"");
  }
}

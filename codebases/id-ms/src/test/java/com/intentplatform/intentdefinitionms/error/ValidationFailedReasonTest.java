package com.intentplatform.intentdefinitionms.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.intentplatform.intentdefinitionms.persistence.IdMsAuditService;
import com.intentplatform.intentdefinitionms.persistence.IdMsMetricsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * A {@code 422 VALIDATION_FAILED} refusal that carries its reason (ID MS Specification section 4.5;
 * ID-AC-002, ID-AC-024). The code stays {@code VALIDATION_FAILED}; the reason says which rule
 * failed. A refusal built with a message only keeps the reason {@code VALIDATION_FAILED}, so every
 * existing caller answers as before.
 */
class ValidationFailedReasonTest {

  private IdMsAuditService audit;
  private IdMsMetricsService metrics;
  private GlobalExceptionHandler handler;

  @BeforeEach
  void setUp() {
    audit = mock(IdMsAuditService.class);
    metrics = mock(IdMsMetricsService.class);
    handler = new GlobalExceptionHandler(audit, metrics);
  }

  @Test
  @DisplayName("A refusal with a reason answers 422 VALIDATION_FAILED with that reason")
  void aRefusalWithAReasonCarriesIt() {
    ValidationFailedException refusal =
        new ValidationFailedException("VERSION_INVALID", "The version is not v<M>.<m>.<p>.");
    MockHttpServletRequest request = new MockHttpServletRequest();

    ResponseEntity<ApiErrorResponse> response = handler.handleValidationFailed(refusal, request);

    assertThat(refusal.getReason()).isEqualTo("VERSION_INVALID");
    assertThat(refusal.getMessage()).isEqualTo("The version is not v<M>.<m>.<p>.");
    assertThat(response.getStatusCode().value()).isEqualTo(422);
    assertThat(response.getBody().code()).isEqualTo("VALIDATION_FAILED");
    assertThat(response.getBody().reason()).isEqualTo("VERSION_INVALID");
    assertThat(response.getBody().message()).isEqualTo("The version is not v<M>.<m>.<p>.");
    verify(audit).recordFailure(request, "VERSION_INVALID");
    verify(metrics).recordValidationFailure();
  }

  @Test
  @DisplayName("A refusal with a message only keeps the reason VALIDATION_FAILED")
  void aRefusalWithAMessageOnlyKeepsTheDefaultReason() {
    ValidationFailedException refusal = new ValidationFailedException("a field is wrong");
    MockHttpServletRequest request = new MockHttpServletRequest();

    ResponseEntity<ApiErrorResponse> response = handler.handleValidationFailed(refusal, request);

    assertThat(refusal.getReason()).isEqualTo("VALIDATION_FAILED");
    assertThat(response.getStatusCode().value()).isEqualTo(422);
    assertThat(response.getBody().code()).isEqualTo("VALIDATION_FAILED");
    assertThat(response.getBody().reason()).isEqualTo("VALIDATION_FAILED");
    assertThat(response.getBody().message()).isEqualTo("a field is wrong");
    verify(audit).recordFailure(request, "VALIDATION_FAILED");
  }
}

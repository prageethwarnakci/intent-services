package com.intentplatform.intentcontrollerms.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.client.ActiveSpecificationLookupResult;
import com.intentplatform.intentcontrollerms.client.IdMsSpecificationLookupClient;
import com.intentplatform.intentcontrollerms.client.IdMsSpecificationLookupUnavailableException;
import com.intentplatform.intentcontrollerms.client.IdMsSpecificationNotFoundException;
import com.intentplatform.intentcontrollerms.error.ValidationFailedException;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Shared admission-time validation for any operation that can submit a runtime Intent for admission
 * (create via POST, or submit-on-update via PUT/PATCH while Draft), per
 * ic-ms/ic_ms_specification.md sections 2.3 and 20.
 */
@Component
public class IntentAdmissionValidator {

  private final IdMsSpecificationLookupClient idMsSpecificationLookupClient;

  public IntentAdmissionValidator(IdMsSpecificationLookupClient idMsSpecificationLookupClient) {
    this.idMsSpecificationLookupClient = idMsSpecificationLookupClient;
  }

  public void validateRequiredFields(ObjectNode request) {
    String intentSpecificationId = request.path("intentSpecification").path("id").asText(null);
    if (intentSpecificationId == null || intentSpecificationId.isBlank()) {
      throw new ValidationFailedException(
          "INTENT_SPECIFICATION_ID_REQUIRED",
          "Submitted runtime Intent admission requires intentSpecification.id to identify the"
              + " intended active runtime validation contract.");
    }
    String expressionIri = request.path("expression").path("iri").asText(null);
    if (expressionIri == null || expressionIri.isBlank()) {
      throw new ValidationFailedException(
          "EXPRESSION_IRI_REQUIRED",
          "Runtime Intent create/update requests must include expression.iri so IC MS can"
              + " resolve the applicable expression contract for runtime validation.");
    }

    // CR-014: IC MS performs schema and request-shape validation against the active
    // IntentSpecification (design brief section on IC MS responsibilities); it deliberately does
    // not perform semantic validation (that's II MS's job -- what the target/constraint/preference
    // *values* mean). Requiring expressionValue.context to be present and a JSON object is
    // request-shape validation, not semantic validation: without it, a missing or malformed
    // context was silently accepted here and forwarded as-is into IntentValidatedEvent, which
    // IntentEventPublisher copies verbatim (see its javadoc) rather than defensively re-validating.
    JsonNode expressionValue = request.path("expression").path("expressionValue");
    if (!expressionValue.isObject()) {
      throw new ValidationFailedException(
          "EXPRESSION_VALUE_REQUIRED",
          "Runtime Intent create/update requests must include expression.expressionValue as a"
              + " JSON object.");
    }
    if (!expressionValue.path("context").isObject()) {
      throw new ValidationFailedException(
          "EXPRESSION_CONTEXT_REQUIRED",
          "Runtime Intent create/update requests must include expression.expressionValue.context"
              + " as a JSON object so IC MS can forward a well-formed runtime expression for"
              + " semantic validation.");
    }
  }

  public ActiveSpecificationLookupResult resolveAndValidateActiveSpecification(ObjectNode request) {
    String intentSpecificationId = request.path("intentSpecification").path("id").asText();
    String expressionIri = request.path("expression").path("iri").asText();

    ActiveSpecificationLookupResult specification;
    try {
      specification =
          idMsSpecificationLookupClient.lookupActiveSpecification(intentSpecificationId);
    } catch (IdMsSpecificationNotFoundException notFound) {
      throw new ValidationFailedException(
          "INTENT_SPECIFICATION_NOT_ACTIVE",
          "Referenced IntentSpecification "
              + intentSpecificationId
              + " does not exist or is not ACTIVE.");
    }

    if (!specification.isActive()) {
      throw new ValidationFailedException(
          "INTENT_SPECIFICATION_NOT_ACTIVE",
          "Referenced IntentSpecification "
              + intentSpecificationId
              + " version "
              + specification.version()
              + " is not ACTIVE.");
    }

    // Per ic-ms/ic_ms_specification.md section 2.3, this consistency check is unconditional: a
    // specification with no expressionSpecification.iri of its own must not silently accept any
    // caller-supplied expression.iri.
    if (!Objects.equals(specification.expressionSpecificationIri(), expressionIri)) {
      throw new ValidationFailedException(
          "EXPRESSION_IRI_MISMATCH",
          "Supplied expression.iri "
              + expressionIri
              + " does not match the resolved specification's expressionSpecification.iri "
              + specification.expressionSpecificationIri()
              + ".");
    }

    // Defence in depth: the lookup client already fails closed on a versionless ACTIVE result.
    if (specification.version() == null || specification.version().isBlank()) {
      throw new IdMsSpecificationLookupUnavailableException(
          "Intent creation or update cannot be accepted because the ACTIVE IntentSpecification"
              + " has no version.",
          null);
    }

    return specification;
  }
}

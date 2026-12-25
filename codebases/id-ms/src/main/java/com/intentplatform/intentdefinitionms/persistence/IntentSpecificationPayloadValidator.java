package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.config.ExpressionSchemaProperties;
import com.intentplatform.intentdefinitionms.error.ValidationFailedException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class IntentSpecificationPayloadValidator {

  private static final Pattern SHA256_PATTERN = Pattern.compile("^sha256:[0-9a-fA-F]+$");
  private static final Set<String> INTENT_BEHAVIOUR_CATEGORY =
      Set.of("REALTIME", "BATCH", "OPTIMISATION", "ASSURANCE");
  private static final Set<String> INTENT_BEHAVIOUR_CONSTRAINT_MODE = Set.of("STRICT", "FLEXIBLE");
  private static final Set<String> INTENT_BEHAVIOUR_OBJECTIVE_TYPE =
      Set.of("SLA", "COST", "ENERGY", "BALANCED");
  private static final Set<String> INTENT_BEHAVIOUR_FULFILMENT_MODE =
      Set.of("IMMEDIATE", "LONGRUNNING", "CONTINUOUS");
  private static final Set<String> INTENT_LAYER_VALUES = Set.of("BUSINESS", "SERVICE", "RESOURCE");
  private static final Set<String> PATCH_MATERIAL_FIELDS =
      Set.of(
          "specCharacteristic",
          "expressionSpecification",
          "targetEntitySchema",
          "intentBehaviour",
          "intentLayer");
  private static final Set<String> PATCH_ALLOWED_FIELDS =
      Set.of("name", "description", "isBundle", "validFor", "relatedParty", "lifecycleStatus");

  private final Clock clock;
  private final ExpressionSchemaAddress expressionSchemaAddress;

  /** The system clock and the default schemas project URL. */
  public IntentSpecificationPayloadValidator() {
    this(Clock.systemUTC());
  }

  /** Judges "now" against the supplied clock so the {@code validFor} end rule is testable. */
  public IntentSpecificationPayloadValidator(Clock clock) {
    this(clock, new ExpressionSchemaProperties(null));
  }

  /** The system clock and the configured schemas project; the service runs with this one. */
  @Autowired
  public IntentSpecificationPayloadValidator(ExpressionSchemaProperties expressionSchema) {
    this(Clock.systemUTC(), expressionSchema);
  }

  private IntentSpecificationPayloadValidator(
      Clock clock, ExpressionSchemaProperties expressionSchema) {
    this.clock = clock;
    this.expressionSchemaAddress = new ExpressionSchemaAddress(expressionSchema.projectUrl());
  }

  public void validateCreate(ObjectNode request) {
    List<String> errors = new ArrayList<>();
    validateCoreFields(request, errors);
    failIfNeeded(errors);
  }

  public void validateFullReplace(ObjectNode request) {
    List<String> errors = new ArrayList<>();
    validateCoreFields(request, errors);
    if (!hasNonBlankText(request, "name")) {
      errors.add("name is required for full replacement.");
    }
    failIfNeeded(errors);
  }

  public void validatePatch(ObjectNode request) {
    List<String> errors = new ArrayList<>();
    request
        .fieldNames()
        .forEachRemaining(
            fieldName -> {
              if (!PATCH_ALLOWED_FIELDS.contains(fieldName)) {
                errors.add(
                    "PATCH must not be used for field '" + fieldName + "'. Use PUT instead.");
              }
            });
    for (String field : PATCH_MATERIAL_FIELDS) {
      if (request.has(field)) {
        errors.add("PATCH must not be used for material field '" + field + "'. Use PUT instead.");
      }
    }
    if (request.has("lifecycleStatus")
        && !"ACTIVE".equalsIgnoreCase(request.path("lifecycleStatus").asText())) {
      errors.add("PATCH lifecycleStatus may only be used for ACTIVE promotion.");
    }
    validateOptionalFieldsOnly(request, errors);
    failIfNeeded(errors);
  }

  public void validateActivationProfile(ObjectNode request) {
    List<String> errors = new ArrayList<>();
    validateCoreFields(request, errors);
    if (!hasNonBlankText(request, "name")) {
      errors.add("ACTIVE profile requires name.");
    }
    validateRequiredSpecCharacteristic(request.path("specCharacteristic"), errors);
    validateExpressionSpecification(request.path("expressionSpecification"), errors, true);
    validateExpressionSchemaAddress(request.path("expressionSpecification").path("iri"), errors);
    failIfNeeded(errors);
  }

  private void validateCoreFields(ObjectNode request, List<String> errors) {
    if (!hasNonBlankText(request, "specKey")) {
      errors.add("specKey is required.");
    }
    if (request.has("name") && !hasNonBlankText(request, "name")) {
      errors.add("name must be a non-blank string when supplied.");
    }
    if (request.has("description") && !textOrNull(request.path("description"))) {
      errors.add("description must be a string when supplied.");
    }
    if (request.has("validFor")) {
      validateValidFor(request.path("validFor"), errors);
    }
    if (request.has("relatedParty")) {
      validateRelatedParty(request.path("relatedParty"), errors);
    }
    if (request.has("specCharacteristic")) {
      validateSpecCharacteristic(request.path("specCharacteristic"), errors, false);
    }
    if (request.has("expressionSpecification")) {
      validateExpressionSpecification(request.path("expressionSpecification"), errors, false);
    }
    if (request.has("targetEntitySchema")) {
      validateTargetEntitySchema(request.path("targetEntitySchema"), errors);
    }
    if (request.has("intentBehaviour")) {
      validateIntentBehaviour(request.path("intentBehaviour"), errors);
    }
    if (request.has("intentLayer")) {
      validateIntentLayer(request.path("intentLayer"), errors);
    }
  }

  private void validateOptionalFieldsOnly(ObjectNode request, List<String> errors) {
    if (request.has("name") && !hasNonBlankText(request, "name")) {
      errors.add("name must be a non-blank string when supplied.");
    }
    if (request.has("description") && !textOrNull(request.path("description"))) {
      errors.add("description must be a string when supplied.");
    }
    if (request.has("validFor")) {
      validateValidFor(request.path("validFor"), errors);
    }
    if (request.has("relatedParty")) {
      validateRelatedParty(request.path("relatedParty"), errors);
    }
  }

  private void validateValidFor(JsonNode validFor, List<String> errors) {
    if (!validFor.isObject()) {
      errors.add("validFor must be an object.");
      return;
    }
    OffsetDateTime start =
        parseDateTime(validFor.path("startDateTime"), "validFor.startDateTime", errors, false);
    OffsetDateTime end =
        parseDateTime(validFor.path("endDateTime"), "validFor.endDateTime", errors, false);
    // NaaS refuses an end that is not after the start or is in the past, so ID MS refuses both
    // before it stores a definition it could not publish. The two checks are independent.
    if (start != null && end != null && !end.isAfter(start)) {
      errors.add("validFor.endDateTime must be after validFor.startDateTime.");
    }
    if (end != null && end.toInstant().isBefore(clock.instant())) {
      errors.add("validFor.endDateTime must not be in the past.");
    }
  }

  private void validateRelatedParty(JsonNode relatedParty, List<String> errors) {
    if (!relatedParty.isArray()) {
      errors.add("relatedParty must be an array.");
      return;
    }
    int index = 0;
    for (JsonNode item : relatedParty) {
      if (!item.isObject()) {
        errors.add("relatedParty[" + index + "] must be an object.");
        index++;
        continue;
      }
      if (!hasNonBlankText(item, "role")) {
        errors.add("relatedParty[" + index + "].role is required.");
      }
      JsonNode party = item.path("partyOrPartyRole");
      if (!party.isObject() || !hasNonBlankText(party, "id")) {
        errors.add("relatedParty[" + index + "].partyOrPartyRole.id is required.");
      }
      index++;
    }
  }

  private void validateSpecCharacteristic(
      JsonNode specCharacteristic, List<String> errors, boolean required) {
    if (specCharacteristic.isMissingNode() || specCharacteristic.isNull()) {
      if (required) {
        errors.add("specCharacteristic is required for the ACTIVE profile.");
      }
      return;
    }
    if (!specCharacteristic.isArray() || ((ArrayNode) specCharacteristic).isEmpty()) {
      errors.add("specCharacteristic must be a non-empty array.");
      return;
    }
    boolean hasContext = false;
    int index = 0;
    for (JsonNode item : specCharacteristic) {
      if (!item.isObject()) {
        errors.add("specCharacteristic[" + index + "] must be an object.");
        index++;
        continue;
      }
      if (!hasNonBlankText(item, "id")) {
        errors.add("specCharacteristic[" + index + "].id is required.");
      } else if ("context".equals(item.path("id").asText())) {
        hasContext = true;
      }
      if (!hasNonBlankText(item, "name")) {
        errors.add("specCharacteristic[" + index + "].name is required.");
      }
      index++;
    }
    if (required && !hasContext) {
      errors.add("ACTIVE profile requires specCharacteristic entry 'context'.");
    }
  }

  private void validateRequiredSpecCharacteristic(
      JsonNode specCharacteristic, List<String> errors) {
    validateSpecCharacteristic(specCharacteristic, errors, true);
  }

  private void validateExpressionSpecification(
      JsonNode expressionSpecification, List<String> errors, boolean required) {
    if (expressionSpecification.isMissingNode() || expressionSpecification.isNull()) {
      if (required) {
        errors.add("expressionSpecification is required for the ACTIVE profile.");
      }
      return;
    }
    if (!expressionSpecification.isObject()) {
      errors.add("expressionSpecification must be an object.");
      return;
    }
    if (!hasNonBlankText(expressionSpecification, "expressionLanguage")) {
      errors.add("expressionSpecification.expressionLanguage is required.");
    }
    if (!hasNonBlankText(expressionSpecification, "iri")) {
      errors.add("expressionSpecification.iri is required.");
    }
    if (expressionSpecification.has("expressionSchema")) {
      errors.add(
          "expressionSpecification.expressionSchema is not supported; the expression schema"
              + " address is expressionSpecification.iri.");
    }
    JsonNode type = expressionSpecification.path("@type");
    if (!type.isMissingNode() && !"ExpressionSpecification".equals(type.textValue())) {
      errors.add("expressionSpecification.@type must be ExpressionSpecification when supplied.");
    }
    JsonNode schemaHash = expressionSpecification.path("schemaHash");
    if (!schemaHash.isMissingNode() && !SHA256_PATTERN.matcher(schemaHash.asText("")).matches()) {
      errors.add("expressionSpecification.schemaHash must use the form sha256:<hex>.");
    }
  }

  /** Activation only; an absent or blank {@code iri} is already reported as required. */
  private void validateExpressionSchemaAddress(JsonNode iri, List<String> errors) {
    if (hasNonBlankText(iri) && !expressionSchemaAddress.matches(iri.asText())) {
      errors.add(
          "expressionSpecification.iri must be the https address of a schema file at its tag in"
              + " the expression schemas project.");
    }
  }

  private void validateTargetEntitySchema(JsonNode targetEntitySchema, List<String> errors) {
    if (targetEntitySchema.isMissingNode() || targetEntitySchema.isNull()) {
      return;
    }
    if (!targetEntitySchema.isObject()) {
      errors.add("targetEntitySchema must be an object.");
      return;
    }
    if (!hasNonBlankText(targetEntitySchema, "@schemaLocation")) {
      errors.add("targetEntitySchema.@schemaLocation is required.");
    }
  }

  private void validateIntentBehaviour(JsonNode intentBehaviour, List<String> errors) {
    if (!intentBehaviour.isObject()) {
      errors.add("intentBehaviour must be an object.");
      return;
    }
    validateEnum(
        intentBehaviour, "category", INTENT_BEHAVIOUR_CATEGORY, "intentBehaviour.category", errors);
    validateEnum(
        intentBehaviour,
        "constraintMode",
        INTENT_BEHAVIOUR_CONSTRAINT_MODE,
        "intentBehaviour.constraintMode",
        errors);
    validateEnum(
        intentBehaviour,
        "objectiveType",
        INTENT_BEHAVIOUR_OBJECTIVE_TYPE,
        "intentBehaviour.objectiveType",
        errors);
    validateEnum(
        intentBehaviour,
        "fulfilmentMode",
        INTENT_BEHAVIOUR_FULFILMENT_MODE,
        "intentBehaviour.fulfilmentMode",
        errors);
    Iterator<String> fieldNames = intentBehaviour.fieldNames();
    while (fieldNames.hasNext()) {
      String fieldName = fieldNames.next();
      if (!Set.of("category", "constraintMode", "objectiveType", "fulfilmentMode")
          .contains(fieldName)) {
        errors.add(
            "intentBehaviour." + fieldName + " is not defined in the current ID MS baseline.");
      }
    }
  }

  private void validateIntentLayer(JsonNode intentLayer, List<String> errors) {
    if (!intentLayer.isTextual()
        || !INTENT_LAYER_VALUES.contains(intentLayer.asText().toUpperCase(Locale.ROOT))) {
      errors.add("intentLayer must be one of BUSINESS, SERVICE, or RESOURCE.");
    }
  }

  private void validateEnum(
      JsonNode parent,
      String fieldName,
      Set<String> allowedValues,
      String label,
      List<String> errors) {
    if (parent.has(fieldName)) {
      String value = parent.path(fieldName).asText(null);
      if (value == null || !allowedValues.contains(value.toUpperCase(Locale.ROOT))) {
        errors.add(label + " must be one of " + allowedValues + ".");
      }
    }
  }

  private OffsetDateTime parseDateTime(
      JsonNode node, String label, List<String> errors, boolean required) {
    if (node.isMissingNode() || node.isNull()) {
      if (required) {
        errors.add(label + " is required.");
      }
      return null;
    }
    if (!node.isTextual() || !StringUtils.hasText(node.asText())) {
      errors.add(label + " must be a non-blank RFC3339 date-time string.");
      return null;
    }
    try {
      return OffsetDateTime.parse(node.asText());
    } catch (DateTimeParseException exception) {
      errors.add(label + " must be a valid RFC3339 date-time string.");
      return null;
    }
  }

  private boolean hasNonBlankText(JsonNode node, String fieldName) {
    return hasNonBlankText(node.path(fieldName));
  }

  private boolean hasNonBlankText(JsonNode node) {
    return node.isTextual() && StringUtils.hasText(node.asText());
  }

  private boolean textOrNull(JsonNode node) {
    return node.isNull() || node.isTextual();
  }

  private void failIfNeeded(List<String> errors) {
    if (!errors.isEmpty()) {
      throw new ValidationFailedException(String.join(" ", errors));
    }
  }
}

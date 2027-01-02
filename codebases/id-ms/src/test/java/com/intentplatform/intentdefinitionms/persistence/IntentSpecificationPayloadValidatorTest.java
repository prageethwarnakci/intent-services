package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.error.ValidationFailedException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class IntentSpecificationPayloadValidatorTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /**
   * The fixed "now" of every test in this class, so no test depends on the real date. It is earlier
   * than every end date the tests treat as being in the future, and later than every end date they
   * treat as being in the past.
   */
  private static final Instant NOW = Instant.parse("2025-12-31T00:00:00Z");

  private final IntentSpecificationPayloadValidator validator =
      new IntentSpecificationPayloadValidator(Clock.fixed(NOW, ZoneOffset.UTC));

  private static ObjectNode json(String json) throws Exception {
    return (ObjectNode) MAPPER.readTree(json);
  }

  // --- validateCreate: core field presence/shape rules -------------------------------------

  @Test
  void createRejectsAPayloadMissingSpecKey() throws Exception {
    ObjectNode request =
        json(
            """
        { "name": "My Intent" }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("specKey is required.");
  }

  @Test
  void createAcceptsAMinimalPayloadWithOnlySpecKey() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001" }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  @Test
  void createRejectsABlankName() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "name": "   " }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("name must be a non-blank string when supplied.");
  }

  @Test
  void createRejectsANonStringDescription() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "description": 42 }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("description must be a string when supplied.");
  }

  @Test
  void createRejectsANullDescription() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "description": null }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("description must be a string when supplied.");
  }

  // --- validateFullReplace: name becomes mandatory ------------------------------------------

  @Test
  void fullReplaceRejectsAPayloadMissingName() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001" }
        """);

    assertThatThrownBy(() -> validator.validateFullReplace(request))
        .hasMessageContaining("name is required for full replacement.");
  }

  @Test
  void fullReplaceAcceptsAPayloadWithName() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "name": "My Intent" }
        """);

    assertThatCode(() -> validator.validateFullReplace(request)).doesNotThrowAnyException();
  }

  // --- validatePatch: allowed vs. material fields, lifecycle promotion ----------------------

  @Test
  void patchRejectsAFieldNotOnTheAllowedList() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001" }
        """);

    assertThatThrownBy(() -> validator.validatePatch(request))
        .hasMessageContaining("PATCH must not be used for field 'specKey'. Use PUT instead.");
  }

  @Test
  void patchRejectsAMaterialFieldEvenWhenWellFormed() throws Exception {
    ObjectNode request =
        json(
            """
        { "intentLayer": "BUSINESS" }
        """);

    assertThatThrownBy(() -> validator.validatePatch(request))
        .hasMessageContaining(
            "PATCH must not be used for material field 'intentLayer'. Use PUT instead.");
  }

  @Test
  void patchRejectsALifecycleStatusOtherThanActive() throws Exception {
    ObjectNode request =
        json(
            """
        { "lifecycleStatus": "RETIRED" }
        """);

    assertThatThrownBy(() -> validator.validatePatch(request))
        .hasMessageContaining("PATCH lifecycleStatus may only be used for ACTIVE promotion.");
  }

  @Test
  void patchAcceptsALifecycleStatusPromotionToActiveCaseInsensitively() throws Exception {
    ObjectNode request =
        json(
            """
        { "lifecycleStatus": "active" }
        """);

    assertThatCode(() -> validator.validatePatch(request)).doesNotThrowAnyException();
  }

  @Test
  void patchAcceptsOnlyAllowedFieldsWithValidShapes() throws Exception {
    ObjectNode request =
        json(
            """
        { "name": "Renamed Intent", "description": null, "isBundle": false }
        """);

    assertThatCode(() -> validator.validatePatch(request)).doesNotThrowAnyException();
  }

  @Test
  void patchRejectsABlankNameViaTheOptionalFieldsPath() throws Exception {
    ObjectNode request =
        json(
            """
        { "name": "   " }
        """);

    assertThatThrownBy(() -> validator.validatePatch(request))
        .hasMessageContaining("name must be a non-blank string when supplied.");
  }

  @Test
  void patchRejectsANonStringDescriptionViaTheOptionalFieldsPath() throws Exception {
    ObjectNode request =
        json(
            """
        { "description": 7 }
        """);

    assertThatThrownBy(() -> validator.validatePatch(request))
        .hasMessageContaining("description must be a string when supplied.");
  }

  // --- validateActivationProfile: ACTIVE-only mandatory fields ------------------------------

  @Test
  void activationAcceptsAPayloadWithoutSpecCharacteristic() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "name": "My Intent",
          "expressionSpecification": {"expressionLanguage": "JSON-LD", "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"},
          "targetEntitySchema": {"@schemaLocation": "https://ime.example.com/schema.json"}
        }
        """);

    assertThatCode(() -> validator.validateActivationProfile(request)).doesNotThrowAnyException();
  }

  @Test
  void activationAcceptsSpecCharacteristicEntriesWithoutAContextId() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "name": "My Intent",
          "specCharacteristic": [{"id": "other", "name": "other"}],
          "expressionSpecification": {"expressionLanguage": "JSON-LD", "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"},
          "targetEntitySchema": {"@schemaLocation": "https://ime.example.com/schema.json"}
        }
        """);

    assertThatCode(() -> validator.validateActivationProfile(request)).doesNotThrowAnyException();
  }

  @Test
  void activationRejectsAMissingExpressionSpecification() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "name": "My Intent",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "targetEntitySchema": {"@schemaLocation": "https://ime.example.com/schema.json"}
        }
        """);

    assertThatThrownBy(() -> validator.validateActivationProfile(request))
        .hasMessageContaining("expressionSpecification is required for the ACTIVE profile.");
  }

  @Test
  void activationAcceptsAMissingTargetEntitySchema() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "name": "My Intent",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {"expressionLanguage": "JSON-LD", "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"}
        }
        """);

    assertThatCode(() -> validator.validateActivationProfile(request)).doesNotThrowAnyException();
  }

  @Test
  void activationAcceptsAFullyPopulatedProfile() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "name": "My Intent",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {"expressionLanguage": "JSON-LD", "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"},
          "targetEntitySchema": {"@schemaLocation": "https://ime.example.com/schema.json", "schemaHash": "sha256:abcdef"}
        }
        """);

    assertThatCode(() -> validator.validateActivationProfile(request)).doesNotThrowAnyException();
  }

  @Test
  void activationRejectsAMissingNameEvenWithEverythingElsePresent() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {"expressionLanguage": "JSON-LD", "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"},
          "targetEntitySchema": {"@schemaLocation": "https://ime.example.com/schema.json"}
        }
        """);

    assertThatThrownBy(() -> validator.validateActivationProfile(request))
        .hasMessageContaining("ACTIVE profile requires name.");
  }

  /**
   * ID-AC-021: the ACTIVE profile's sub-field rules apply through the activation path
   * (validateActivationProfile), not only through validateCreate. Each payload is otherwise fully
   * populated, so exactly the named rule is what rejects it.
   */
  @ParameterizedTest(name = "ID-AC-021: activation rejects {0}")
  @MethodSource("activationSubFieldViolations")
  void idAc021ActivationRejectsProfileSubFieldViolations(
      String violation, String payload, String expectedMessage) throws Exception {
    ObjectNode request = json(payload);

    assertThatThrownBy(() -> validator.validateActivationProfile(request))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining(expectedMessage);
  }

  private static Stream<Arguments> activationSubFieldViolations() {
    String expression =
        "\"expressionSpecification\": {\"expressionLanguage\": \"JSON-LD\", \"iri\": \"https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json\"}";
    String schema =
        "\"targetEntitySchema\": {\"@schemaLocation\": \"https://example.com/schema.json\"}";
    String characteristic =
        "\"specCharacteristic\": [{\"id\": \"context\", \"name\": \"context\"}]";
    String head = "{\"specKey\": \"intent-001\", \"name\": \"My Intent\", ";
    return Stream.of(
        Arguments.of(
            "a null specCharacteristic",
            head + "\"specCharacteristic\": null, " + expression + ", " + schema + "}",
            "specCharacteristic must be a non-empty array."),
        Arguments.of(
            "an empty specCharacteristic array",
            head + "\"specCharacteristic\": [], " + expression + ", " + schema + "}",
            "specCharacteristic must be a non-empty array."),
        Arguments.of(
            "a specCharacteristic item missing id",
            head
                + "\"specCharacteristic\": [{\"id\": \"context\", \"name\": \"context\"},"
                + " {\"name\": \"no-id\"}], "
                + expression
                + ", "
                + schema
                + "}",
            "specCharacteristic[1].id is required."),
        Arguments.of(
            "a specCharacteristic item missing name",
            head
                + "\"specCharacteristic\": [{\"id\": \"context\", \"name\": \"context\"},"
                + " {\"id\": \"other\"}], "
                + expression
                + ", "
                + schema
                + "}",
            "specCharacteristic[1].name is required."),
        Arguments.of(
            "an expressionSpecification missing iri",
            head
                + characteristic
                + ", \"expressionSpecification\": {\"expressionLanguage\": \"JSON-LD\"}, "
                + schema
                + "}",
            "expressionSpecification.iri is required."),
        Arguments.of(
            "an expressionSpecification missing expressionLanguage",
            head
                + characteristic
                + ", \"expressionSpecification\": {\"iri\": \"https://example.com/expr\"}, "
                + schema
                + "}",
            "expressionSpecification.expressionLanguage is required."),
        Arguments.of(
            "a targetEntitySchema missing @schemaLocation",
            head
                + characteristic
                + ", "
                + expression
                + ", \"targetEntitySchema\": {\"schemaHash\": \"sha256:abcdef\"}}",
            "targetEntitySchema.@schemaLocation is required."));
  }

  // --- validFor: temporal window rules -------------------------------------------------------

  @Test
  void createAcceptsAPayloadWithoutAValidForWindowAtAll() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001" }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  @Test
  void createRejectsAValidForThatIsNotAnObject() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "validFor": "not-an-object" }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("validFor must be an object.");
  }

  @Test
  void createAcceptsAValidForWindowWithNoDatesAtAll() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "validFor": {} }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  @Test
  void createRejectsABlankStartDateTime() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "validFor": {"startDateTime": "   "} }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining(
            "validFor.startDateTime must be a non-blank RFC3339 date-time string.");
  }

  @Test
  void createRejectsAStartDateTimeThatIsNotRfc3339() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "validFor": {"startDateTime": "not-a-date"} }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("validFor.startDateTime must be a valid RFC3339 date-time string.");
  }

  @Test
  void createRejectsAnEndDateTimeBeforeTheStartDateTime() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "validFor": {"startDateTime": "2026-06-01T00:00:00Z", "endDateTime": "2026-01-01T00:00:00Z"}
        }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("validFor.endDateTime must be after validFor.startDateTime.")
        .hasMessageNotContaining("must not be in the past");
  }

  /** ID-AC-074: an end equal to the start is refused, not only an end before it. */
  @Test
  void createRejectsAnEndDateTimeEqualToTheStartDateTime() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "validFor": {"startDateTime": "2026-06-01T00:00:00Z", "endDateTime": "2026-06-01T00:00:00Z"}
        }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("validFor.endDateTime must be after validFor.startDateTime.")
        .hasMessageNotContaining("must not be in the past");
  }

  /** The two date-times name the same instant in different offsets, so the end is not after. */
  @Test
  void createRejectsAnEndDateTimeThatIsTheSameInstantAsTheStartDateTimeInAnotherOffset()
      throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "validFor": {"startDateTime": "2026-06-01T10:00:00+10:00", "endDateTime": "2026-06-01T00:00:00Z"}
        }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("validFor.endDateTime must be after validFor.startDateTime.");
  }

  @Test
  void createAcceptsAnEndDateTimeOneSecondAfterTheStartDateTime() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "validFor": {"startDateTime": "2026-06-01T00:00:00Z", "endDateTime": "2026-06-01T00:00:01Z"}
        }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  @Test
  void createAcceptsAWellOrderedValidForWindow() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "validFor": {"startDateTime": "2026-01-01T00:00:00Z", "endDateTime": "2026-06-01T00:00:00Z"}
        }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  // --- validFor: end not in the past, judged against the validator's clock (ID-AC-074) --------

  /** The end is one second before the fixed clock's now, so it is in the past at the boundary. */
  @Test
  void createRejectsAnEndDateTimeInThePast() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "validFor": {"startDateTime": "2025-01-01T00:00:00Z", "endDateTime": "2025-12-30T23:59:59Z"}
        }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("validFor.endDateTime must not be in the past.")
        .hasMessageNotContaining("must be after");
  }

  @Test
  void fullReplaceRejectsAnEndDateTimeInThePast() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "name": "My Intent",
          "validFor": {"startDateTime": "2025-01-01T00:00:00Z", "endDateTime": "2025-12-30T23:59:59Z"}
        }
        """);

    assertThatThrownBy(() -> validator.validateFullReplace(request))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("validFor.endDateTime must not be in the past.")
        .hasMessageNotContaining("must be after");
  }

  @Test
  void patchRejectsAnEndDateTimeInThePast() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "validFor": {"startDateTime": "2025-01-01T00:00:00Z", "endDateTime": "2025-12-30T23:59:59Z"}
        }
        """);

    assertThatThrownBy(() -> validator.validatePatch(request))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("validFor.endDateTime must not be in the past.")
        .hasMessageNotContaining("must be after");
  }

  /** A stored DRAFT whose end passed while it waited is refused when it is activated. */
  @Test
  void activationRejectsAnEndDateTimeInThePast() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "name": "My Intent",
          "validFor": {"startDateTime": "2025-01-01T00:00:00Z", "endDateTime": "2025-12-30T23:59:59Z"},
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {"expressionLanguage": "JSON-LD", "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"},
          "targetEntitySchema": {"@schemaLocation": "https://ime.example.com/schema.json"}
        }
        """);

    assertThatThrownBy(() -> validator.validateActivationProfile(request))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("validFor.endDateTime must not be in the past.")
        .hasMessageNotContaining("must be after");
  }

  /** An end alone is checked for the past only; there is no start to compare it with. */
  @Test
  void createRejectsAnEndDateTimeAloneInThePast() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "validFor": {"endDateTime": "2025-12-30T23:59:59Z"} }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("validFor.endDateTime must not be in the past.")
        .hasMessageNotContaining("must be after");
  }

  @Test
  void createAcceptsAnEndDateTimeAloneInTheFuture() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "validFor": {"endDateTime": "2026-06-01T00:00:00Z"} }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  /** An end equal to the moment the request is checked is not in the past. */
  @Test
  void createAcceptsAnEndDateTimeExactlyEqualToNow() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "validFor": {"startDateTime": "2025-01-01T00:00:00Z", "endDateTime": "2025-12-31T00:00:00Z"}
        }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  @Test
  void fullReplaceAcceptsAnEndDateTimeInTheFuture() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "name": "My Intent",
          "validFor": {"startDateTime": "2026-01-01T00:00:00Z", "endDateTime": "2026-06-01T00:00:00Z"}
        }
        """);

    assertThatCode(() -> validator.validateFullReplace(request)).doesNotThrowAnyException();
  }

  @Test
  void patchAcceptsAnEndDateTimeInTheFuture() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "validFor": {"startDateTime": "2026-01-01T00:00:00Z", "endDateTime": "2026-06-01T00:00:00Z"}
        }
        """);

    assertThatCode(() -> validator.validatePatch(request)).doesNotThrowAnyException();
  }

  @Test
  void activationAcceptsAnEndDateTimeInTheFuture() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "name": "My Intent",
          "validFor": {"startDateTime": "2026-01-01T00:00:00Z", "endDateTime": "2026-06-01T00:00:00Z"},
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {"expressionLanguage": "JSON-LD", "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"},
          "targetEntitySchema": {"@schemaLocation": "https://ime.example.com/schema.json"}
        }
        """);

    assertThatCode(() -> validator.validateActivationProfile(request)).doesNotThrowAnyException();
  }

  /**
   * The no-argument constructor is the one the service uses, and it judges the end against the
   * system clock. The years 2000 and 2999 stay in the past and in the future whatever day this
   * runs.
   */
  @Test
  void theDefaultConstructorJudgesTheEndDateTimeAgainstTheSystemClock() throws Exception {
    IntentSpecificationPayloadValidator systemClockValidator =
        new IntentSpecificationPayloadValidator();
    ObjectNode longPast =
        json(
            """
        { "specKey": "intent-001", "validFor": {"endDateTime": "2000-01-01T00:00:00Z"} }
        """);
    ObjectNode farFuture =
        json(
            """
        { "specKey": "intent-001", "validFor": {"endDateTime": "2999-12-31T00:00:00Z"} }
        """);

    assertThatThrownBy(() -> systemClockValidator.validateCreate(longPast))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("validFor.endDateTime must not be in the past.");
    assertThatCode(() -> systemClockValidator.validateCreate(farFuture)).doesNotThrowAnyException();
  }

  // --- relatedParty: array-of-object shape rules ----------------------------------------------

  @Test
  void createRejectsARelatedPartyThatIsNotAnArray() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "relatedParty": {} }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("relatedParty must be an array.");
  }

  @Test
  void createRejectsARelatedPartyEntryThatIsNotAnObjectWhileStillCheckingLaterEntries()
      throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "relatedParty": [ "not-an-object", { "role": "owner", "partyOrPartyRole": {} } ]
        }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("relatedParty[0] must be an object.")
        .hasMessageContaining("relatedParty[1].partyOrPartyRole.id is required.");
  }

  @Test
  void createRejectsARelatedPartyEntryMissingRole() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "relatedParty": [ { "partyOrPartyRole": { "id": "party-1" } } ]
        }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("relatedParty[0].role is required.");
  }

  @Test
  void createRejectsARelatedPartyEntryWherePartyOrPartyRoleIsNotAnObject() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "relatedParty": [ { "role": "owner", "partyOrPartyRole": "party-1" } ]
        }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("relatedParty[0].partyOrPartyRole.id is required.");
  }

  @Test
  void createAcceptsAWellFormedRelatedParty() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "relatedParty": [ { "role": "owner", "partyOrPartyRole": { "id": "party-1" } } ]
        }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  // --- specCharacteristic (non-activation path): optional but shape-checked when present ------

  @Test
  void createRejectsASpecCharacteristicThatIsNotAnArray() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "specCharacteristic": {} }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("specCharacteristic must be a non-empty array.");
  }

  @Test
  void createRejectsANullSpecCharacteristic() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "specCharacteristic": null }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("specCharacteristic must be a non-empty array.");
  }

  @Test
  void createRejectsAnEmptySpecCharacteristicArray() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "specCharacteristic": [] }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("specCharacteristic must be a non-empty array.");
  }

  @Test
  void createRejectsASpecCharacteristicEntryThatIsNotAnObjectWhileStillCheckingLaterEntries()
      throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "specCharacteristic": [ "not-an-object", { "id": "context" } ]
        }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("specCharacteristic[0] must be an object.")
        .hasMessageContaining("specCharacteristic[1].name is required.");
  }

  @Test
  void createRejectsASpecCharacteristicEntryMissingId() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "specCharacteristic": [ { "name": "context" } ] }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("specCharacteristic[0].id is required.");
  }

  @Test
  void createDoesNotRequireAContextEntryWhenSpecCharacteristicIsNotItselfMandatory()
      throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "specCharacteristic": [ { "id": "other", "name": "other" } ] }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  // --- expressionSpecification (non-activation path) ------------------------------------------

  @Test
  void createRejectsAnExpressionSpecificationThatIsNotAnObject() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "expressionSpecification": "not-an-object" }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("expressionSpecification must be an object.");
  }

  @Test
  void createRejectsAnExpressionSpecificationMissingTheLanguage() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "expressionSpecification": { "iri": "https://ime.example.com/expr" } }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("expressionSpecification.expressionLanguage is required.");
  }

  @Test
  void createRejectsAnExpressionSpecificationMissingTheIri() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "expressionSpecification": { "expressionLanguage": "JSON-LD" } }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("expressionSpecification.iri is required.");
  }

  // --- targetEntitySchema (non-activation path), including the schemaHash format rule ---------

  @Test
  void createRejectsATargetEntitySchemaThatIsNotAnObject() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "targetEntitySchema": "not-an-object" }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("targetEntitySchema must be an object.");
  }

  @Test
  void createRejectsATargetEntitySchemaMissingTheSchemaLocation() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "targetEntitySchema": {} }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("targetEntitySchema.@schemaLocation is required.");
  }

  @Test
  void createDoesNotCheckTheTargetEntitySchemaSchemaHash() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "targetEntitySchema": {"@schemaLocation": "https://ime.example.com/schema.json", "schemaHash": "md5:abc"}
        }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  @Test
  void createAcceptsATargetEntitySchemaWithoutASchemaHash() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "targetEntitySchema": {"@schemaLocation": "https://ime.example.com/schema.json"} }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  @Test
  void createAcceptsAWellFormedSha256SchemaHash() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "targetEntitySchema": {"@schemaLocation": "https://ime.example.com/schema.json", "schemaHash": "sha256:abc123"}
        }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  // --- intentBehaviour: enum fields plus an unknown-field guard -------------------------------

  @Test
  void createRejectsAnIntentBehaviourThatIsNotAnObject() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "intentBehaviour": "not-an-object" }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("intentBehaviour must be an object.");
  }

  @Test
  void createAcceptsAnIntentBehaviourWithNoFieldsAtAll() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "intentBehaviour": {} }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  @Test
  void createRejectsAnInvalidIntentBehaviourCategory() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "intentBehaviour": { "category": "UNKNOWN" } }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("intentBehaviour.category must be one of");
  }

  @Test
  void createAcceptsAllFourIntentBehaviourEnumsInTheirListedCase() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "intentBehaviour": {
            "category": "REALTIME",
            "constraintMode": "STRICT",
            "objectiveType": "COST",
            "fulfilmentMode": "IMMEDIATE"
          }
        }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  @Test
  void createRejectsAnUndefinedIntentBehaviourField() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "intentBehaviour": { "unsupportedField": "x" } }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining(
            "intentBehaviour.unsupportedField is not defined in the current ID MS baseline.");
  }

  // --- intentLayer -----------------------------------------------------------------------------

  @Test
  void createRejectsAnIntentLayerThatIsNotTextual() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "intentLayer": 1 }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("intentLayer must be one of BUSINESS, SERVICE, or RESOURCE.");
  }

  @Test
  void createRejectsAnIntentLayerOutsideTheAllowedSet() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "intentLayer": "NETWORK" }
        """);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("intentLayer must be one of BUSINESS, SERVICE, or RESOURCE.");
  }

  @Test
  void createAcceptsAnIntentLayerInItsListedCase() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "intentLayer": "BUSINESS" }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  // --- ID-AC-098 / ID-AC-103: the listed values are matched exactly, in the case listed -------

  @ParameterizedTest(name = "intentBehaviour {0}={1} is refused")
  @CsvSource({
    "category,realtime",
    "category,Batch",
    "constraintMode,strict",
    "constraintMode,Flexible",
    "objectiveType,cost",
    "objectiveType,Sla",
    "fulfilmentMode,immediate",
    "fulfilmentMode,Continuous"
  })
  void createRefusesAnIntentBehaviourValueInAnotherCase(String member, String value)
      throws Exception {
    ObjectNode request =
        json("{\"specKey\": \"k\", \"intentBehaviour\": {\"" + member + "\": \"" + value + "\"}}");

    assertThatThrownBy(() -> validator.validateCreate(request))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("intentBehaviour." + member + " must be one of");
  }

  @ParameterizedTest(name = "intentLayer {0} is refused")
  @ValueSource(strings = {"business", "Service", "resource"})
  void createRefusesAnIntentLayerInAnotherCase(String value) throws Exception {
    ObjectNode request = json("{\"specKey\": \"k\", \"intentLayer\": \"" + value + "\"}");

    assertThatThrownBy(() -> validator.validateCreate(request))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("intentLayer must be one of");
  }

  @Test
  void createRefusesANonStringIntentBehaviourValue() throws Exception {
    ObjectNode request = json("{\"specKey\": \"k\", \"intentBehaviour\": {\"category\": 1}}");

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("intentBehaviour.category must be one of");
  }

  // --- ID-AC-002 (e): JSON types of the fields of a create, PUT and activation ----------------

  @ParameterizedTest(name = "create refuses {0}")
  @ValueSource(
      strings = {
        "\"@type\": 1",
        "\"@type\": null",
        "\"@type\": {}",
        "\"@baseType\": true",
        "\"@baseType\": null",
        "\"@schemaLocation\": 5",
        "\"@schemaLocation\": null",
        "\"isBundle\": \"true\"",
        "\"isBundle\": 1",
        "\"isBundle\": []",
        "\"description\": null",
        "\"expressionSpecification\": null",
        "\"targetEntitySchema\": null",
        "\"targetEntitySchema\": []",
        "\"validFor\": null",
        "\"relatedParty\": null",
        "\"specCharacteristic\": null",
        "\"intentBehaviour\": null",
        "\"intentLayer\": null",
        "\"name\": null",
        "\"name\": 3"
      })
  void createRefusesAFieldOfAnotherJsonType(String member) throws Exception {
    ObjectNode request = json("{\"specKey\": \"k\", " + member + "}");

    assertThatThrownBy(() -> validator.validateCreate(request))
        .isInstanceOf(ValidationFailedException.class);
  }

  @ParameterizedTest(name = "create accepts {0}")
  @ValueSource(
      strings = {
        "\"@type\": \"IntentSpecification\"",
        "\"@baseType\": \"EntitySpecification\"",
        "\"@schemaLocation\": \"https://example.com/s.json\"",
        "\"isBundle\": true",
        "\"isBundle\": false",
        "\"isBundle\": null",
        "\"description\": \"\"",
        "\"description\": \"text\""
      })
  void createAcceptsAFieldOfTheListedJsonType(String member) throws Exception {
    ObjectNode request = json("{\"specKey\": \"k\", " + member + "}");

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  @ParameterizedTest(name = "full replace refuses {0}")
  @ValueSource(
      strings = {
        "\"@type\": 1",
        "\"@baseType\": null",
        "\"isBundle\": \"no\"",
        "\"description\": null",
        "\"expressionSpecification\": null",
        "\"targetEntitySchema\": null"
      })
  void fullReplaceRefusesAFieldOfAnotherJsonType(String member) throws Exception {
    ObjectNode request = json("{\"specKey\": \"k\", \"name\": \"n\", " + member + "}");

    assertThatThrownBy(() -> validator.validateFullReplace(request))
        .isInstanceOf(ValidationFailedException.class);
  }

  @ParameterizedTest(name = "patch refuses isBundle {0}")
  @ValueSource(strings = {"\"yes\"", "1", "[]", "{}"})
  void patchRefusesAnIsBundleThatIsNotABoolean(String value) throws Exception {
    ObjectNode request = json("{\"isBundle\": " + value + "}");

    assertThatThrownBy(() -> validator.validatePatch(request))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("isBundle must be a boolean when supplied.");
  }

  @ParameterizedTest(name = "patch accepts isBundle {0}")
  @ValueSource(strings = {"true", "false", "null"})
  void patchAcceptsABooleanOrNullIsBundle(String value) throws Exception {
    ObjectNode request = json("{\"isBundle\": " + value + "}");

    assertThatCode(() -> validator.validatePatch(request)).doesNotThrowAnyException();
  }

  @Test
  void activationRefusesANullExpressionSpecificationOnce() throws Exception {
    ObjectNode request =
        json("{\"specKey\": \"k\", \"name\": \"n\", \"expressionSpecification\": null}");

    assertThatThrownBy(() -> validator.validateActivationProfile(request))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("expressionSpecification must be an object.");
  }

  // --- ID-AC-002 (e): trimming by the Unicode White_Space property ---------------------------

  @ParameterizedTest(name = "a specKey of only U+{0} is unusable")
  @ValueSource(
      strings = {
        "0009", "000A", "000B", "000C", "000D", "0020", "0085", "00A0", "1680", "2000", "2005",
        "200A", "2028", "2029", "202F", "205F", "3000"
      })
  void aSpecKeyOfOnlyWhiteSpaceIsNotUsable(String codePoint) throws Exception {
    String key = new String(Character.toChars(Integer.parseInt(codePoint, 16)));
    ObjectNode request = MAPPER.createObjectNode().put("specKey", key + key);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("specKey is required.");
  }

  @ParameterizedTest(name = "a name of only U+{0} is blank")
  @ValueSource(strings = {"0085", "00A0", "1680", "2003", "2028", "202F", "205F", "3000"})
  void aNameOfOnlyWhiteSpaceIsBlank(String codePoint) throws Exception {
    String blank = new String(Character.toChars(Integer.parseInt(codePoint, 16)));
    ObjectNode request = MAPPER.createObjectNode().put("specKey", "k").put("name", blank);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .hasMessageContaining("name must be a non-blank string when supplied.");
  }

  @ParameterizedTest(name = "U+{0} is not White_Space, so a specKey of it is usable")
  @ValueSource(strings = {"001C", "001F", "200B", "2060", "FEFF", "180E"})
  void aCharacterOutsideTheWhiteSpaceSetIsNotTrimmed(String codePoint) throws Exception {
    String key = new String(Character.toChars(Integer.parseInt(codePoint, 16)));
    ObjectNode request = MAPPER.createObjectNode().put("specKey", key);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  // --- ID-AC-103: U+0000 and an unpaired surrogate at any depth ------------------------------

  @Test
  void aNulCharacterInAStringValueIsRefusedAtAnyDepth() throws Exception {
    ObjectNode request =
        json("{\"specKey\": \"k\", \"attachment\": [{\"a\": {\"b\": [\"x\\u0000y\"]}}]}");

    assertThatThrownBy(() -> validator.validateCreate(request))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("U+0000");
    assertThatThrownBy(() -> validator.validateFullReplace(withName(request)))
        .isInstanceOf(ValidationFailedException.class);
    assertThatThrownBy(() -> validator.validatePatch(patchOf(request)))
        .isInstanceOf(ValidationFailedException.class);
  }

  @Test
  void aNulCharacterInAnAttributeNameIsRefused() throws Exception {
    ObjectNode request = json("{\"specKey\": \"k\", \"attachment\": {\"a\\u0000b\": 1}}");

    assertThatThrownBy(() -> validator.validateCreate(request))
        .isInstanceOf(ValidationFailedException.class);
  }

  @ParameterizedTest(name = "an unpaired surrogate, case {index}, is refused")
  @ValueSource(strings = {"\ud800", "\udc00", "a\ud83dz", "\ude00\ud83d"})
  void anUnpairedSurrogateIsRefused(String value) {
    ObjectNode request = MAPPER.createObjectNode().put("specKey", "k");
    request.putObject("constraint").putArray("list").add(value);
    ObjectNode named = MAPPER.createObjectNode().put("specKey", "k");
    named.putObject("constraint").put("n" + value, 1);

    assertThatThrownBy(() -> validator.validateCreate(request))
        .isInstanceOf(ValidationFailedException.class);
    assertThatThrownBy(() -> validator.validateCreate(named))
        .isInstanceOf(ValidationFailedException.class);
  }

  @Test
  void aPairedSurrogateAndOtherControlCharactersAreAccepted() {
    ObjectNode request = MAPPER.createObjectNode().put("specKey", "k");
    request.putObject("constraint").put("emoji", "\ud83d\ude00").put("tab", "a\tb\u0001");

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }

  @Test
  void aSpecKeyWithANulCharacterOrAnUnpairedSurrogateIsNotUsable() {
    for (String key : new String[] {"a\u0000b", "a\ud800b"}) {
      ObjectNode request = MAPPER.createObjectNode().put("specKey", key);

      assertThatThrownBy(() -> validator.validateCreate(request))
          .hasMessageContaining("specKey is required.");
    }
  }

  private static ObjectNode withName(ObjectNode request) {
    return request.deepCopy().put("name", "n");
  }

  private static ObjectNode patchOf(ObjectNode request) {
    ObjectNode patch = MAPPER.createObjectNode();
    patch.set("description", request.path("attachment").deepCopy());
    patch.put("name", "a\u0000b");
    return patch;
  }

  // --- ID-AC-072: the exact form of schemaHash ------------------------------------------------

  private static final String HASH_64 = "sha256:" + "0123456789abcdef".repeat(4);

  @Test
  void anExpressionSchemaHashOfSha256AndSixtyFourLowerCaseHexCharactersIsAccepted()
      throws Exception {
    assertThatCode(() -> validator.validateCreate(withHash(HASH_64))).doesNotThrowAnyException();
  }

  @ParameterizedTest(name = "schemaHash {0} is refused")
  @ValueSource(
      strings = {
        "sha256:abcdef",
        "sha256:0123456789abcdef",
        "sha256:",
        "sha256:0123456789ABCDEF0123456789abcdef0123456789abcdef0123456789abcdef",
        "SHA256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
        "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef0",
        "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdeg",
        "sha256:REPLACE_WITH_PUBLISHED_SCHEMA_HASH",
        "md5:0123456789abcdef0123456789abcdef"
      })
  void anExpressionSchemaHashInAnotherFormIsRefused(String hash) throws Exception {
    assertThatThrownBy(() -> validator.validateCreate(withHash(hash)))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("expressionSpecification.schemaHash must use the form");
  }

  @Test
  void aNonStringOrNullExpressionSchemaHashIsRefused() throws Exception {
    ObjectNode number = withHash(HASH_64);
    ((ObjectNode) number.path("expressionSpecification")).put("schemaHash", 12);
    ObjectNode nothing = withHash(HASH_64);
    ((ObjectNode) nothing.path("expressionSpecification")).putNull("schemaHash");

    assertThatThrownBy(() -> validator.validateCreate(number))
        .isInstanceOf(ValidationFailedException.class);
    assertThatThrownBy(() -> validator.validateCreate(nothing))
        .isInstanceOf(ValidationFailedException.class);
  }

  private static ObjectNode withHash(String hash) throws Exception {
    return json(
        "{\"specKey\": \"k\", \"expressionSpecification\": {\"iri\": \"x\","
            + " \"expressionLanguage\": \"JSON\", \"schemaHash\": \""
            + hash
            + "\"}}");
  }

  // --- the merged validFor of a PATCH ---------------------------------------------------------

  @Test
  void theMergedValidForMethodRefusesAnEndThatIsNotAfterTheMergedStart() throws Exception {
    ObjectNode merged =
        json(
            "{\"startDateTime\": \"2027-05-01T00:00:00Z\", \"endDateTime\": \"2027-04-01T00:00:00Z\"}");

    assertThatThrownBy(() -> validator.validateMergedValidFor(merged))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("validFor.endDateTime must be after validFor.startDateTime.");
  }

  @Test
  void theMergedValidForMethodRefusesAnEndInThePast() throws Exception {
    ObjectNode merged = json("{\"endDateTime\": \"2025-01-01T00:00:00Z\"}");

    assertThatThrownBy(() -> validator.validateMergedValidFor(merged))
        .hasMessageContaining("must not be in the past");
  }

  @Test
  void theMergedValidForMethodAcceptsAWellOrderedWindowAndNoWindow() throws Exception {
    ObjectNode merged =
        json(
            "{\"startDateTime\": \"2027-05-01T00:00:00Z\", \"endDateTime\": \"2027-06-01T00:00:00Z\"}");

    assertThatCode(() -> validator.validateMergedValidFor(merged)).doesNotThrowAnyException();
    assertThatCode(() -> validator.validateMergedValidFor(null)).doesNotThrowAnyException();
    assertThatCode(() -> validator.validateMergedValidFor(MAPPER.nullNode()))
        .doesNotThrowAnyException();
  }
}

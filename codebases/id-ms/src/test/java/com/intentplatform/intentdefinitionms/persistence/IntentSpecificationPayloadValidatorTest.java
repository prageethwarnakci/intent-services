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
import org.junit.jupiter.params.provider.MethodSource;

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
  void createAcceptsANullDescription() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "description": null }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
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
  void activationRejectsAPayloadMissingSpecCharacteristic() throws Exception {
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

    assertThatThrownBy(() -> validator.validateActivationProfile(request))
        .hasMessageContaining("specCharacteristic is required for the ACTIVE profile.");
  }

  @Test
  void activationRejectsASpecCharacteristicMissingTheContextEntry() throws Exception {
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

    assertThatThrownBy(() -> validator.validateActivationProfile(request))
        .hasMessageContaining("ACTIVE profile requires specCharacteristic entry 'context'.");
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
  void createAcceptsAllFourIntentBehaviourEnumsCaseInsensitively() throws Exception {
    ObjectNode request =
        json(
            """
        {
          "specKey": "intent-001",
          "intentBehaviour": {
            "category": "realtime",
            "constraintMode": "strict",
            "objectiveType": "cost",
            "fulfilmentMode": "immediate"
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
  void createAcceptsAnIntentLayerCaseInsensitively() throws Exception {
    ObjectNode request =
        json(
            """
        { "specKey": "intent-001", "intentLayer": "business" }
        """);

    assertThatCode(() -> validator.validateCreate(request)).doesNotThrowAnyException();
  }
}

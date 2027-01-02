package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.error.ValidationFailedException;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The attributes NaaS requires of a DRAFT from {@code In Test} on, one test for each row of the
 * table of ID MS Specification section 3.19 ("Attributes NaaS requires"); ID-AC-094 (its check as
 * code; the criterion passes with the activation slice). Every refusal is {@code 422
 * VALIDATION_FAILED} with reason {@code NAAS_REQUIRED_ATTRIBUTE_INVALID}.
 */
class NaasRequiredAttributesTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  /** A body that carries everything NaaS requires, every block supplied. */
  private static ObjectNode complete() {
    try {
      return (ObjectNode)
          JSON.readTree(
              """
              {
                "specKey": "k",
                "name": "n",
                "@type": "IntentSpecification",
                "@baseType": "EntitySpecification",
                "expressionSpecification": {"@type": "ExpressionSpecification"},
                "targetEntitySchema": {"@type": "EntitySchema"},
                "specCharacteristic": [{
                  "id": "c", "name": "c", "valueType": "object", "@type": "CharacteristicSpecification",
                  "characteristicValueSpecification": [{"valueType": "string", "@type": "CharacteristicValueSpecification"}],
                  "charSpecRelationship": [{"name": "r", "parentSpecificationId": "p", "relationshipType": "dependsOn", "@type": "CharacteristicSpecificationRelationship"}]
                }],
                "constraint": [{"id": "k1", "name": "k1", "@type": "Constraint"}],
                "entitySpecRelationship": [{
                  "associationSpec": {"id": "a", "name": "a", "@type": "AssociationSpecificationRef"},
                  "relationshipType": "contains", "role": "parent", "validFor": {"startDateTime": "2027-01-01T00:00:00Z"}
                }],
                "intentSpecRelationship": [{"id": "i", "name": "i", "@type": "IntentSpecificationRelationship"}],
                "relatedParty": [{"@type": "RelatedPartyRefOrPartyRoleRef", "role": "owner", "partyOrPartyRole": {"id": "x"}}]
              }
              """);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static ObjectNode with(Consumer<ObjectNode> change) {
    ObjectNode body = complete();
    change.accept(body);
    return body;
  }

  private static ObjectNode first(ObjectNode body, String block) {
    return (ObjectNode) body.path(block).get(0);
  }

  private static List<String> violations(ObjectNode body) {
    return NaasRequiredAttributes.violations(body);
  }

  @Test
  @DisplayName("ID-AC-094: a body with every required member and every block passes")
  void aCompleteBodyPasses() {
    assertThat(violations(complete())).isEmpty();
    NaasRequiredAttributes.require(complete());
  }

  @Test
  @DisplayName(
      "ID-AC-094: a failure is 422 VALIDATION_FAILED, reason NAAS_REQUIRED_ATTRIBUTE_INVALID")
  void aFailureCarriesTheReason() {
    ObjectNode body = with(b -> b.remove("@type"));

    assertThatThrownBy(() -> NaasRequiredAttributes.require(body))
        .isInstanceOfSatisfying(
            ValidationFailedException.class,
            e -> {
              assertThat(e.getReason()).isEqualTo("NAAS_REQUIRED_ATTRIBUTE_INVALID");
              assertThat(e.getMessage()).contains("@type");
            });
  }

  @Test
  @DisplayName("ID-AC-094: a minimal body that carries only the top-level requirements passes")
  void theMinimalBodyPasses() {
    ObjectNode body = JSON.createObjectNode();
    body.put("@type", "IntentSpecification");
    body.putObject("expressionSpecification").put("@type", "ExpressionSpecification");

    assertThat(violations(body)).isEmpty();
  }

  // ---- top-level members ------------------------------------------------------------------------

  @ParameterizedTest(name = "[{index}] {0}")
  @MethodSource("topLevelFailures")
  @DisplayName("ID-AC-094: a top-level requirement that is not met fails")
  void aTopLevelRequirementNotMetFails(String label, Consumer<ObjectNode> change, String member) {
    List<String> found = violations(with(change));

    assertThat(found).isNotEmpty();
    assertThat(String.join(";", found)).contains(member);
  }

  static Stream<Arguments> topLevelFailures() {
    return Stream.of(
        row("@type missing", b -> b.remove("@type"), "@type"),
        row("@type null", b -> b.putNull("@type"), "@type"),
        row("@type blank", b -> b.put("@type", " "), "@type"),
        row("@type not a string", b -> b.put("@type", 5), "@type"),
        row(
            "@schemaLocation missing for another @type",
            b -> b.put("@type", "IntentSpecificationX"),
            "@schemaLocation"),
        row(
            "@schemaLocation blank for another @type",
            b -> b.put("@type", "Other").put("@schemaLocation", " "),
            "@schemaLocation"),
        row(
            "@schemaLocation not a string for another @type",
            b -> b.put("@type", "Other").put("@schemaLocation", 3),
            "@schemaLocation"),
        row(
            "expressionSpecification missing",
            b -> b.remove("expressionSpecification"),
            "expressionSpecification"),
        row(
            "expressionSpecification null",
            b -> b.putNull("expressionSpecification"),
            "expressionSpecification"),
        row(
            "expressionSpecification not an object",
            b -> b.put("expressionSpecification", "x"),
            "expressionSpecification"),
        row(
            "expressionSpecification without @type",
            b -> ((ObjectNode) b.path("expressionSpecification")).remove("@type"),
            "expressionSpecification"),
        row(
            "expressionSpecification with another @type",
            b -> ((ObjectNode) b.path("expressionSpecification")).put("@type", "Other"),
            "expressionSpecification"),
        row(
            "targetEntitySchema without @type",
            b -> ((ObjectNode) b.path("targetEntitySchema")).remove("@type"),
            "targetEntitySchema"),
        row(
            "targetEntitySchema with a blank @type",
            b -> ((ObjectNode) b.path("targetEntitySchema")).put("@type", " "),
            "targetEntitySchema"),
        row(
            "targetEntitySchema not an object",
            b -> b.put("targetEntitySchema", "x"),
            "targetEntitySchema"),
        row("@baseType another value", b -> b.put("@baseType", "Other"), "@baseType"),
        row("@baseType blank", b -> b.put("@baseType", ""), "@baseType"),
        row("@baseType not a string", b -> b.put("@baseType", 1), "@baseType"));
  }

  @ParameterizedTest(name = "[{index}] {0}")
  @MethodSource("topLevelPasses")
  @DisplayName("ID-AC-094: a top-level member that is left out or allowed passes")
  void aTopLevelMemberAllowedPasses(String label, Consumer<ObjectNode> change) {
    assertThat(violations(with(change))).isEmpty();
  }

  static Stream<Arguments> topLevelPasses() {
    return Stream.of(
        pass(
            "@schemaLocation is not needed when @type is IntentSpecification",
            b -> b.remove("@schemaLocation")),
        pass(
            "@schemaLocation given for another @type",
            b -> b.put("@type", "Other").put("@schemaLocation", "https://example.test/s.json")),
        pass("targetEntitySchema absent", b -> b.remove("targetEntitySchema")),
        pass("targetEntitySchema null", b -> b.putNull("targetEntitySchema")),
        pass("@baseType absent", b -> b.remove("@baseType")),
        pass("@baseType null", b -> b.putNull("@baseType")),
        pass("no specCharacteristic", b -> b.remove("specCharacteristic")),
        pass("no relatedParty", b -> b.remove("relatedParty")));
  }

  // ---- the table of members ---------------------------------------------------------------------

  /** A member that is missing, null, blank, or not a string (or not an object) fails. */
  private static Stream<Arguments> memberFailures(
      String block,
      java.util.function.Function<ObjectNode, ObjectNode> item,
      String member,
      boolean object) {
    Stream.Builder<Arguments> rows = Stream.builder();
    rows.add(row(block + " " + member + " missing", b -> item.apply(b).remove(member), block));
    rows.add(row(block + " " + member + " null", b -> item.apply(b).putNull(member), block));
    rows.add(
        row(block + " " + member + " of another type", b -> item.apply(b).put(member, 7), block));
    if (object) {
      rows.add(row(block + " " + member + " a string", b -> item.apply(b).put(member, "x"), block));
      rows.add(row(block + " " + member + " an array", b -> item.apply(b).putArray(member), block));
    } else {
      rows.add(row(block + " " + member + " blank", b -> item.apply(b).put(member, " "), block));
      rows.add(row(block + " " + member + " empty", b -> item.apply(b).put(member, ""), block));
      rows.add(
          row(block + " " + member + " an object", b -> item.apply(b).putObject(member), block));
    }
    return rows.build();
  }

  @ParameterizedTest(name = "[{index}] {0}")
  @MethodSource("tableFailures")
  @DisplayName("ID-AC-094: a member of the table that is missing or unusable fails")
  void aMemberOfTheTableFails(String label, Consumer<ObjectNode> change, String member) {
    List<String> found = violations(with(change));

    assertThat(found).as(label).isNotEmpty();
    assertThat(String.join(";", found)).contains(member);
  }

  static Stream<Arguments> tableFailures() {
    Stream<Arguments> all = Stream.empty();
    for (String member : List.of("valueType", "@type")) {
      all =
          Stream.concat(
              all,
              memberFailures(
                  "specCharacteristic", b -> first(b, "specCharacteristic"), member, false));
      all =
          Stream.concat(
              all,
              memberFailures(
                  "characteristicValueSpecification",
                  b ->
                      (ObjectNode)
                          first(b, "specCharacteristic")
                              .path("characteristicValueSpecification")
                              .get(0),
                  member,
                  false));
    }
    for (String member : List.of("name", "parentSpecificationId", "relationshipType", "@type")) {
      all =
          Stream.concat(
              all,
              memberFailures(
                  "charSpecRelationship",
                  b ->
                      (ObjectNode)
                          first(b, "specCharacteristic").path("charSpecRelationship").get(0),
                  member,
                  false));
    }
    for (String member : List.of("id", "name", "@type")) {
      all =
          Stream.concat(
              all, memberFailures("constraint", b -> first(b, "constraint"), member, false));
      all =
          Stream.concat(
              all,
              memberFailures(
                  "intentSpecRelationship",
                  b -> first(b, "intentSpecRelationship"),
                  member,
                  false));
      all =
          Stream.concat(
              all,
              memberFailures(
                  "associationSpec",
                  b -> (ObjectNode) first(b, "entitySpecRelationship").path("associationSpec"),
                  member,
                  false));
    }
    for (String member : List.of("relationshipType", "role")) {
      all =
          Stream.concat(
              all,
              memberFailures(
                  "entitySpecRelationship",
                  b -> first(b, "entitySpecRelationship"),
                  member,
                  false));
    }
    for (String member : List.of("associationSpec", "validFor")) {
      all =
          Stream.concat(
              all,
              memberFailures(
                  "entitySpecRelationship", b -> first(b, "entitySpecRelationship"), member, true));
    }
    all =
        Stream.concat(
            all, memberFailures("relatedParty", b -> first(b, "relatedParty"), "@type", false));
    return all;
  }

  @ParameterizedTest(name = "[{index}] {0}")
  @MethodSource("blocksThatMustBeArraysOfObjects")
  @DisplayName("ID-AC-094: a block that is not an array of objects fails")
  void aBlockThatIsNotAnArrayOfObjectsFails(String block) {
    for (JsonNode bad :
        List.of(
            JSON.getNodeFactory().textNode("x"),
            JSON.getNodeFactory().numberNode(1),
            JSON.getNodeFactory().booleanNode(true),
            JSON.createObjectNode(),
            JSON.createArrayNode().add("x"),
            JSON.createArrayNode().add(1),
            JSON.createArrayNode().addNull(),
            JSON.createArrayNode().add(JSON.createArrayNode()))) {
      ObjectNode body = with(b -> setBlock(b, block, bad.deepCopy()));

      assertThat(violations(body)).as("%s = %s", block, bad).isNotEmpty();
    }
  }

  @ParameterizedTest(name = "[{index}] {0}")
  @MethodSource("blocksThatMustBeArraysOfObjects")
  @DisplayName("ID-AC-094: a block that is null or an empty array does not fail the check")
  void aNullOrEmptyBlockPasses(String block) {
    assertThat(violations(with(b -> setBlock(b, block, JSON.nullNode())))).isEmpty();
    assertThat(violations(with(b -> setBlock(b, block, JSON.createArrayNode())))).isEmpty();
    assertThat(violations(with(b -> setBlock(b, block, null)))).isEmpty();
  }

  static Stream<String> blocksThatMustBeArraysOfObjects() {
    return Stream.of(
        "characteristicValueSpecification",
        "charSpecRelationship",
        "constraint",
        "entitySpecRelationship",
        "intentSpecRelationship");
  }

  /** The two blocks that sit inside a specCharacteristic item are set there, the others on top. */
  private static void setBlock(ObjectNode body, String block, JsonNode value) {
    ObjectNode holder =
        block.equals("characteristicValueSpecification") || block.equals("charSpecRelationship")
            ? first(body, "specCharacteristic")
            : body;
    if (value == null) {
      holder.remove(block);
    } else {
      holder.set(block, value);
    }
  }

  @Test
  @DisplayName("ID-AC-094: every item is judged, not only the first")
  void everyItemIsJudged() {
    ObjectNode body = complete();
    ((com.fasterxml.jackson.databind.node.ArrayNode) body.path("constraint"))
        .add(JSON.createObjectNode().put("id", "k2").put("name", "k2"));

    assertThat(violations(body)).isNotEmpty();
    assertThat(String.join(";", violations(body))).contains("constraint");
  }

  @Test
  @DisplayName("ID-AC-094: members of a block that is not supplied are not asked for")
  void blocksNotSuppliedAreNotAskedFor() {
    ObjectNode body = JSON.createObjectNode();
    body.put("@type", "IntentSpecification");
    body.putObject("expressionSpecification").put("@type", "ExpressionSpecification");
    body.putArray("specCharacteristic");
    body.putArray("relatedParty");

    assertThat(violations(body)).isEmpty();
  }

  @Test
  @DisplayName("ID-AC-094: several failures are all named in the message")
  void severalFailuresAreAllNamed() {
    ObjectNode body = JSON.createObjectNode();
    body.put("@type", "Other");

    assertThatThrownBy(() -> NaasRequiredAttributes.require(body))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("@schemaLocation")
        .hasMessageContaining("expressionSpecification");
  }

  private static Arguments row(String label, Consumer<ObjectNode> change, String member) {
    return Arguments.of(label, change, member);
  }

  private static Arguments pass(String label, Consumer<ObjectNode> change) {
    return Arguments.of(label, change);
  }
}

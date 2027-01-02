package com.intentplatform.intentdefinitionms.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.error.ValidationFailedException;
import java.util.ArrayList;
import java.util.List;

/**
 * The attributes NaaS requires of a DRAFT from {@code In Test} on (ID MS Specification section
 * 3.19, "Attributes NaaS requires"). It reads the body a DRAFT would hold after an edit and lists
 * each requirement it does not meet. It judges the body only: it fetches nothing, so it does not
 * check that a supplied {@code @schemaLocation} is published.
 *
 * <p>A block that is {@code null}, absent or an empty array passes. A block that is not an array of
 * objects fails, and so does a member that is missing, blank or not a string.
 */
final class NaasRequiredAttributes {

  /** The reason of the {@code 422 VALIDATION_FAILED} a failure answers with. */
  static final String REASON = "NAAS_REQUIRED_ATTRIBUTE_INVALID";

  private static final String TYPE = "@type";
  private static final String BASE_SPECIFICATION_TYPE = "IntentSpecification";

  private NaasRequiredAttributes() {}

  /** Throws {@code 422 NAAS_REQUIRED_ATTRIBUTE_INVALID} naming every requirement the body fails. */
  static void require(JsonNode body) {
    List<String> violations = violations(body);
    if (!violations.isEmpty()) {
      throw new ValidationFailedException(
          REASON,
          "A DRAFT at In Test must carry what NaaS requires. Missing or invalid: "
              + String.join("; ", violations)
              + ".");
    }
  }

  /** Each requirement the body does not meet, as a path and what is wrong; empty when it passes. */
  static List<String> violations(JsonNode body) {
    List<String> found = new ArrayList<>();
    if (body == null || !body.isObject()) {
      found.add("the body is not an object");
      return found;
    }
    String type = text(body.get(TYPE));
    if (type == null) {
      found.add(TYPE + " is required");
    } else if (!BASE_SPECIFICATION_TYPE.equals(type) && text(body.get("@schemaLocation")) == null) {
      found.add("@schemaLocation is required when @type is not " + BASE_SPECIFICATION_TYPE);
    }
    JsonNode expression = body.get("expressionSpecification");
    if (expression == null
        || !expression.isObject()
        || !"ExpressionSpecification".equals(text(expression.get(TYPE)))) {
      found.add("expressionSpecification with @type ExpressionSpecification is required");
    }
    JsonNode target = body.get("targetEntitySchema");
    if (isSupplied(target) && (!target.isObject() || text(target.get(TYPE)) == null)) {
      found.add("targetEntitySchema." + TYPE + " must be a non-blank string");
    }
    JsonNode baseType = body.get("@baseType");
    if (isSupplied(baseType) && !"EntitySpecification".equals(text(baseType))) {
      found.add("@baseType must be EntitySpecification");
    }
    for (Item item : items(body, "specCharacteristic", found)) {
      strings(item, found, "valueType", TYPE);
      for (Item value : items(item.node, "characteristicValueSpecification", item.path, found)) {
        strings(value, found, "valueType", TYPE);
      }
      for (Item relationship : items(item.node, "charSpecRelationship", item.path, found)) {
        strings(relationship, found, "name", "parentSpecificationId", "relationshipType", TYPE);
      }
    }
    for (Item item : items(body, "constraint", found)) {
      strings(item, found, "id", "name", TYPE);
    }
    for (Item item : items(body, "entitySpecRelationship", found)) {
      strings(item, found, "relationshipType", "role");
      objects(item, found, "validFor");
      if (objects(item, found, "associationSpec")) {
        strings(
            new Item(item.node.get("associationSpec"), item.path + ".associationSpec"),
            found,
            "id",
            "name",
            TYPE);
      }
    }
    for (Item item : items(body, "intentSpecRelationship", found)) {
      strings(item, found, "id", "name", TYPE);
    }
    for (Item item : items(body, "relatedParty", found)) {
      strings(item, found, TYPE);
    }
    return found;
  }

  private record Item(JsonNode node, String path) {}

  private static List<Item> items(JsonNode holder, String block, List<String> found) {
    return items(holder, block, "", found);
  }

  /** The objects of an array block; a block that is not an array of objects is a failure. */
  private static List<Item> items(
      JsonNode holder, String block, String parent, List<String> found) {
    List<Item> items = new ArrayList<>();
    JsonNode array = holder.get(block);
    String path = parent.isEmpty() ? block : parent + "." + block;
    if (!isSupplied(array)) {
      return items;
    }
    if (!array.isArray()) {
      found.add(path + " must be an array of objects");
      return items;
    }
    for (int i = 0; i < array.size(); i++) {
      if (array.get(i).isObject()) {
        items.add(new Item(array.get(i), path + "[" + i + "]"));
      } else {
        found.add(path + "[" + i + "] must be an object");
      }
    }
    return items;
  }

  private static void strings(Item item, List<String> found, String... members) {
    for (String member : members) {
      if (text(item.node.get(member)) == null) {
        found.add(item.path + "." + member + " must be a non-blank string");
      }
    }
  }

  private static boolean objects(Item item, List<String> found, String member) {
    JsonNode value = item.node.get(member);
    if (value == null || !value.isObject()) {
      found.add(item.path + "." + member + " must be an object");
      return false;
    }
    return true;
  }

  private static boolean isSupplied(JsonNode node) {
    return node != null && !node.isNull() && !node.isMissingNode();
  }

  /** The text of a non-blank string node, or null for anything else. */
  private static String text(JsonNode node) {
    return node != null && node.isTextual() && !node.asText().isBlank() ? node.asText() : null;
  }
}

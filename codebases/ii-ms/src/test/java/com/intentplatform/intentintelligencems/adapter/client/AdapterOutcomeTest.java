package com.intentplatform.intentintelligencems.adapter.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import com.intentplatform.intentintelligencems.adapter.client.AdapterOutcome.FailedClosed;
import com.intentplatform.intentintelligencems.adapter.client.AdapterOutcome.Ok;
import com.intentplatform.intentintelligencems.adapter.client.AdapterOutcome.Unavailable;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What II MS does with a validated response, row by row of the contract's status table (section 5):
 * II-AC-036 (the statuses other than ok), II-AC-037 (a part that is unavailable, unsupported or
 * stale) and plan B18 (an ok answer with a failed part fails closed). The bodies are the contract's
 * own valid response examples, with the status and issues set per case; no body is invented.
 */
class AdapterOutcomeTest {

  private static final String LOOKUP_ERROR = "KNOWLEDGE_LOOKUP_ERROR";
  private static final String LOCATION_UNSUPPORTED = "SEMANTIC_LOCATION_UNSUPPORTED";

  /** The contract's ok answer for the hospital intent, with its ok status and no issues. */
  private static ObjectNode hospital() {
    return (ObjectNode)
        ContractFiles.read(ContractFiles.VALID.resolve("resolve-response-hospital.json"));
  }

  /**
   * The hospital answer with the envelope status set and the issues given as code/severity pairs.
   */
  private static ObjectNode answer(String status, String... codeAndSeverity) {
    ObjectNode body = hospital();
    body.put("status", status);
    ArrayNode issues = ContractFiles.MAPPER.createArrayNode();
    for (int i = 0; i < codeAndSeverity.length; i += 2) {
      ObjectNode issue = ContractFiles.MAPPER.createObjectNode();
      issue.put("code", codeAndSeverity[i]);
      issue.put("severity", codeAndSeverity[i + 1]);
      issues.add(issue);
    }
    body.set("issues", issues);
    return body;
  }

  @TestFactory
  Stream<DynamicTest>
      statusTable_locationNotFoundToSemanticLocationUnsupported_othersToKnowledgeLookupError_okWithFailedPartFailsClosed_unknownStatusIsUnavailable() {
    List<DynamicTest> tests = new ArrayList<>();

    // ok: proceed, with the validated response itself.
    tests.add(
        dynamicTest(
            "ok proceeds with the validated response, for a location request or not",
            () -> {
              for (boolean location : new boolean[] {true, false}) {
                JsonNode body = hospital();
                AdapterOutcome outcome = AdapterOutcome.from(body, location);
                assertThat(outcome).isInstanceOf(Ok.class);
                assertThat(((Ok) outcome).response()).isEqualTo(body);
              }
            }));
    tests.add(
        dynamicTest(
            "ok with an informational issue that names no failed part still proceeds",
            () -> {
              JsonNode body = answer("ok", "domain-note", "info");
              assertThat(AdapterOutcome.from(body, true)).isInstanceOf(Ok.class);
            }));

    // not-found: a location gives SEMANTIC_LOCATION_UNSUPPORTED, anything else the lookup error.
    tests.add(
        dynamicTest(
            "not-found for a location gives SEMANTIC_LOCATION_UNSUPPORTED",
            () ->
                assertFailedClosed(
                    AdapterOutcome.from(answer("not-found"), true), LOCATION_UNSUPPORTED)));
    tests.add(
        dynamicTest(
            "not-found for anything else gives KNOWLEDGE_LOOKUP_ERROR",
            () ->
                assertFailedClosed(AdapterOutcome.from(answer("not-found"), false), LOOKUP_ERROR)));

    // Every other status that is not ok fails closed with the lookup error, a location or not.
    for (String status : List.of("ambiguous", "needs-enrichment", "partial", "pending", "stale")) {
      tests.add(
          dynamicTest(
              status + " fails closed with KNOWLEDGE_LOOKUP_ERROR, even for a location",
              () -> {
                assertFailedClosed(AdapterOutcome.from(answer(status), true), LOOKUP_ERROR);
                assertFailedClosed(AdapterOutcome.from(answer(status), false), LOOKUP_ERROR);
              }));
    }
    tests.add(
        dynamicTest(
            "partial with a truncated issue fails closed with KNOWLEDGE_LOOKUP_ERROR (II-AC-034)",
            () ->
                assertFailedClosed(
                    AdapterOutcome.from(answer("partial", "truncated", "warning"), false),
                    LOOKUP_ERROR)));
    for (String code : List.of("part-unavailable", "unsupported-knowledge", "stale")) {
      tests.add(
          dynamicTest(
              "partial with a "
                  + code
                  + " part fails closed with KNOWLEDGE_LOOKUP_ERROR (II-AC-037)",
              () ->
                  assertFailedClosed(
                      AdapterOutcome.from(answer("partial", code, "warning"), false),
                      LOOKUP_ERROR)));
    }

    // B18: an ok answer that names a failed part fails closed.
    for (String code : List.of("truncated", "part-unavailable", "unsupported-knowledge", "stale")) {
      tests.add(
          dynamicTest(
              "ok with a " + code + " issue fails closed with KNOWLEDGE_LOOKUP_ERROR (plan B18)",
              () -> {
                JsonNode body = answer("ok", code, "warning");
                assertFailedClosed(AdapterOutcome.from(body, false), LOOKUP_ERROR);
                assertFailedClosed(AdapterOutcome.from(body, true), LOOKUP_ERROR);
              }));
    }

    // unavailable and a status the contract does not define: unavailable, never a rejection.
    tests.add(
        dynamicTest(
            "unavailable with kp-failed, the contract's example, is unavailable",
            () ->
                assertUnavailable(
                    example("resolve-response-hospital-unavailable-kp-failed.json"))));
    tests.add(
        dynamicTest(
            "unavailable with still-resolving, the contract's example, is unavailable",
            () ->
                assertUnavailable(
                    example("resolve-response-hospital-unavailable-still-resolving.json"))));
    tests.add(
        dynamicTest(
            "unavailable with neither code is unavailable",
            () -> assertUnavailable(answer("unavailable"))));
    tests.add(
        dynamicTest(
            "a status the contract does not define is unavailable",
            () -> {
              for (String unknown : List.of("delayed", "OK")) {
                assertUnavailable(answer(unknown));
              }
            }));

    return tests.stream();
  }

  private static JsonNode example(String file) {
    return ContractFiles.read(ContractFiles.VALID.resolve(file));
  }

  private static void assertFailedClosed(AdapterOutcome outcome, String reasonCode) {
    assertThat(outcome).isInstanceOf(FailedClosed.class);
    assertThat(((FailedClosed) outcome).reasonCode()).isEqualTo(reasonCode);
  }

  /**
   * An unavailable answer gives the same outcome whether or not the request asked for a location.
   */
  private static void assertUnavailable(JsonNode body) {
    assertThat(AdapterOutcome.from(body, false)).isInstanceOf(Unavailable.class);
    assertThat(AdapterOutcome.from(body, true)).isInstanceOf(Unavailable.class);
  }
}

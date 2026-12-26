package com.intentplatform.intentintelligencems.adapter.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import com.intentplatform.intentintelligencems.adapter.client.ResolveResponseValidator.Verdict;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import tools.jackson.databind.JsonNode;

/**
 * The response check against the contract's own v1 files, read in place and never invented:
 * II-AC-030 (the echo and the major), II-AC-031 (every valid response passes, every invalid one
 * fails) and II-AC-051 (a response of exactly 64 levels is not rejected), plus plan B7 (the
 * packaged schemas are the contract's files). One dynamic test per file, so a new example is picked
 * up without a change here.
 *
 * <p>Only the schema, major and echo rules are slice 1's; the tree, candidate and target rules of
 * the same invalid folder are built in later slices and are left out by their expected rule.
 */
class ResolveResponseValidatorContractTest {

  /** The rules slice 1's validator applies, in the order it applies them. */
  private static final Set<String> SLICE_1_RULES =
      Set.of("RESP_SCHEMA", "RESP_ECHO_MISMATCH", "RESP_MAJOR_VERSION");

  @TestFactory
  Stream<DynamicTest> acceptsEveryValidExamplePairedWithRequest_incDepth64() {
    List<Path> responses = ContractFiles.validResponses();
    List<DynamicTest> tests = new ArrayList<>();
    tests.add(
        dynamicTest(
            "the valid responses include the 64-level body, and each pairs with a request",
            () -> {
              assertThat(responses)
                  .anyMatch(p -> ContractFiles.caseOf(p).equals("box-migration-depth-64"));
              for (Path response : responses) {
                assertThat(ContractFiles.pairedRequest(response, ContractFiles.read(response)))
                    .as("a valid request for %s", response.getFileName())
                    .isPresent();
              }
            }));
    for (Path response : responses) {
      tests.add(
          dynamicTest(
              "accepts " + ContractFiles.caseOf(response),
              () -> {
                JsonNode body = ContractFiles.read(response);
                Path requestFile = ContractFiles.pairedRequest(response, body).orElseThrow();
                Verdict verdict =
                    new ResolveResponseValidator().validate(ContractFiles.read(requestFile), body);
                assertThat(verdict.accepted())
                    .as(
                        "%s against %s: %s",
                        response.getFileName(), requestFile.getFileName(), verdict)
                    .isTrue();
              }));
    }
    return tests.stream();
  }

  @TestFactory
  Stream<DynamicTest> rejectsInvalidExamplesOfRespSchemaEchoMismatchMajorVersion() {
    JsonNode expected = ContractFiles.read(ContractFiles.EXPECTED_FAILURES);
    List<DynamicTest> tests = new ArrayList<>();
    List<String> names = new ArrayList<>();
    expected.propertyNames().forEach(names::add);
    for (String name : names) {
      String rule = expected.get(name).get("rule").asString();
      if (!name.startsWith("resolve-response-") || !SLICE_1_RULES.contains(rule)) {
        continue;
      }
      Path response = ContractFiles.INVALID.resolve(name);
      tests.add(
          dynamicTest(
              "rejects " + ContractFiles.caseOf(response) + " as " + rule,
              () -> {
                JsonNode body = ContractFiles.read(response);
                Path requestFile = ContractFiles.pairedRequest(response, body).orElseThrow();
                Verdict verdict =
                    new ResolveResponseValidator().validate(ContractFiles.read(requestFile), body);
                assertThat(verdict.accepted())
                    .as("%s against %s", response.getFileName(), requestFile.getFileName())
                    .isFalse();
                assertThat(verdict.rule()).isEqualTo(rule);
              }));
    }
    tests.add(
        dynamicTest(
            "the expected failures name each of the three rules, so none is left untested",
            () ->
                assertThat(
                        tests.stream()
                            .map(DynamicTest::getDisplayName)
                            .filter(n -> n.startsWith("rejects "))
                            .toList())
                    .anyMatch(n -> n.endsWith(" as RESP_SCHEMA"))
                    .anyMatch(n -> n.endsWith(" as RESP_ECHO_MISMATCH"))
                    .anyMatch(n -> n.endsWith(" as RESP_MAJOR_VERSION"))));
    return tests.stream();
  }

  @Test
  void packagedSchemaEqualsContractFile() throws IOException {
    List<Path> contractFiles = ContractFiles.files(ContractFiles.SCHEMA_DIR, "resolve-");
    assertThat(contractFiles)
        .extracting(p -> p.getFileName().toString())
        .containsExactly("resolve-request.schema.json", "resolve-response.schema.json");
    for (Path contractFile : contractFiles) {
      String name = contractFile.getFileName().toString();
      try (InputStream packaged =
          ResolveResponseValidatorContractTest.class.getResourceAsStream(
              ContractFiles.PACKAGED_DIR + name)) {
        assertThat(packaged).as("%s on the classpath", name).isNotNull();
        assertThat(packaged.readAllBytes())
            .as("the packaged %s is byte-identical to the contract's file", name)
            .isEqualTo(Files.readAllBytes(contractFile));
      }
    }
  }
}

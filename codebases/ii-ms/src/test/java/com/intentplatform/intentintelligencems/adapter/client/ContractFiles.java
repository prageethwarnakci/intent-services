package com.intentplatform.intentintelligencems.adapter.client;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.dialect.Dialects;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Test access to the Intelligence adapter contract's v1 files, read in place from the contracts
 * folder, never copied: the example bodies, the expected failures and the schemas packaged into the
 * jar. The schemas load by {@code $id} from the classpath through a schema id mapping, with remote
 * fetching off and format assertions on, as the Java profile's version baseline, section 4, sets.
 */
final class ContractFiles {

  static final JsonMapper MAPPER = JsonMapper.builder().build();

  /** Relative to the module directory, which is the working directory of the test run. */
  static final Path CONTRACTS = Path.of("..", "..", "contracts");

  static final Path SCHEMA_DIR = CONTRACTS.resolve("schemas/intelligence-adapter/v1");
  static final Path VALID = CONTRACTS.resolve("examples/intelligence-adapter/v1/valid");
  static final Path INVALID = CONTRACTS.resolve("examples/intelligence-adapter/v1/invalid");
  static final Path EXPECTED_FAILURES =
      CONTRACTS.resolve("conformance/intelligence-adapter/v1/expected-failures.json");

  static final String PACKAGED_DIR = "/contracts/intelligence-adapter/v1/";
  static final String REQUEST_SCHEMA_ID =
      "urn:ime:intelligence-adapter:knowledge:v1:resolve-request";
  static final String RESPONSE_SCHEMA_ID =
      "urn:ime:intelligence-adapter:knowledge:v1:resolve-response";

  private static final String REQUEST_PREFIX = "resolve-request-";
  private static final String RESPONSE_PREFIX = "resolve-response-";

  private ContractFiles() {}

  static JsonNode read(Path file) {
    try {
      return MAPPER.readTree(Files.readAllBytes(file));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + file, e);
    }
  }

  /** The packaged request schema, loaded by its {@code $id}. */
  static Schema requestSchema() {
    return registry().getSchema(SchemaLocation.of(REQUEST_SCHEMA_ID));
  }

  /** The packaged response schema, loaded by its {@code $id}. */
  static Schema responseSchema() {
    return registry().getSchema(SchemaLocation.of(RESPONSE_SCHEMA_ID));
  }

  private static SchemaRegistry registry() {
    Map<String, String> idToClasspath =
        Map.of(
            REQUEST_SCHEMA_ID,
                "classpath:contracts/intelligence-adapter/v1/resolve-request.schema.json",
            RESPONSE_SCHEMA_ID,
                "classpath:contracts/intelligence-adapter/v1/resolve-response.schema.json");
    return SchemaRegistry.withDialect(
        Dialects.getDraft202012(),
        builder ->
            builder
                .schemaRegistryConfig(
                    SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build())
                .schemaLoader(
                    loader ->
                        loader
                            .fetchRemoteResources(false)
                            .schemaIdResolvers(resolvers -> resolvers.mappings(idToClasspath))));
  }

  /** The schema's complaints about {@code body}, as readable lines; empty when it is valid. */
  static List<String> errors(Schema schema, JsonNode body) {
    return schema.validate(body).stream().map(Error::toString).toList();
  }

  /** The JSON files of {@code dir} whose names start with {@code prefix}, in name order. */
  static List<Path> files(Path dir, String prefix) {
    try (Stream<Path> all = Files.list(dir)) {
      return all.filter(p -> p.getFileName().toString().startsWith(prefix))
          .filter(p -> p.getFileName().toString().endsWith(".json"))
          .sorted()
          .toList();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot list " + dir, e);
    }
  }

  static List<Path> validRequests() {
    return files(VALID, REQUEST_PREFIX);
  }

  static List<Path> validResponses() {
    return files(VALID, RESPONSE_PREFIX);
  }

  /** The fixture name without its kind prefix and extension: {@code box-migration-context}. */
  static String caseOf(Path file) {
    String name = file.getFileName().toString();
    String stem = name.substring(0, name.length() - ".json".length());
    return stem.startsWith(REQUEST_PREFIX)
        ? stem.substring(REQUEST_PREFIX.length())
        : stem.substring(RESPONSE_PREFIX.length());
  }

  /**
   * The valid request a response is paired with, as the conformance harness pairs them: the one
   * whose case is the longest prefix of the response's case. A response with no such request, which
   * the harness checks against its schema alone, is paired here with the valid request that has the
   * same {@code requestId} (the shortest case when several do), because II MS always validates a
   * response against the request it sent.
   */
  static Optional<Path> pairedRequest(Path response, JsonNode responseBody) {
    String responseCase = caseOf(response);
    Optional<Path> byPrefix =
        validRequests().stream()
            .filter(r -> responseCase.startsWith(caseOf(r)))
            .max((a, b) -> Integer.compare(caseOf(a).length(), caseOf(b).length()));
    if (byPrefix.isPresent()) {
      return byPrefix;
    }
    String requestId = responseBody.path("requestId").asString();
    return validRequests().stream()
        .filter(r -> requestId.equals(read(r).path("requestId").asString()))
        .min((a, b) -> Integer.compare(caseOf(a).length(), caseOf(b).length()));
  }
}

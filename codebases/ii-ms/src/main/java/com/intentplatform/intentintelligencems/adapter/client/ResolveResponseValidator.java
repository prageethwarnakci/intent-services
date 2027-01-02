package com.intentplatform.intentintelligencems.adapter.client;

import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.dialect.Dialects;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Validates an adapter response in the order the contract sets: the packaged ResolveResponse
 * schema, then the echoed major against the echoed version, then the exact echo of the request's
 * identity. The schema is the contract's own file, packaged into the jar and loaded by its {@code
 * $id} from the classpath, with remote fetching off and format assertions on. It is built once and
 * shared by every call, so the validator is safe to use from many threads.
 */
public final class ResolveResponseValidator {

  private static final String RESPONSE_SCHEMA_ID =
      "urn:ime:intelligence-adapter:knowledge:v1:resolve-response";
  private static final String RESPONSE_SCHEMA_RESOURCE =
      "classpath:contracts/intelligence-adapter/v1/resolve-response.schema.json";

  /** The identity members a response echoes, as JSON pointers (contract section 3, Identity). */
  private static final List<String> ECHOED_MEMBERS =
      List.of(
          "/requestId",
          "/correlationId",
          "/specKey",
          "/intentSpecification/id",
          "/intentSpecification/version",
          "/intentSpecification/major",
          "/intentId",
          "/intentVersion");

  private static final Pattern LEADING_MAJOR = Pattern.compile("^([0-9]+)\\.");

  private final Schema responseSchema;

  /** Loads the packaged schemas by id from the classpath, with remote references off. */
  public ResolveResponseValidator() {
    SchemaRegistry registry =
        SchemaRegistry.withDialect(
            Dialects.getDraft202012(),
            builder ->
                builder
                    .schemaRegistryConfig(
                        SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build())
                    .schemaLoader(
                        loader ->
                            loader
                                .fetchRemoteResources(false)
                                .schemaIdResolvers(
                                    resolvers ->
                                        resolvers.mappings(
                                            Map.of(
                                                RESPONSE_SCHEMA_ID, RESPONSE_SCHEMA_RESOURCE)))));
    this.responseSchema = registry.getSchema(SchemaLocation.of(RESPONSE_SCHEMA_ID));
  }

  /** Checks schema, major version and the echo of the request identity, in that order. */
  public Verdict validate(JsonNode request, JsonNode response) {
    if (!responseSchema.validate(response).isEmpty()) {
      return Verdict.rejected("RESP_SCHEMA");
    }
    if (majorDisagrees(response)) {
      return Verdict.rejected("RESP_MAJOR_VERSION");
    }
    for (String member : ECHOED_MEMBERS) {
      if (!request.at(member).equals(response.at(member))) {
        return Verdict.rejected("RESP_ECHO_MISMATCH");
      }
    }
    return Verdict.ACCEPTED;
  }

  /** True when the echoed major differs from the number before the first dot of the version. */
  private static boolean majorDisagrees(JsonNode response) {
    JsonNode specification = response.path("intentSpecification");
    Matcher leading = LEADING_MAJOR.matcher(specification.path("version").asString(""));
    if (!leading.find()) {
      return false;
    }
    JsonNode major = specification.path("major");
    return !major.isIntegralNumber()
        || !major.bigIntegerValue().equals(new BigInteger(leading.group(1)));
  }

  /**
   * accepted, or the rule that rejected it: RESP_SCHEMA, RESP_ECHO_MISMATCH, RESP_MAJOR_VERSION.
   */
  public record Verdict(boolean accepted, String rule) {

    static final Verdict ACCEPTED = new Verdict(true, null);

    static Verdict rejected(String rule) {
      return new Verdict(false, rule);
    }
  }
}

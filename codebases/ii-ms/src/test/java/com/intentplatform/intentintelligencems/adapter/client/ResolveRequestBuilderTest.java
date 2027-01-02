package com.intentplatform.intentintelligencems.adapter.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import com.intentplatform.intentintelligencems.adapter.binding.AdapterBinding;
import com.intentplatform.intentintelligencems.adapter.client.ResolveRequestBuilder.Freshness;
import com.intentplatform.intentintelligencems.adapter.client.ResolveRequestBuilder.Inputs;
import com.networknt.schema.Schema;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The request II MS builds for an adapter: II-AC-034 (limits.maxCandidates is the binding's),
 * II-AC-037 (never a kind outside the binding's knowledgeKinds), II-AC-059 (no operation member),
 * and II-AC-026 (the ids the caller gave are carried opaque). Every shape is checked against the
 * packaged request schema, plan B10. The inputs of most shapes come from the contract's own valid
 * request examples, read in place, so no body is invented; the builder must reproduce each example
 * from the inputs it was built from.
 */
class ResolveRequestBuilderTest {

  /** Kinds a binding lists beyond what a request asks for: a request asks only for what it uses. */
  private static final List<String> SPARE_KINDS =
      List.of("historical-performance", "spare-domain-kind");

  private static final ResolveRequestBuilder BUILDER = new ResolveRequestBuilder();

  @TestFactory
  Stream<DynamicTest> everyBuiltRequestPassesReqSchemaMajorKindCandidateRules_noOperation() {
    Schema schema = ContractFiles.requestSchema();
    List<DynamicTest> tests = new ArrayList<>();

    // Every valid request example of the contract: scope only, context only, both, a candidate
    // maximum of 3 and of 500, a context at the 64 KiB limit. The builder rebuilds each one.
    for (Path file : ContractFiles.validRequests()) {
      JsonNode example = ContractFiles.read(file);
      tests.add(
          dynamicTest(
              "rebuilds example " + ContractFiles.caseOf(file),
              () -> {
                Case c = Case.of(example, example.has("context"));
                ObjectNode built = checkEveryRule(schema, c);
                // $comment is documentation, not request data: set it aside on a copy.
                ObjectNode expected = (ObjectNode) example.deepCopy();
                expected.remove("$comment");
                assertThat(built).as("the contract's own example").isEqualTo(expected);
              }));
    }

    JsonNode hospital =
        ContractFiles.read(ContractFiles.VALID.resolve("resolve-request-hospital.json"));
    List<String> hospitalKinds = strings(hospital.get("knowledgeRequired"));

    tests.add(
        dynamicTest(
            "kinds narrower than the binding's: only the kinds asked for are sent",
            () -> {
              Case c = Case.of(hospital, false);
              List<String> narrower = hospitalKinds.subList(0, 2);
              Case narrowed = c.withKinds(narrower);
              ObjectNode built = checkEveryRule(schema, narrowed);
              assertThat(strings(built.get("knowledgeRequired"))).isEqualTo(narrower);
              assertThat(narrowed.binding().knowledgeKinds()).containsAll(SPARE_KINDS);
            }));

    tests.add(
        dynamicTest(
            "a kind outside the binding's knowledgeKinds is never sent",
            () -> {
              Case c = Case.of(hospital, false);
              List<String> asked = new ArrayList<>(hospitalKinds);
              asked.add(1, "kind-the-binding-does-not-list");
              Case outside = c.withKinds(asked);
              ObjectNode built = checkEveryRule(schema, outside);
              assertThat(strings(built.get("knowledgeRequired")))
                  .as("the kinds the binding lists, in the order asked")
                  .isEqualTo(hospitalKinds);
            }));

    tests.add(
        dynamicTest(
            "freshness: fresh-required with only the default age, and cached-ok with a kind age",
            () -> {
              Case c = Case.of(hospital, false);
              Freshness onlyDefault = new Freshness("fresh-required", Map.of("default", 0));
              ObjectNode built = checkEveryRule(schema, c.withFreshness(onlyDefault));
              assertThat(built.at("/freshness/mode").asString()).isEqualTo("fresh-required");
              assertThat(built.at("/freshness/maxAgeSeconds/default").intValue()).isZero();
              assertThat(built.at("/freshness/maxAgeSeconds").size()).isEqualTo(1);

              Map<String, Integer> ages = new LinkedHashMap<>();
              ages.put("default", 300);
              ages.put("sla", 3600);
              ages.put("current-performance", 5);
              ObjectNode cached =
                  checkEveryRule(schema, c.withFreshness(new Freshness("cached-ok", ages)));
              assertThat(cached.at("/freshness/mode").asString()).isEqualTo("cached-ok");
              assertThat(cached.at("/freshness/maxAgeSeconds/default").intValue()).isEqualTo(300);
              assertThat(cached.at("/freshness/maxAgeSeconds/sla").intValue()).isEqualTo(3600);
              assertThat(cached.at("/freshness/maxAgeSeconds/current-performance").intValue())
                  .isEqualTo(5);
            }));

    tests.add(
        dynamicTest(
            "limits.maxCandidates is the binding's whatever its size",
            () -> {
              for (int maxCandidates : new int[] {1, 3, 200, 5000}) {
                Case c = Case.of(hospital, false).withMaxCandidates(maxCandidates);
                ObjectNode built = checkEveryRule(schema, c);
                assertThat(built.at("/limits/maxCandidates").intValue()).isEqualTo(maxCandidates);
              }
            }));

    tests.add(
        dynamicTest(
            "ids are carried opaque and the major is the number before the first dot of the version",
            () -> {
              Case c =
                  Case.of(hospital, false)
                      .withIdentity(
                          "Req/AbC_9:é",
                          "Corr-Id.001",
                          "Mixed-Case-Spec_Key",
                          " ISPEC-Mixed_Case/12 ",
                          "12.3",
                          "Intent-0A#7",
                          "V7-Rc",
                          12);
              ObjectNode built = checkEveryRule(schema, c);
              assertThat(built.at("/intentSpecification/id").asString())
                  .isEqualTo(" ISPEC-Mixed_Case/12 ");
              assertThat(built.at("/intentSpecification/version").asString()).isEqualTo("12.3");
              assertThat(built.at("/intentSpecification/major").intValue()).isEqualTo(12);
              assertThat(built.get("intentId").asString()).isEqualTo("Intent-0A#7");
              assertThat(built.get("intentVersion").asString()).isEqualTo("V7-Rc");
            }));

    return tests.stream();
  }

  /**
   * Builds the request for the case and asserts every rule a request must meet. Returns the built
   * request for further checks.
   */
  private static ObjectNode checkEveryRule(Schema schema, Case c) {
    Inputs in = c.inputs();
    AdapterBinding binding = c.binding();
    ObjectNode request = BUILDER.build(binding, in);

    assertThat(ContractFiles.errors(schema, request))
        .as("the built request against the packaged request schema")
        .isEmpty();

    // The call has no operation member and the contract version is in the path, never the body.
    assertThat(request.has("operation")).as("no operation member").isFalse();
    assertThat(request.has("contractVersion")).as("no contractVersion member").isFalse();
    ObjectNode tampered = request.deepCopy();
    tampered.put("operation", "resolve");
    assertThat(ContractFiles.errors(schema, tampered))
        .as("the schema check itself rejects an operation member")
        .isNotEmpty();

    // Identity: the id the caller gave is carried opaque; the requestId is the one given.
    assertThat(request.get("requestId").asString()).isEqualTo(in.requestId());
    assertThat(request.get("correlationId").asString()).isEqualTo(in.correlationId());
    assertThat(request.get("specKey").asString()).isEqualTo(in.specKey());
    assertThat(request.at("/intentSpecification/id").asString()).isEqualTo(in.specificationId());
    assertThat(request.at("/intentSpecification/version").asString())
        .isEqualTo(in.specificationVersion());
    assertThat(request.get("intentId").asString()).isEqualTo(in.intentId());
    assertThat(request.get("intentVersion").asString()).isEqualTo(in.intentVersion());
    assertThat(request.get("purpose").asString()).isEqualTo(in.purpose());

    // Major: the echoed major equals the number before the first dot of the version.
    String version = in.specificationVersion();
    int majorOfVersion = Integer.parseInt(version.substring(0, version.indexOf('.')));
    assertThat(request.at("/intentSpecification/major").intValue()).isEqualTo(majorOfVersion);

    // Kinds: at least one, no repeat, none outside the binding's knowledgeKinds.
    List<String> kinds = strings(request.get("knowledgeRequired"));
    assertThat(kinds).isNotEmpty().doesNotHaveDuplicates();
    assertThat(binding.knowledgeKinds()).containsAll(kinds);

    // Candidates: the binding's maximum.
    assertThat(request.at("/limits/maxCandidates").intValue()).isEqualTo(binding.maxCandidates());

    // Scope and context come from the inputs unchanged; at least one is present.
    if (in.scope() != null) {
      assertThat(request.get("scope")).isEqualTo(in.scope());
    }
    if (in.context() != null) {
      assertThat(request.get("context")).isEqualTo(in.context());
    }
    assertThat(request.has("scope") || request.has("context")).isTrue();

    // A retry builds from the same inputs and sends the same requestId, and the same body.
    assertThat(BUILDER.build(binding, in)).isEqualTo(request);
    return request;
  }

  private static List<String> strings(JsonNode array) {
    List<String> out = new ArrayList<>();
    array.forEach(item -> out.add(item.asString()));
    return out;
  }

  /** The binding and the inputs of one case; derived from a request, so no body is invented. */
  private record Case(AdapterBinding binding, Inputs inputs) {

    static Case of(JsonNode request, boolean acceptsContext) {
      List<String> kinds = new ArrayList<>(strings(request.get("knowledgeRequired")));
      kinds.addAll(SPARE_KINDS);
      int major = request.at("/intentSpecification/major").intValue();
      AdapterBinding binding =
          new AdapterBinding(
              request.get("specKey").asString(),
              major,
              "fixed-domain-capability-adapter",
              "t7",
              "option-a",
              URI.create(
                  "http://fixed-domain-capability-adapter.adapters.svc/intelligence-adapter/v1"),
              "1",
              Duration.ofSeconds(2),
              Duration.ofSeconds(10),
              request.at("/limits/maxCandidates").intValue(),
              List.copyOf(kinds),
              acceptsContext);
      Map<String, Integer> ages = new LinkedHashMap<>();
      request
          .at("/freshness/maxAgeSeconds")
          .properties()
          .forEach(entry -> ages.put(entry.getKey(), entry.getValue().intValue()));
      Inputs inputs =
          new Inputs(
              request.get("requestId").asString(),
              request.get("correlationId").asString(),
              request.get("specKey").asString(),
              request.at("/intentSpecification/id").asString(),
              request.at("/intentSpecification/version").asString(),
              request.get("intentId").asString(),
              request.get("intentVersion").asString(),
              request.get("purpose").asString(),
              strings(request.get("knowledgeRequired")),
              new Freshness(request.at("/freshness/mode").asString(), ages),
              request.get("scope"),
              request.get("context"));
      return new Case(binding, inputs);
    }

    Case withKinds(List<String> kinds) {
      Inputs i = inputs;
      return new Case(
          binding,
          new Inputs(
              i.requestId(),
              i.correlationId(),
              i.specKey(),
              i.specificationId(),
              i.specificationVersion(),
              i.intentId(),
              i.intentVersion(),
              i.purpose(),
              kinds,
              i.freshness(),
              i.scope(),
              i.context()));
    }

    Case withFreshness(Freshness freshness) {
      Inputs i = inputs;
      return new Case(
          binding,
          new Inputs(
              i.requestId(),
              i.correlationId(),
              i.specKey(),
              i.specificationId(),
              i.specificationVersion(),
              i.intentId(),
              i.intentVersion(),
              i.purpose(),
              i.knowledgeRequired(),
              freshness,
              i.scope(),
              i.context()));
    }

    /** New identity for the inputs; the binding follows in specKey and major. */
    Case withIdentity(
        String requestId,
        String correlationId,
        String specKey,
        String specificationId,
        String specificationVersion,
        String intentId,
        String intentVersion,
        int major) {
      Inputs i = inputs;
      Inputs renamed =
          new Inputs(
              requestId,
              correlationId,
              specKey,
              specificationId,
              specificationVersion,
              intentId,
              intentVersion,
              i.purpose(),
              i.knowledgeRequired(),
              i.freshness(),
              i.scope(),
              i.context());
      AdapterBinding b = binding;
      AdapterBinding rebound =
          new AdapterBinding(
              specKey,
              major,
              b.adapterId(),
              b.owner(),
              b.hosting(),
              b.endpoint(),
              b.contractVersion(),
              b.connectTimeout(),
              b.requestTimeout(),
              b.maxCandidates(),
              b.knowledgeKinds(),
              b.acceptsContext());
      return new Case(rebound, renamed);
    }

    Case withMaxCandidates(int maxCandidates) {
      return new Case(
          new AdapterBinding(
              binding.specKey(),
              binding.major(),
              binding.adapterId(),
              binding.owner(),
              binding.hosting(),
              binding.endpoint(),
              binding.contractVersion(),
              binding.connectTimeout(),
              binding.requestTimeout(),
              maxCandidates,
              binding.knowledgeKinds(),
              binding.acceptsContext()),
          inputs);
    }
  }
}

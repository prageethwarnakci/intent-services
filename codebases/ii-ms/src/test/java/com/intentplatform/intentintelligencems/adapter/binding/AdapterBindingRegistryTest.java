package com.intentplatform.intentintelligencems.adapter.binding;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingProperties.DomainCapability;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingProperties.IntelligenceAdapter;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingProperties.Timeouts;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingRegistry.Rejection;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingRegistry.Selection;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingRegistry.Selection.Bound;
import com.intentplatform.intentintelligencems.adapter.binding.AdapterBindingRegistry.Selection.FailedClosed;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Binding selection and validation: II-AC-022, 023, 024, 026, 027 and 079. */
class AdapterBindingRegistryTest {

  private static final String LOOKUP_ERROR = "KNOWLEDGE_LOOKUP_ERROR";
  private static final String HOSPITAL = "hospital-connectivity";
  private static final List<String> KINDS =
      List.of("location-service", "candidate-resources", "capability-metrics");

  private static IntelligenceAdapter adapter(String adapterId, String endpoint) {
    return adapter(adapterId, endpoint, "option-a", null);
  }

  private static IntelligenceAdapter adapter(
      String adapterId, String endpoint, String hosting, Timeouts timeouts) {
    return new IntelligenceAdapter(
        adapterId, "t7", hosting, endpoint, "1", timeouts, 50, KINDS, null);
  }

  private static IntelligenceAdapter adapterWithContractVersion(
      String adapterId, String endpoint, String contractVersion) {
    return new IntelligenceAdapter(
        adapterId, "t7", "option-a", endpoint, contractVersion, null, 50, KINDS, null);
  }

  /** The rules the registry recorded against one specKey's entries. */
  private static List<String> rulesOf(AdapterBindingRegistry registry, String specKey) {
    return registry.rejections().stream()
        .filter(rejection -> specKey.equals(rejection.specKey()))
        .map(Rejection::rule)
        .toList();
  }

  private static DomainCapability entry(
      String specKey, Integer major, IntelligenceAdapter intelligenceAdapter) {
    return new DomainCapability(specKey, major, intelligenceAdapter);
  }

  private static AdapterBindingRegistry registry(DomainCapability... entries) {
    return new AdapterBindingRegistry(new AdapterBindingProperties(List.of(entries)));
  }

  private static Bound bound(Selection selection) {
    assertThat(selection).isInstanceOf(Bound.class);
    return (Bound) selection;
  }

  /** Two intents of one major track, as II-AC-026 words them; only specKey and version select. */
  private record Intent(String specificationId, String specKey, String version) {}

  @Test
  void selectsByMajorThenSpecKeyDefault_idOpaque() {
    AdapterBindingRegistry registry =
        registry(
            entry(HOSPITAL, 1, adapter("hospital-major-1", "https://hospital-1.intent.svc/v1")),
            entry(HOSPITAL, 2, adapter("hospital-major-2", "https://hospital-2.intent.svc/v1")),
            entry(HOSPITAL, null, adapter("hospital-default", "https://hospital-0.intent.svc/v1")),
            entry("other-spec", 1, adapter("other-major-1", "https://other-1.intent.svc/v1")));

    Bound majorOne = bound(registry.select(HOSPITAL, "1.4"));
    assertThat(majorOne.major()).isEqualTo(1);
    assertThat(majorOne.binding().adapterId()).isEqualTo("hospital-major-1");
    assertThat(majorOne.binding().endpoint().toString())
        .isEqualTo("https://hospital-1.intent.svc/v1");

    // A minor version change keeps the binding.
    assertThat(registry.select(HOSPITAL, "1.9")).isEqualTo(majorOne);

    Bound majorTwo = bound(registry.select(HOSPITAL, "2.3"));
    assertThat(majorTwo.major()).isEqualTo(2);
    assertThat(majorTwo.binding().adapterId()).isEqualTo("hospital-major-2");

    // Major 3 has no entry of its own: the specKey default serves it, and the major is still 3.
    Bound majorThree = bound(registry.select(HOSPITAL, "3.1"));
    assertThat(majorThree.major()).isEqualTo(3);
    assertThat(majorThree.binding().adapterId()).isEqualTo("hospital-default");
    assertThat(majorThree.binding().major()).isNull();

    // The whole number before the first dot is the major, not its first digit.
    assertThat(bound(registry.select(HOSPITAL, "12.3")).major()).isEqualTo(12);

    // Another specKey never borrows this specKey's bindings.
    assertThat(bound(registry.select("other-spec", "1.1")).binding().adapterId())
        .isEqualTo("other-major-1");

    // II-AC-026: the specification id is correlation only; it differs and the binding does not.
    Intent first = new Intent("spec-id-prod-7f3a", HOSPITAL, "1.4");
    Intent second = new Intent("spec-id-prod-91c0", HOSPITAL, "1.4");
    assertThat(registry.select(second.specKey(), second.version()))
        .isEqualTo(registry.select(first.specKey(), first.version()))
        .isEqualTo(majorOne);
  }

  @Test
  void noBindingOrNoAdapter_failsClosedNoCall() {
    AdapterBindingRegistry registry =
        registry(
            entry(HOSPITAL, 1, adapter("hospital-major-1", "https://hospital-1.intent.svc/v1")),
            entry("no-adapter-spec", 1, null),
            entry(
                "no-adapter-spec",
                null,
                adapter("no-adapter-default", "https://no-adapter-0.intent.svc/v1")));

    // Major 2 has no entry and no default: no call, and never major 1's binding.
    assertThat(registry.select(HOSPITAL, "2.1"))
        .isEqualTo(new FailedClosed(LOOKUP_ERROR, "LOOKUP_NO_BINDING"));

    // A specKey with no entry at all.
    assertThat(registry.select("unknown-spec", "1.1"))
        .isEqualTo(new FailedClosed(LOOKUP_ERROR, "LOOKUP_NO_BINDING"));

    // An entry for the major with no intelligenceAdapter fails closed; the default does not rescue
    // it.
    assertThat(registry.select("no-adapter-spec", "1.1"))
        .isEqualTo(new FailedClosed(LOOKUP_ERROR, "LOOKUP_NO_ADAPTER"));
    assertThat(bound(registry.select("no-adapter-spec", "2.1")).binding().adapterId())
        .isEqualTo("no-adapter-default");

    // No configuration at all.
    assertThat(
            new AdapterBindingRegistry(new AdapterBindingProperties(List.of()))
                .select(HOSPITAL, "1.1"))
        .isEqualTo(new FailedClosed(LOOKUP_ERROR, "LOOKUP_NO_BINDING"));
  }

  @Test
  void rejectsSuffixAddressHostingAndTimeoutsOver2s10s_accepts10sExactly_defaults2s10s() {
    String shared = "https://shared.intent.svc/v1";
    Duration twoSeconds = Duration.ofSeconds(2);
    Duration tenSeconds = Duration.ofSeconds(10);
    AdapterBindingRegistry registry =
        registry(
            // Accepted: no timeouts (defaults), exactly the limits, and values below them.
            entry("defaults", 1, adapter("defaults-adapter", "https://defaults.intent.svc/v1")),
            entry(
                "exact-limits",
                1,
                adapter(
                    "exact-adapter",
                    "https://exact.intent.svc/v1",
                    "option-a",
                    new Timeouts(twoSeconds, tenSeconds))),
            entry(
                "below-limits",
                1,
                adapter(
                    "below-adapter",
                    "https://below.intent.svc/v1",
                    "option-a",
                    new Timeouts(Duration.ofSeconds(1), Duration.ofSeconds(5)))),
            // Rejected: the endpoint path does not end in /v{contractVersion}.
            entry("wrong-suffix", 1, adapter("suffix-adapter", "https://suffix.intent.svc/v2")),
            entry("no-suffix", 1, adapter("no-suffix-adapter", "https://nosuffix.intent.svc/api")),
            // Rejected: hosting other than option-a.
            entry(
                "wrong-hosting",
                1,
                adapter("hosting-adapter", "https://hosting.intent.svc/v1", "option-b", null)),
            // Rejected: two majors of one specKey at the same address (the default counts too).
            entry("shared-address", 1, adapter("shared-adapter-1", shared)),
            entry("shared-address", 2, adapter("shared-adapter-2", shared)),
            // Accepted: another specKey at an address the specKey above uses.
            entry("other-spec-same-address", 1, adapter("other-adapter", shared)),
            // Rejected: connection timeout over 2 s, request timeout over 10 s.
            entry(
                "slow-connect",
                1,
                adapter(
                    "connect-adapter",
                    "https://connect.intent.svc/v1",
                    "option-a",
                    new Timeouts(Duration.ofMillis(2_001), tenSeconds))),
            entry(
                "slow-request",
                1,
                adapter(
                    "request-adapter",
                    "https://request.intent.svc/v1",
                    "option-a",
                    new Timeouts(twoSeconds, Duration.ofMillis(10_001)))),
            // A rejected major gets no fallback to the specKey default.
            entry(
                "rejected-major",
                2,
                adapter("rejected-adapter", "https://rejected.intent.svc/v1", "option-b", null)),
            entry(
                "rejected-major",
                null,
                adapter("rejected-default", "https://rejected-0.intent.svc/v1")));

    // II-AC-079: no timeouts means 2 s to connect and 10 s for the request.
    AdapterBinding defaults = bound(registry.select("defaults", "1.1")).binding();
    assertThat(defaults.connectTimeout()).isEqualTo(twoSeconds);
    assertThat(defaults.requestTimeout()).isEqualTo(tenSeconds);

    // A request timeout of exactly 10 s, and a connection timeout of exactly 2 s, are accepted.
    AdapterBinding exact = bound(registry.select("exact-limits", "1.1")).binding();
    assertThat(exact.connectTimeout()).isEqualTo(twoSeconds);
    assertThat(exact.requestTimeout()).isEqualTo(tenSeconds);

    // Values below the limits are kept as configured, not raised to the defaults.
    AdapterBinding below = bound(registry.select("below-limits", "1.1")).binding();
    assertThat(below.connectTimeout()).isEqualTo(Duration.ofSeconds(1));
    assertThat(below.requestTimeout()).isEqualTo(Duration.ofSeconds(5));

    assertThat(bound(registry.select("other-spec-same-address", "1.1")).binding().adapterId())
        .isEqualTo("other-adapter");

    // II-AC-024 and 079: each rejected binding fails its major track closed, with no call.
    FailedClosed rejected = new FailedClosed(LOOKUP_ERROR, "LOOKUP_BINDING_REJECTED");
    for (String specKey :
        List.of(
            "wrong-suffix",
            "no-suffix",
            "wrong-hosting",
            "shared-address",
            "slow-connect",
            "slow-request")) {
      assertThat(registry.select(specKey, "1.1")).as(specKey).isEqualTo(rejected);
    }
    assertThat(registry.select("shared-address", "2.1")).isEqualTo(rejected);
    assertThat(registry.select("rejected-major", "2.1")).isEqualTo(rejected);
    assertThat(bound(registry.select("rejected-major", "3.1")).binding().adapterId())
        .isEqualTo("rejected-default");

    assertThat(registry.rejections())
        .containsExactlyInAnyOrder(
            new Rejection("wrong-suffix", 1, "BINDING_ENDPOINT_SUFFIX"),
            new Rejection("no-suffix", 1, "BINDING_ENDPOINT_SUFFIX"),
            new Rejection("wrong-hosting", 1, "BINDING_HOSTING"),
            new Rejection("shared-address", 1, "BINDING_SHARED_ADDRESS"),
            new Rejection("shared-address", 2, "BINDING_SHARED_ADDRESS"),
            new Rejection("slow-connect", 1, "BINDING_TIMEOUTS"),
            new Rejection("slow-request", 1, "BINDING_TIMEOUTS"),
            new Rejection("rejected-major", 2, "BINDING_HOSTING"));
  }

  // CR-003. The contract fixes the binding's contractVersion at "1" (section 2 field table), and
  // the
  // validator always uses the v1 response schema, so a binding for another contract major would be
  // validated against the wrong schema. The conformance harness has no rule id for this check: the
  // label BINDING_CONTRACT_VERSION is this service's own, like BINDING_TIMEOUTS.
  @Test
  void contractVersionNotExactly1_rejected_exactly1Accepted() {
    AdapterBindingRegistry registry =
        registry(
            entry(
                "version-one",
                1,
                adapterWithContractVersion(
                    "version-one-adapter", "https://one.intent.svc/v1", "1")),
            // Each endpoint ends in /v{contractVersion}, so the contract version is the only fault.
            entry(
                "version-two",
                1,
                adapterWithContractVersion(
                    "version-two-adapter", "https://two.intent.svc/v2", "2")),
            entry(
                "version-one-zero",
                1,
                adapterWithContractVersion(
                    "version-one-zero-adapter", "https://onezero.intent.svc/v1.0", "1.0")),
            entry(
                "version-zero-one",
                1,
                adapterWithContractVersion(
                    "version-zero-one-adapter", "https://zeroone.intent.svc/v01", "01")),
            entry(
                "version-empty",
                1,
                adapterWithContractVersion(
                    "version-empty-adapter", "https://empty.intent.svc/v", "")),
            // No contract version at all: the endpoint suffix cannot be checked either.
            entry(
                "version-null",
                1,
                adapterWithContractVersion(
                    "version-null-adapter", "https://null.intent.svc/v1", null)));

    Bound accepted = bound(registry.select("version-one", "1.1"));
    assertThat(accepted.binding().contractVersion()).isEqualTo("1");
    assertThat(rulesOf(registry, "version-one")).isEmpty();

    FailedClosed rejected = new FailedClosed(LOOKUP_ERROR, "LOOKUP_BINDING_REJECTED");
    for (String specKey :
        List.of(
            "version-two",
            "version-one-zero",
            "version-zero-one",
            "version-empty",
            "version-null")) {
      assertThat(registry.select(specKey, "1.1")).as(specKey).isEqualTo(rejected);
      assertThat(rulesOf(registry, specKey)).as(specKey).contains("BINDING_CONTRACT_VERSION");
    }
    for (String specKey :
        List.of("version-two", "version-one-zero", "version-zero-one", "version-empty")) {
      assertThat(rulesOf(registry, specKey))
          .as(specKey)
          .containsExactly("BINDING_CONTRACT_VERSION");
    }
  }

  // CR-004. The call goes to {endpoint}/knowledge (contract section 3), so the endpoint must be an
  // absolute http or https URI with a host and no user information or fragment; otherwise
  // HttpRequest
  // throws after the token was issued. A query is allowed: the conformance harness accepts
  // ${HOST}/knowledge/v1?trace=on (it reads the suffix from the URL path), and the client appends
  // /knowledge to the path and keeps the query. Each endpoint below ends in /v1, so the form of the
  // endpoint is the only fault. The harness has no separate rule for the form: it files an unusable
  // endpoint under BINDING_ENDPOINT_SUFFIX, as this does.
  @ParameterizedTest
  @ValueSource(
      strings = {"ftp://h/v1", "http://h/v1#f", "http://u:p@h/v1", "http://u@h/v1", "file:///v1"})
  void endpointNotAnAbsoluteHttpOrHttpsUriWithAHost_rejected(String endpoint) {
    AdapterBindingRegistry registry =
        registry(entry("form-spec", 1, adapter("form-adapter", endpoint)));

    assertThat(registry.select("form-spec", "1.1"))
        .as(endpoint)
        .isEqualTo(new FailedClosed(LOOKUP_ERROR, "LOOKUP_BINDING_REJECTED"));
    assertThat(registry.rejections())
        .as(endpoint)
        .containsExactly(new Rejection("form-spec", 1, "BINDING_ENDPOINT_SUFFIX"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://localhost:8089/v1",
        "http://localhost/v1",
        "http://h/v1?x=1",
        "http://10.0.0.7:8080/kp/v1",
        "https://h.intent.svc/v1",
        "https://h.intent.svc:8443/kp/v1"
      })
  void plainHttpAndHttpsEndpoints_accepted(String endpoint) {
    AdapterBindingRegistry registry =
        registry(entry("form-spec", 1, adapter("form-adapter", endpoint)));

    assertThat(bound(registry.select("form-spec", "1.1")).binding().endpoint().toString())
        .isEqualTo(endpoint);
    assertThat(registry.rejections()).isEmpty();
  }

  @Test
  void versionNotMajorDotMinor_selectsNothing() {
    AdapterBindingRegistry registry =
        registry(
            entry(HOSPITAL, 1, adapter("hospital-major-1", "https://hospital-1.intent.svc/v1")),
            entry(HOSPITAL, null, adapter("hospital-default", "https://hospital-0.intent.svc/v1")));

    // The default would serve any major, so a version that is not <major>.<minor> must not reach
    // it.
    FailedClosed invalid = new FailedClosed(LOOKUP_ERROR, "LOOKUP_VERSION_INVALID");
    for (String version :
        java.util.Arrays.asList(
            null, "", " ", "1", "v1", "v1.2", "1.", ".2", "1.x", "1.2.3", " 1.2", "1.2 ", "0.1",
            "01.2", "-1.2", "1.-2")) {
      assertThat(registry.select(HOSPITAL, version)).as("version %s", version).isEqualTo(invalid);
    }

    // A well-formed version selects, with the whole number before the first dot as the major.
    assertThat(bound(registry.select(HOSPITAL, "1.2")).major()).isEqualTo(1);
    assertThat(bound(registry.select(HOSPITAL, "10.20")).major()).isEqualTo(10);
  }
}

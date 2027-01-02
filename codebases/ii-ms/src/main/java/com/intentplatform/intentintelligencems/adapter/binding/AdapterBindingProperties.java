package com.intentplatform.intentintelligencems.adapter.binding;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The domainCapability entries as configured, before any check. Validation is the registry's job: a
 * malformed entry is carried here unchanged so that it can be rejected and reported there.
 */
@ConfigurationProperties(prefix = "intent.adapter")
public record AdapterBindingProperties(List<DomainCapability> domainCapabilities) {

  public AdapterBindingProperties {
    domainCapabilities = domainCapabilities == null ? List.of() : List.copyOf(domainCapabilities);
  }

  /** One entry: the specKey, its major (null for the specKey default) and the adapter binding. */
  public record DomainCapability(
      String specKey, Integer major, IntelligenceAdapter intelligenceAdapter) {}

  /** The binding fields under domainCapability.intelligenceAdapter (contract section 2). */
  public record IntelligenceAdapter(
      String adapterId,
      String owner,
      String hosting,
      String endpoint,
      String contractVersion,
      Timeouts timeouts,
      Integer maxCandidates,
      List<String> knowledgeKinds,
      Boolean acceptsContext) {}

  /** Connection and request timeouts; a null Timeouts means the 2 s and 10 s defaults. */
  public record Timeouts(Duration connect, Duration request) {}
}

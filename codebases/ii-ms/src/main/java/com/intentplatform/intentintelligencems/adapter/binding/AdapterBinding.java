package com.intentplatform.intentintelligencems.adapter.binding;

import java.net.URI;
import java.time.Duration;
import java.util.List;

/**
 * A binding that passed validation, with its timeouts resolved to the configured value or the
 * default. {@code major} is null for the specKey default, which serves every major without an entry
 * of its own. The registry is the only producer, so a holder never sees an unvalidated binding.
 */
public record AdapterBinding(
    String specKey,
    Integer major,
    String adapterId,
    String owner,
    String hosting,
    URI endpoint,
    String contractVersion,
    Duration connectTimeout,
    Duration requestTimeout,
    int maxCandidates,
    List<String> knowledgeKinds,
    boolean acceptsContext) {

  public AdapterBinding {
    knowledgeKinds = List.copyOf(knowledgeKinds);
  }
}

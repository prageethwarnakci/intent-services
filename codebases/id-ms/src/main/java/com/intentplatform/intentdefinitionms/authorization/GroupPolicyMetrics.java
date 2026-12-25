package com.intentplatform.intentdefinitionms.authorization;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Registers the policy-version info metric, in the style of {@code IdMsMetricsService}: a gauge
 * named {@value #POLICY_INFO_METRIC}, value {@code 1}, with the single tag {@code hash} holding
 * {@link GroupPolicy#policyVersion()}. Constructing the class registers the gauge, so the metric
 * can be tested without a JPA repository.
 */
public final class GroupPolicyMetrics {

  public static final String POLICY_INFO_METRIC = "id_ms_group_authorization_policy_info";

  public GroupPolicyMetrics(MeterRegistry meterRegistry, GroupPolicy policy) {
    // An info metric is a constant 1 whose label carries the information. The registry holds the
    // policy strongly so the series never turns NaN if nothing else references the policy.
    Gauge.builder(POLICY_INFO_METRIC, policy, ignored -> 1.0)
        .description("Constant 1; the hash tag is the sha256 of the group rules file in force.")
        .tag("hash", policy.policyVersion())
        .strongReference(true)
        .register(meterRegistry);
  }
}

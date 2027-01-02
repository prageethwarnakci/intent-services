// Test-only bindings, domainCapability entries and adapter deployment histories. Each builder
// returns a new object, so a test can change its copy freely.
import type { DeploymentRecord, DomainCapabilityEntry, IntelligenceAdapterBinding } from "../../src/types.ts";
import { valueAt } from "./json.ts";

/** Every target the v1 valid fixtures return, per kind (hospital and box-migration). */
export const FIXTURE_TARGETS = {
  optimiser: ["t7-gurobi-optimiser", "optimiser"],
  orchestrator: ["t7-network-orchestrator", "manual-field-planner"],
  observer: ["t7-observability-platform"],
} as const;

/**
 * A valid option-a, contract v1 binding that allows every fixture target. Its maxCandidates (200)
 * and knowledgeKinds agree with the hospital resolve request; use bindingFor for any other request.
 */
export function adapterBinding(overrides: Partial<IntelligenceAdapterBinding> = {}): IntelligenceAdapterBinding {
  return {
    adapterId: "hospital-kp-adapter",
    owner: "t7",
    hosting: "option-a",
    endpoint: "https://hospital-kp-adapter.kp-adapters.svc.cluster.local/knowledge/v1",
    contractVersion: "1",
    maxCandidates: 200,
    knowledgeKinds: [
      "location-service",
      "candidate-resources",
      "capability-metrics",
      "current-performance",
      "sla",
      "target-references",
      "profile",
    ],
    allowedTargets: {
      optimiser: [...FIXTURE_TARGETS.optimiser],
      orchestrator: [...FIXTURE_TARGETS.orchestrator],
      observer: [...FIXTURE_TARGETS.observer],
    },
    timeouts: { connectMs: 500, requestMs: 3000 },
    ...overrides,
  };
}

/**
 * A binding that agrees with `request`: II MS sends the binding's maximum as limits.maxCandidates and
 * asks only for kinds in knowledgeKinds (contract sections 2 and 4), so here both come from the
 * request and only the rule under test can fail. A member the request lacks keeps the default.
 */
export function bindingFor(
  request: unknown,
  overrides: Partial<IntelligenceAdapterBinding> = {},
): IntelligenceAdapterBinding {
  const maxCandidates = valueAt(request, "/limits/maxCandidates");
  const kinds = valueAt(request, "/knowledgeRequired");
  return adapterBinding({
    ...(typeof maxCandidates === "number" ? { maxCandidates } : {}),
    ...(Array.isArray(kinds)
      ? { knowledgeKinds: kinds.filter((kind): kind is string => typeof kind === "string") }
      : {}),
    ...overrides,
  });
}

export interface EntryFields {
  readonly specKey?: string;
  /** Omit for the specKey default entry. */
  readonly major?: number;
  readonly deploymentId?: string;
  /** Binding field overrides; `null` builds an entry with no intelligenceAdapter. */
  readonly adapter?: Partial<IntelligenceAdapterBinding> | null;
}

/** A domainCapability entry; with no `major` it is the specKey default. */
export function entry(fields: EntryFields = {}): DomainCapabilityEntry {
  const built: {
    specKey: string;
    major?: number;
    deploymentId: string;
    intelligenceAdapter?: IntelligenceAdapterBinding;
  } = {
    specKey: fields.specKey ?? "hospital-surgical-slice-spec",
    deploymentId: fields.deploymentId ?? "dep-hospital-kp-1",
  };
  if (fields.major !== undefined) built.major = fields.major;
  if (fields.adapter !== null) built.intelligenceAdapter = adapterBinding(fields.adapter ?? {});
  return built;
}

/** An adapter deployment history record; with no `unboundAt` it is active. */
export function deployment(fields: Partial<DeploymentRecord> = {}): DeploymentRecord {
  return {
    deploymentId: "dep-hospital-kp-0",
    adapterId: "hospital-kp-adapter",
    boundAt: "2026-12-01T00:00:00Z",
    ...fields,
  };
}

/** The instant a record in the reuse-window tests was unbound. */
export const UNBOUND_AT = "2026-12-03T10:00:00Z";

/** RFC 3339 instant `seconds` after UNBOUND_AT (fractions allowed). */
export function afterUnbound(seconds: number): string {
  return new Date(Date.parse(UNBOUND_AT) + seconds * 1000).toISOString();
}

/** A fixed admission instant for tests where the reuse window plays no part. */
export const NOW = "2026-12-03T12:00:00Z";

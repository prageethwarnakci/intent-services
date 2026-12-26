// Public types of the contract-conformance harness for the Intelligence Adapter Contract:
// Knowledge Resolution, contract major v1. Every checker returns plain data in these shapes, so the
// live-adapter suites can reuse the same yardstick.
import type { RuleId } from "./rules.ts";

export type { RuleDefinition, RuleId } from "./rules.ts";

export interface Violation {
  readonly rule: RuleId;
  /** JSON Pointer into the checked value, for example "/intentSpecification/major". */
  readonly path: string;
  /** Short plain text; never the checked body. */
  readonly message: string;
  /** The Ajv keyword, schema rules only. */
  readonly keyword?: string;
}

export interface CheckResult {
  /** True if and only if `violations` is empty. */
  readonly ok: boolean;
  readonly violations: readonly Violation[];
}

/** One schema error, already reduced to what a violation may carry. */
export interface SchemaError {
  readonly keyword: string;
  readonly path: string;
  readonly message: string;
}

/** A compiled schema: the errors of one value, empty when the value passes. */
export type SchemaCheck = (value: unknown) => readonly SchemaError[];

/**
 * The compiled v1 request and response schemas. Obtain one from createSchemaSet or loadSchemaSet
 * and pass it to the checkers; its members are the harness's own.
 */
export interface SchemaSet {
  readonly request: SchemaCheck;
  readonly response: SchemaCheck;
  /**
   * Ajv's strict-mode notes (strictTypes) raised while compiling. They are kept here, not printed,
   * because the published schemas leave `type` implicit under `if`, `then` and `not` by design.
   */
  readonly compileNotes: readonly string[];
}

export interface IntelligenceAdapterBinding {
  readonly adapterId: string;
  readonly owner: string;
  readonly hosting: string;
  readonly endpoint: string;
  readonly contractVersion: string;
  readonly maxCandidates: number;
  readonly knowledgeKinds: readonly string[];
  /** True when the adapter reads the intent's context (contract section 2); absent means false. No rule checks it. */
  readonly acceptsContext?: boolean;
  readonly allowedTargets: {
    readonly optimiser?: readonly string[];
    readonly orchestrator?: readonly string[];
    readonly observer?: readonly string[];
  };
  readonly timeouts?: unknown;
}

export interface DomainCapabilityEntry {
  readonly specKey: string;
  /** Absent: the specKey default. */
  readonly major?: number;
  /** Harness-only: names the adapter deployment the entry points to. */
  readonly deploymentId: string;
  readonly intelligenceAdapter?: IntelligenceAdapterBinding;
}

export interface DeploymentRecord {
  readonly deploymentId: string;
  readonly adapterId: string;
  /** The harness timestamp profile (RFC 3339, no leap second). */
  readonly boundAt: string;
  /** The harness timestamp profile; absent while active. */
  readonly unboundAt?: string;
}

export interface BindingCheckResult extends CheckResult {
  /** Indexes into the checked entries, ascending. */
  readonly rejected: readonly number[];
}

export type Selection =
  | { readonly kind: "bound"; readonly entry: DomainCapabilityEntry }
  | { readonly kind: "fail-closed"; readonly reason: "KNOWLEDGE_LOOKUP_ERROR"; readonly rule: RuleId };

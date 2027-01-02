// The public API of the contract-conformance harness: pure reference checkers for the
// Intelligence Adapter Contract: Knowledge Resolution, contract major v1, for reuse by the
// live-adapter and II MS suites.
export { checkBindings } from "./binding.ts";
export { selectBinding } from "./lookup.ts";
export { checkPair, checkResponseSchema } from "./pair.ts";
export { checkRequest } from "./request.ts";
export { RULES } from "./rules.ts";
export { createSchemaSet, loadSchemaSet } from "./schemas.ts";
export type {
  BindingCheckResult,
  CheckResult,
  DeploymentRecord,
  DomainCapabilityEntry,
  IntelligenceAdapterBinding,
  RuleDefinition,
  RuleId,
  SchemaSet,
  Selection,
  Violation,
} from "./types.ts";

// The rules the harness checks, in their stable reporting order. "Contract" is the Intelligence
// Adapter Contract: Knowledge Resolution; each rule names the contract sections and II MS
// acceptance criteria that back it, so a reader can check the yardstick against its source.
import { comparePointers } from "./json.ts";
import type { CheckResult, Violation } from "./types.ts";

export interface RuleDefinition {
  readonly id: string;
  /** Contract sections that state the rule. */
  readonly contract: string;
  /** II MS acceptance criteria the rule supports; empty when the published schema alone backs it. */
  readonly acceptance: readonly string[];
  /** What the rule rejects, in one phrase. */
  readonly rejects: string;
}

export const RULES = [
  {
    id: "REQ_DEPTH_LIMIT",
    contract: "section 8 Size, depth and time",
    acceptance: ["II-AC-051"],
    rejects: "a request nested deeper than 64 levels of objects and arrays, the root counting as 1",
  },
  {
    id: "REQ_SCHEMA",
    contract: "section 3 Call, section 3 Versioning, section 4",
    acceptance: ["II-AC-059"],
    rejects: "a request that fails the v1 ResolveRequest schema",
  },
  {
    id: "REQ_MAJOR_VERSION",
    contract: "section 2, section 3 Outcomes",
    acceptance: ["II-AC-022"],
    rejects: "a request whose major differs from the number before the first dot of its version",
  },
  {
    id: "REQ_CONTEXT_SIZE_LIMIT",
    contract: "section 4 Rules for the context",
    acceptance: ["II-AC-061"],
    rejects: "a request whose context is over 65,536 bytes as compact UTF-8 JSON",
  },
  {
    id: "REQ_CANDIDATE_MAXIMUM",
    contract: "section 2 binding fields, section 4",
    acceptance: ["II-AC-034"],
    rejects: "a request whose limits.maxCandidates differs from the binding's maxCandidates",
  },
  {
    id: "REQ_KNOWLEDGE_KIND",
    contract: "section 2 binding fields, section 4",
    acceptance: ["II-AC-037"],
    rejects: "a request asking for a knowledge kind not in the binding's knowledgeKinds",
  },
  {
    id: "RESP_DEPTH_LIMIT",
    contract: "section 8 Size, depth and time",
    acceptance: ["II-AC-051"],
    rejects: "a response nested deeper than 64 levels of objects and arrays, the root counting as 1",
  },
  {
    id: "RESP_SCHEMA",
    contract: "section 3 Call, section 8 Schema",
    acceptance: ["II-AC-031", "II-AC-059"],
    rejects: "a response that fails the v1 ResolveResponse schema",
  },
  {
    id: "RESP_ECHO_MISMATCH",
    contract: "section 3 Identity, section 8 Echo",
    acceptance: ["II-AC-030"],
    rejects: "an echoed identity field that differs from the request",
  },
  {
    id: "RESP_MAJOR_VERSION",
    contract: "section 8 Echo",
    acceptance: ["II-AC-030"],
    rejects: "an echoed major that differs from the number before the first dot of the echoed version",
  },
  {
    id: "RESP_CANDIDATE_MAXIMUM",
    contract: "section 4 Rules, section 8 Candidates",
    acceptance: ["II-AC-034"],
    rejects:
      "a response with more nodes than the request's limits.maxCandidates, counting every node at any depth and each repeat",
  },
  {
    id: "RESP_TRUNCATED_NOT_PARTIAL",
    contract: "section 4 Rules",
    acceptance: ["II-AC-034"],
    rejects: "a response with a truncated issue whose completeness is not partial",
  },
  {
    id: "RESP_STATUS_SEVERITY",
    contract: "section 4 Rules, section 5",
    acceptance: ["II-AC-036", "II-AC-037"],
    rejects: "a partial or degraded answer whose status is less severe than partial",
  },
  {
    id: "RESP_TARGET_NOT_ALLOWED",
    contract: "section 8 Target references",
    acceptance: ["II-AC-035"],
    rejects:
      "a target reference, on a node at any depth or in knowledge.profile, not in the binding's allowedTargets for its kind",
  },
  {
    id: "RESP_SLA_UNKNOWN_TARGET",
    contract: "section 4 Rules, section 8 Tree",
    acceptance: ["II-AC-043"],
    rejects:
      "an sla key on a node at any depth, or a key inside a knowledge.profile.classSla entry, that is not a name in knowledge.profile.targetNames",
  },
  {
    id: "RESP_NODE_CONFLICT",
    contract: "section 4 Rules, section 8 Tree",
    acceptance: ["II-AC-043", "II-AC-058"],
    rejects:
      "a repeat of a resourceId whose node differs from its first occurrence in depth-first pre-order, with resource ids compared with ASCII letters folded",
  },
  {
    id: "RESP_NODE_CYCLE",
    contract: "section 4 Rules, section 8 Tree",
    acceptance: ["II-AC-043", "II-AC-058"],
    rejects:
      "a node whose resourceId is also the resourceId of one of its ancestors, with resource ids compared with ASCII letters folded",
  },
  {
    id: "RESP_CONTAINMENT_UNRESOLVED",
    contract: "section 4 Rules, section 8 Tree",
    acceptance: ["II-AC-055", "II-AC-058"],
    rejects:
      "a containment link, on a placed node, whose resourceId names no placed node in the response, with resource ids compared with ASCII letters folded",
  },
  {
    id: "RESP_CONTAINMENT_CYCLE",
    contract: "section 4 Rules, section 8 Tree",
    acceptance: ["II-AC-043", "II-AC-058"],
    rejects:
      "a cycle of containers, through nesting and containment links, that uses at least one containment link, with resource ids compared with ASCII letters folded",
  },
  {
    id: "RESP_NODE_MISPLACED",
    contract: "section 4 Rules, section 8 Tree",
    acceptance: ["II-AC-053"],
    rejects:
      "a node, an object with both resourceId and resourceType, anywhere but as an item of knowledge.resources or of a placed node's contains",
  },
  {
    id: "BINDING_ENDPOINT_SUFFIX",
    contract: "section 2, section 3 Versioning",
    acceptance: ["II-AC-024"],
    rejects: "an endpoint that is not a URL or whose path does not end in /v{contractVersion}",
  },
  {
    id: "BINDING_SHARED_ADDRESS",
    contract: "section 2, section 3 Versioning",
    acceptance: ["II-AC-024"],
    rejects: "two entries of one specKey, the default included, on one address",
  },
  {
    id: "BINDING_HOSTING",
    contract: "section 2, section 3 Authentication",
    acceptance: ["II-AC-024"],
    rejects: "a hosting value other than option-a",
  },
  {
    id: "BINDING_ADAPTER_ID_FORMAT",
    contract: "section 2",
    acceptance: ["II-AC-025"],
    rejects: "an adapterId that is not lowercase kebab-case",
  },
  {
    id: "BINDING_ADAPTER_ID_DUPLICATE",
    contract: "section 2",
    acceptance: ["II-AC-025"],
    rejects: "an adapterId another entry or an active deployment of another deployment holds",
  },
  {
    id: "BINDING_ADAPTER_ID_REUSE_WINDOW",
    contract: "section 2",
    acceptance: ["II-AC-025"],
    rejects:
      "an adapterId reused within 3,720 seconds of another deployment's unbinding, or with a time outside the harness timestamp profile (RFC 3339, no leap second)",
  },
  {
    id: "LOOKUP_VERSION_INVALID",
    contract: "section 2",
    acceptance: ["II-AC-027"],
    rejects: "a version that is not <major>.<minor> with both above 0",
  },
  {
    id: "LOOKUP_NO_BINDING",
    contract: "section 2",
    acceptance: ["II-AC-023"],
    rejects: "a major track with no entry and no specKey default",
  },
  {
    id: "LOOKUP_NO_ADAPTER",
    contract: "section 2",
    acceptance: ["II-AC-023"],
    rejects: "a selected entry with no intelligenceAdapter",
  },
  {
    id: "LOOKUP_BINDING_REJECTED",
    contract: "section 2",
    acceptance: ["II-AC-024", "II-AC-025"],
    rejects: "a selected entry whose binding failed binding validation",
  },
] as const satisfies readonly RuleDefinition[];

export type RuleId = (typeof RULES)[number]["id"];

/** The rule's position in the reporting order; the table above defines it. */
export function ruleOrder(rule: RuleId): number {
  return RULES.findIndex((definition) => definition.id === rule);
}

/** Stable violation order: by rule, in the table's order, then by path. */
export function compareViolations(left: Violation, right: Violation): number {
  return ruleOrder(left.rule) - ruleOrder(right.rule) || comparePointers(left.path, right.path);
}

/** A check result with its violations in the stable order. */
export function toResult(violations: readonly Violation[]): CheckResult {
  const ordered = violations.toSorted(compareViolations);
  return { ok: ordered.length === 0, violations: ordered };
}

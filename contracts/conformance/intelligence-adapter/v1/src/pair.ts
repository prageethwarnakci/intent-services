// checkResponseSchema and checkPair: the response validation II MS applies under contract
// section 8, plus the resolve rules of section 4 and the status order of section 5, and the
// request-to-binding rules of sections 2 and 4. Every checker measures nesting depth first and,
// over the limit, reports that alone, so nothing recursive sees the body. The rules beyond the
// schema compare a body with its request or binding, or walk the response, so no schema can
// express them; they read the bodies defensively because they also run on a body that fails its
// schema.
import { isDeepStrictEqual } from "node:util";
import { items, member, memberAt, pointer } from "./json.ts";
import { depthViolations, majorDisagrees, requestViolations, schemaViolations } from "./request.ts";
import { toResult } from "./rules.ts";
import { type TreeNode, treeNodes, treeViolations } from "./tree.ts";
import type { CheckResult, IntelligenceAdapterBinding, SchemaSet, Violation } from "./types.ts";

/** The identity fields a response echoes (contract section 3, Identity). */
const ECHOED_FIELDS: readonly (readonly string[])[] = [
  ["requestId"],
  ["correlationId"],
  ["specKey"],
  ["intentSpecification", "id"],
  ["intentSpecification", "version"],
  ["intentSpecification", "major"],
  ["intentId"],
  ["intentVersion"],
];

/** Contract section 5: the envelope status order, most severe first. */
const STATUS_ORDER = [
  "unavailable",
  "stale",
  "not-found",
  "ambiguous",
  "needs-enrichment",
  "partial",
  "pending",
  "ok",
] as const;

/** Issue codes that make an answer partial or stale (contract section 4, Rules). */
const DEGRADING_ISSUE_CODES: ReadonlySet<unknown> = new Set([
  "truncated",
  "unsupported-knowledge",
  "part-unavailable",
  "stale",
]);

const TARGET_KINDS = ["optimiser", "orchestrator", "observer"] as const;
type TargetKind = (typeof TARGET_KINDS)[number];

export function checkResponseSchema(schemas: SchemaSet, response: unknown): CheckResult {
  const tooDeep = depthViolations("RESP_DEPTH_LIMIT", response, "response");
  if (tooDeep.length > 0) return toResult(tooDeep);
  return toResult(schemaViolations("RESP_SCHEMA", schemas.response(response)));
}

/**
 * A response with no request to pair it with: the depth limit, then the response schema and the
 * tree rules, which need neither a request nor a binding. Used by the fixture runner; not part of
 * the public API.
 */
export function checkUnpairedResponse(schemas: SchemaSet, response: unknown): CheckResult {
  const tooDeep = depthViolations("RESP_DEPTH_LIMIT", response, "response");
  if (tooDeep.length > 0) return toResult(tooDeep);
  return toResult([
    ...schemaViolations("RESP_SCHEMA", schemas.response(response)),
    ...treeViolations(response, treeNodes(response)),
  ]);
}

function echoViolations(request: unknown, response: unknown): Violation[] {
  return ECHOED_FIELDS.filter((keys) => !isDeepStrictEqual(memberAt(request, keys), memberAt(response, keys))).map(
    (keys) => ({
      rule: "RESP_ECHO_MISMATCH",
      path: pointer(...keys),
      message: `the response does not echo the request's ${keys.join(".")}`,
    }),
  );
}

function responseMajorViolations(response: unknown): Violation[] {
  if (!majorDisagrees(response)) return [];
  return [
    {
      rule: "RESP_MAJOR_VERSION",
      path: "/intentSpecification/major",
      message: "the echoed major differs from the number before the first dot of the echoed version",
    },
  ];
}

function issueCodes(response: unknown): unknown[] {
  return items(member(response, "issues")).map((issue) => member(issue, "code"));
}

/**
 * Contract sections 2 and 4: II MS sends the binding's candidate maximum as limits.maxCandidates.
 * An absent or mistyped maximum is REQ_SCHEMA's to report.
 */
function requestMaximumViolations(request: unknown, binding: IntelligenceAdapterBinding): Violation[] {
  const maximum = memberAt(request, ["limits", "maxCandidates"]);
  if (typeof maximum !== "number" || maximum === member(binding, "maxCandidates")) return [];
  return [
    {
      rule: "REQ_CANDIDATE_MAXIMUM",
      path: "/limits/maxCandidates",
      message: "limits.maxCandidates differs from the binding's maxCandidates",
    },
  ];
}

/**
 * Contract sections 2 and 4: II MS asks only for kinds in the binding's knowledgeKinds, compared
 * exactly. An absent or mistyped knowledgeRequired is REQ_SCHEMA's to report.
 */
function knowledgeKindViolations(request: unknown, binding: IntelligenceAdapterBinding): Violation[] {
  const supported = items(member(binding, "knowledgeKinds"));
  return items(member(request, "knowledgeRequired")).flatMap((kind, index) =>
    typeof kind !== "string" || supported.includes(kind)
      ? []
      : [
          {
            rule: "REQ_KNOWLEDGE_KIND" as const,
            path: pointer("knowledgeRequired", index),
            message: "a knowledgeRequired kind is not in the binding's knowledgeKinds",
          },
        ],
  );
}

/**
 * Contract sections 4 and 8: limits.maxCandidates counts every node object at any depth, each
 * repeat included.
 */
function candidateViolations(request: unknown, response: unknown, nodes: readonly TreeNode[]): Violation[] {
  const maximum = memberAt(request, ["limits", "maxCandidates"]);
  const resources = memberAt(response, ["knowledge", "resources"]);
  if (typeof maximum !== "number" || !Array.isArray(resources) || nodes.length <= maximum) return [];
  return [
    {
      rule: "RESP_CANDIDATE_MAXIMUM",
      path: "/knowledge/resources",
      message: "the resource tree has more nodes, at any depth, than the request's limits.maxCandidates",
    },
  ];
}

function truncatedViolations(response: unknown): Violation[] {
  if (!issueCodes(response).includes("truncated") || member(response, "completeness") === "partial") return [];
  return [
    {
      rule: "RESP_TRUNCATED_NOT_PARTIAL",
      path: "/completeness",
      message: "a truncated issue requires completeness partial",
    },
  ];
}

/** True when `status` is less severe than partial; a status not in section 5 counts as unavailable. */
function lessSevereThanPartial(status: unknown): boolean {
  const rank = STATUS_ORDER.findIndex((known) => known === status);
  return rank > STATUS_ORDER.indexOf("partial");
}

function severityViolations(response: unknown): Violation[] {
  const degraded =
    member(response, "completeness") === "partial" ||
    issueCodes(response).some((code) => DEGRADING_ISSUE_CODES.has(code));
  if (!degraded || !lessSevereThanPartial(member(response, "status"))) return [];
  return [
    {
      rule: "RESP_STATUS_SEVERITY",
      path: "/status",
      message: "a partial completeness or a degrading issue requires a status at least as severe as partial",
    },
  ];
}

/** The binding's allowed targets for `kind`; an absent list allows nothing. */
function allowedFor(binding: IntelligenceAdapterBinding, kind: TargetKind): readonly unknown[] {
  return items(member(binding.allowedTargets, kind));
}

/** Target violations of one targetReferences object found at `at`. */
function referenceViolations(
  references: unknown,
  at: readonly (string | number)[],
  binding: IntelligenceAdapterBinding,
): Violation[] {
  return TARGET_KINDS.flatMap((kind) => {
    const target = memberAt(references, [kind, "target"]);
    if (target === undefined || allowedFor(binding, kind).includes(target)) return [];
    return [
      {
        rule: "RESP_TARGET_NOT_ALLOWED" as const,
        path: pointer(...at, kind, "target"),
        message: `the ${kind} target is not in the binding's allowedTargets for ${kind}`,
      },
    ];
  });
}

/** The target references of every node at any depth, and of knowledge.profile. */
function targetViolations(
  response: unknown,
  nodes: readonly TreeNode[],
  binding: IntelligenceAdapterBinding,
): Violation[] {
  return [
    ...nodes.flatMap(({ node, at }) =>
      referenceViolations(member(node, "targetReferences"), [...at, "targetReferences"], binding),
    ),
    ...referenceViolations(
      memberAt(response, ["knowledge", "profile", "targetReferences"]),
      ["knowledge", "profile", "targetReferences"],
      binding,
    ),
  ];
}

/**
 * Checks a response against its request and binding: first the depth limit of each body, which
 * alone is reported when either is too deep; then checkRequest's violations, the request's
 * candidate maximum and knowledge kinds against the binding, the response schema, the echo, the
 * candidate count, truncation, status severity, target references and the tree rules.
 */
export function checkPair(
  schemas: SchemaSet,
  request: unknown,
  response: unknown,
  binding: IntelligenceAdapterBinding,
): CheckResult {
  const tooDeep = [
    ...depthViolations("REQ_DEPTH_LIMIT", request, "request"),
    ...depthViolations("RESP_DEPTH_LIMIT", response, "response"),
  ];
  if (tooDeep.length > 0) return toResult(tooDeep);
  const nodes = treeNodes(response);
  return toResult([
    ...requestViolations(schemas, request),
    ...requestMaximumViolations(request, binding),
    ...knowledgeKindViolations(request, binding),
    ...schemaViolations("RESP_SCHEMA", schemas.response(response)),
    ...echoViolations(request, response),
    ...responseMajorViolations(response),
    ...candidateViolations(request, response, nodes),
    ...truncatedViolations(response),
    ...severityViolations(response),
    ...targetViolations(response, nodes, binding),
    ...treeViolations(response, nodes),
  ]);
}

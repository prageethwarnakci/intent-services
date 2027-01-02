// checkPair: a response checked against its request and the binding, plus checkRequest's own
// violations. Backing per rule is in each describe title; "contract" is the Intelligence Adapter
// Contract: Knowledge Resolution.
import { beforeAll, describe, expect, it } from "vitest";
import { checkPair, checkUnpairedResponse } from "../../src/pair.ts";
import { loadSchemaSet } from "../../src/schemas.ts";
import type { SchemaSet } from "../../src/types.ts";
import { adapterBinding, bindingFor } from "../cases/bindings.ts";
import { valueAt, withValue, withValues, without } from "../cases/json.ts";
import {
  BOX_MIGRATION_NODE_COUNT,
  DEFAULT_REQUEST,
  NESTED_BOX_MIGRATION_NODE_COUNT,
  countNodes,
  boxMigrationResolvePair,
  hospitalResolvePair,
  nestedBoxMigrationResolvePair,
} from "../cases/pairs.ts";
import {
  type JsonObject,
  deepFreeze,
  invalidFixture,
  listFixtures,
  loadExpectedFailures,
  pairedRequestName,
  parseName,
  repoExamplesDir,
  repoSchemasDir,
  validFixture,
} from "../cases/repo.ts";

const KINDS = ["optimiser", "orchestrator", "observer"] as const;
const ISSUE_CODES = ["truncated", "unsupported-knowledge", "part-unavailable", "stale"] as const;
const OK = { ok: true, violations: [] };

/**
 * The nodes of the nested box-migration response (nestedBoxMigrationResolvePair), by JSON Pointer,
 * in depth-first pre-order. checkBox checks this form.
 */
const BOX = {
  box1: "/knowledge/resources/0",
  port: "/knowledge/resources/0/contains/0",
  svc1: "/knowledge/resources/0/contains/0/contains/0",
  svc5: "/knowledge/resources/0/contains/0/contains/1",
  box2: "/knowledge/resources/1",
  box2Port1: "/knowledge/resources/1/contains/0",
  svc3First: "/knowledge/resources/1/contains/0/contains/0",
  box2Port2: "/knowledge/resources/1/contains/1",
  svc3Second: "/knowledge/resources/1/contains/1/contains/0",
  spe: "/knowledge/resources/2",
} as const;

/**
 * The nodes of the linked box-migration response (boxMigrationResolvePair), by JSON Pointer, in
 * depth-first pre-order. Its containment links: svc-1 is supportedBy box-1 (relationships/0) and
 * spe-1 (/1) and carriedOn box-1's port (/2); svc-3 is supportedBy box-2 (/0) and carriedOn both its
 * ports (/1, /2); svc-5 is supportedBy box-1 (/0) and carriedOn box-1's port (/1). checkLinked checks
 * this form.
 */
const LINKED = {
  box1: "/knowledge/resources/0",
  port: "/knowledge/resources/0/contains/0",
  box2: "/knowledge/resources/1",
  box2Port1: "/knowledge/resources/1/contains/0",
  box2Port2: "/knowledge/resources/1/contains/1",
  spe: "/knowledge/resources/2",
  svc1: "/knowledge/resources/3",
  svc3: "/knowledge/resources/4",
  svc5: "/knowledge/resources/5",
} as const;

/** The hospital location service node, the first top-level node. */
const LOCATION_SERVICE = "/knowledge/resources/0";

let schemas: SchemaSet;
beforeAll(async () => {
  schemas = await loadSchemaSet(repoSchemasDir);
});

function rulesAndPaths(result: { violations: readonly { rule: string; path: string }[] }): [string, string][] {
  return result.violations.map((violation) => [violation.rule, violation.path]);
}

function rules(result: { violations: readonly { rule: string }[] }): string[] {
  return result.violations.map((violation) => violation.rule);
}

function ruleKeywordPaths(result: {
  violations: readonly { rule: string; keyword?: string; path: string }[];
}): (string | undefined)[][] {
  return result.violations.map((violation) => [violation.rule, violation.keyword, violation.path]);
}

/**
 * The nested box-migration pair with `changes` applied to the response, checked with a binding that
 * agrees with its request.
 */
function checkBox(changes: Readonly<Record<string, unknown>>): ReturnType<typeof checkPair> {
  const { request, response } = nestedBoxMigrationResolvePair();
  return checkPair(schemas, request, withValues(response, changes), bindingFor(request));
}

/** The linked box-migration pair, the valid fixture, with `changes` applied to the response. */
function checkLinked(changes: Readonly<Record<string, unknown>>): ReturnType<typeof checkPair> {
  const { request, response } = boxMigrationResolvePair();
  return checkPair(schemas, request, withValues(response, changes), bindingFor(request));
}

/** The hospital resolve pair with `changes` applied to the response. */
function checkHospital(changes: Readonly<Record<string, unknown>>): ReturnType<typeof checkPair> {
  const { request, response } = hospitalResolvePair();
  return checkPair(schemas, request, withValues(response, changes), adapterBinding());
}

/** A deep copy of `value` with the members of every object, at every depth, in reverse order; arrays keep their order. */
function reverseMembers(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(reverseMembers);
  if (value === null || typeof value !== "object") return value;
  return Object.fromEntries(
    Object.entries(value)
      .reverse()
      .map(([key, member]) => [key, reverseMembers(member)]),
  );
}

/** A copy of the node at `pointer` in `doc`, with `changes` applied relative to the node. */
function nodeWith(doc: unknown, pointer: string, changes: Readonly<Record<string, unknown>> = {}): unknown {
  return withValues(structuredClone(valueAt(doc, pointer)), changes);
}

describe("checkPair: valid pairs (contract §3 Identity, §8; II-AC-030, II-AC-031)", () => {
  it.each([
    ["resolve, hospital", hospitalResolvePair],
    ["resolve, box migration, linked", boxMigrationResolvePair],
    ["resolve, box migration, nested", nestedBoxMigrationResolvePair],
  ])("passes the %s pair with a binding that agrees with its request and allows its targets", (_label, pair) => {
    const { request, response } = pair();
    expect(checkPair(schemas, request, response, bindingFor(request))).toEqual(OK);
  });

  it.each([
    ["with additive fields", "resolve-response-box-migration-additive-fields.json"],
    ["with the second svc-3's members in reverse order", "resolve-response-box-migration-reordered-repeat.json"],
    ["with svc-1 listed twice under one port", "resolve-response-box-migration-duplicate-child.json"],
    ["with a 31-node contains chain reaching exactly 64 levels", "resolve-response-box-migration-depth-64.json"],
  ])("passes the box-migration response %s against its request", (_label, name) => {
    const request = validFixture("resolve-request-box-migration.json");
    const response = validFixture(name);
    expect(checkPair(schemas, request, response, bindingFor(request))).toEqual(OK);
  });

  it("passes the hospital response with no profile, no sla and undeclared vocabulary against its request (II-AC-052)", () => {
    const request = validFixture("resolve-request-hospital.json");
    const response = validFixture("resolve-response-hospital-no-profile.json");
    expect(checkPair(schemas, request, response, bindingFor(request))).toEqual(OK);
  });

  it("passes the context-only box-migration request with its answer, whose entities is empty (contract §4)", () => {
    const request = validFixture("resolve-request-box-migration-context.json");
    const response = validFixture("resolve-response-box-migration-context.json");
    expect(valueAt(response, "/entities")).toEqual([]);
    expect(checkPair(schemas, request, response, bindingFor(request))).toEqual(OK);
  });
});

describe("checkPair: every invalid response fixture (contract §8; II-AC-031, II-AC-034, II-AC-043)", () => {
  const validRequests = listFixtures(repoExamplesDir, "valid").filter((name) => parseName(name)?.kind === "request");
  const invalidResponses = listFixtures(repoExamplesDir, "invalid").filter(
    (name) => parseName(name)?.kind === "response",
  );
  const expected = loadExpectedFailures();

  /** The request a fixture pairs with by the runner's longest-prefix rule, else the default request. */
  function requestFor(name: string): JsonObject {
    return validFixture(pairedRequestName(name, validRequests) ?? DEFAULT_REQUEST);
  }

  it("has response fixtures to check", () => {
    expect(invalidResponses.length).toBeGreaterThan(0);
  });

  it.each(invalidResponses)("fails %s, paired with its request, with its expected rule, keyword and path", (name) => {
    const request = requestFor(name);
    const result = checkPair(schemas, request, invalidFixture(name), bindingFor(request));
    expect(result.ok).toBe(false);
    expect(result.violations).toContainEqual(expect.objectContaining(expected[name]));
  });

  it("fails a response that is not an object without throwing", () => {
    const { request } = hospitalResolvePair();
    const result = checkPair(schemas, request, null, adapterBinding());
    expect(result.ok).toBe(false);
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_SCHEMA", keyword: "type", path: "" }),
    );
  });

  it("includes checkRequest's violations: a request with no limits reports REQ_SCHEMA, without throwing", () => {
    const { request, response } = hospitalResolvePair();
    const result = checkPair(schemas, without(request, "/limits"), response, adapterBinding());
    expect(result.ok).toBe(false);
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "REQ_SCHEMA", keyword: "required", path: "/limits" }),
    );
  });

  it("includes the context size rule: a request whose context is over 65,536 bytes reports REQ_CONTEXT_SIZE_LIMIT", () => {
    const request = invalidFixture("resolve-request-context-over-size-limit.json");
    const response = validFixture("resolve-response-box-migration-context.json");
    expect(rulesAndPaths(checkPair(schemas, request, response, bindingFor(request)))).toEqual([
      ["REQ_CONTEXT_SIZE_LIMIT", "/context"],
    ]);
  });
});

describe("checkPair: RESP_ECHO_MISMATCH (contract §3 Identity, §8 Echo; II-AC-030)", () => {
  it.each([
    ["/requestId", "req-kp-999"],
    ["/correlationId", "corr-other-001"],
    ["/specKey", "other-spec"],
    ["/intentSpecification/id", "ispec-other-001"],
    ["/intentSpecification/version", "1.21"],
    ["/intentId", "INT-OTHER-2026-001"],
    ["/intentVersion", "v2"],
  ])("fails once, at %s, when the response's value differs from the request's", (pointer, value) => {
    const { request, response } = hospitalResolvePair();
    const result = checkPair(schemas, request, withValue(response, pointer, value), adapterBinding());
    expect(result.ok).toBe(false);
    expect(rulesAndPaths(result)).toEqual([["RESP_ECHO_MISMATCH", pointer]]);
  });

  it.each(["/intentVersion", "/intentSpecification/id"])(
    "counts an echoed field the response leaves out, %s, as a mismatch beside its schema violation",
    (pointer) => {
      const { request, response } = hospitalResolvePair();
      const result = checkPair(schemas, request, without(response, pointer), adapterBinding());
      expect(result.violations).toContainEqual(expect.objectContaining({ rule: "RESP_SCHEMA", path: pointer }));
      expect(result.violations).toContainEqual(expect.objectContaining({ rule: "RESP_ECHO_MISMATCH", path: pointer }));
    },
  );

  it("reports one violation per differing field, ordered by path", () => {
    const { request, response } = hospitalResolvePair();
    const changed = withValues(response, {
      "/specKey": "other-spec",
      "/requestId": "req-kp-999",
      "/intentId": "INT-OTHER-2026-001",
    });
    expect(rulesAndPaths(checkPair(schemas, request, changed, adapterBinding()))).toEqual([
      ["RESP_ECHO_MISMATCH", "/intentId"],
      ["RESP_ECHO_MISMATCH", "/requestId"],
      ["RESP_ECHO_MISMATCH", "/specKey"],
    ]);
  });

  // T18 (issue #934, guard). The case rule covers resource ids only (contract section 4), so every
  // echoed field still compares exactly, ASCII letter case included.
  it.each(["/requestId", "/correlationId", "/intentId"])(
    "fails once, at %s, when the response echoes the request's value in another ASCII case",
    (pointer) => {
      const { request, response } = hospitalResolvePair();
      const echoed = valueAt(request, pointer) as string;
      const swapped = echoed === echoed.toUpperCase() ? echoed.toLowerCase() : echoed.toUpperCase();
      expect(swapped).not.toBe(echoed);
      expect(swapped.toLowerCase()).toBe(echoed.toLowerCase());
      const result = checkPair(schemas, request, withValue(response, pointer, swapped), adapterBinding());
      expect(rulesAndPaths(result)).toEqual([["RESP_ECHO_MISMATCH", pointer]]);
    },
  );

  // Issue #937: the call has no operation member (contract section 3, Call; II-AC-059), so operation
  // is no echoed field. A body that carries one fails its schema at the root, keyword `not`, and the
  // response is never compared with the request on it.
  it.each(["resolve", "revalidate", "profile"])(
    "fails a response that carries operation %s with RESP_SCHEMA `not` at the root, not RESP_ECHO_MISMATCH",
    (operation) => {
      const { request, response } = hospitalResolvePair();
      const result = checkPair(schemas, request, withValue(response, "/operation", operation), adapterBinding());
      expect(ruleKeywordPaths(result)).toEqual([["RESP_SCHEMA", "not", ""]]);
    },
  );

  it("does not compare the operation members of two bodies that each carry one: each fails its schema only", () => {
    const { request, response } = hospitalResolvePair();
    const result = checkPair(
      schemas,
      withValue(request, "/operation", "resolve"),
      withValue(response, "/operation", "profile"),
      adapterBinding(),
    );
    expect(ruleKeywordPaths(result)).toEqual([
      ["REQ_SCHEMA", "not", ""],
      ["RESP_SCHEMA", "not", ""],
    ]);
  });

  it("an echoed major that differs from the request's fails RESP_ECHO_MISMATCH and RESP_MAJOR_VERSION", () => {
    const { request, response } = hospitalResolvePair();
    const changed = withValue(response, "/intentSpecification/major", 2);
    expect(rulesAndPaths(checkPair(schemas, request, changed, adapterBinding()))).toEqual([
      ["RESP_ECHO_MISMATCH", "/intentSpecification/major"],
      ["RESP_MAJOR_VERSION", "/intentSpecification/major"],
    ]);
  });
});

describe("checkPair: RESP_MAJOR_VERSION on the echo (contract §8 Echo; II-AC-030)", () => {
  it("fails an echoed major that differs from the number before the first dot of the echoed version", () => {
    const { request, response } = hospitalResolvePair();
    const changed = withValue(response, "/intentSpecification/version", "2.20");
    expect(rulesAndPaths(checkPair(schemas, request, changed, adapterBinding()))).toEqual([
      ["RESP_ECHO_MISMATCH", "/intentSpecification/version"],
      ["RESP_MAJOR_VERSION", "/intentSpecification/major"],
    ]);
  });

  it("fails a faithful echo of a request whose major and version disagree, beside REQ_MAJOR_VERSION", () => {
    const { request, response } = hospitalResolvePair();
    const pair = [request, response].map((body) => withValue(body, "/intentSpecification/major", 2));
    expect(rulesAndPaths(checkPair(schemas, pair[0], pair[1], adapterBinding()))).toEqual([
      ["REQ_MAJOR_VERSION", "/intentSpecification/major"],
      ["RESP_MAJOR_VERSION", "/intentSpecification/major"],
    ]);
  });

  it("passes major 10 with version 10.1 on both sides", () => {
    const { request, response } = hospitalResolvePair();
    const changes = { "/intentSpecification/version": "10.1", "/intentSpecification/major": 10 };
    expect(checkPair(schemas, withValues(request, changes), withValues(response, changes), adapterBinding())).toEqual(
      OK,
    );
  });
});

describe("checkPair: RESP_CANDIDATE_MAXIMUM over the whole tree (contract §4 Rules, §8 Candidates; II-AC-034)", () => {
  // The nested box-migration response holds ten node objects under three top-level nodes: box-1 with
  // its port and two services, box-2 with two ports each holding svc-3, and spe-1. Nine resourceIds
  // are distinct; svc-3 is the repeat. The linked response, the valid fixture, writes each service
  // once at the top level: nine node objects, nine resourceIds.
  function limitedBox(maxCandidates: number): { request: JsonObject; response: JsonObject } {
    const { request, response } = nestedBoxMigrationResolvePair();
    return { request: withValue(request, "/limits/maxCandidates", maxCandidates), response };
  }

  it("has six top-level nodes and nine node objects in the linked box-migration response, each service once", () => {
    const { response } = boxMigrationResolvePair();
    expect((valueAt(response, "/knowledge/resources") as unknown[]).length).toBe(6);
    expect(BOX_MIGRATION_NODE_COUNT).toBe(9);
    expect(countNodes(response)).toBe(BOX_MIGRATION_NODE_COUNT);
    for (const [service, pointer] of [
      ["svc-1", LINKED.svc1],
      ["svc-3", LINKED.svc3],
      ["svc-5", LINKED.svc5],
    ]) {
      expect(valueAt(response, `${pointer}/resourceId`), pointer).toBe(service);
    }
  });

  it("has three top-level nodes and ten node objects in the nested box-migration response, svc-3 repeated", () => {
    const { response } = nestedBoxMigrationResolvePair();
    expect((valueAt(response, "/knowledge/resources") as unknown[]).length).toBe(3);
    expect(NESTED_BOX_MIGRATION_NODE_COUNT).toBe(10);
    expect(countNodes(response)).toBe(NESTED_BOX_MIGRATION_NODE_COUNT);
    expect(valueAt(response, `${BOX.svc3First}/resourceId`)).toBe("svc-3");
    expect(valueAt(response, BOX.svc3Second)).toEqual(valueAt(response, BOX.svc3First));
  });

  it("passes the linked response at a maximum of nine and fails it at eight", () => {
    const { request, response } = boxMigrationResolvePair();
    const nine = withValue(request, "/limits/maxCandidates", BOX_MIGRATION_NODE_COUNT);
    expect(checkPair(schemas, nine, response, bindingFor(nine))).toEqual(OK);
    const eight = withValue(request, "/limits/maxCandidates", BOX_MIGRATION_NODE_COUNT - 1);
    expect(rulesAndPaths(checkPair(schemas, eight, response, bindingFor(eight)))).toEqual([
      ["RESP_CANDIDATE_MAXIMUM", "/knowledge/resources"],
    ]);
  });

  it.each([
    ["resolve-response-box-migration-additive-fields.json", 9],
    ["resolve-response-box-migration-reordered-repeat.json", 10],
    ["resolve-response-box-migration-duplicate-child.json", 11],
    ["resolve-response-box-migration-depth-64.json", 31],
    ["resolve-response-hospital-no-profile.json", 3],
  ])("counts the node objects of %s: %i", (name, count) => {
    expect(countNodes(validFixture(name))).toBe(count);
  });

  it("counts a child listed twice in one contains twice: the duplicate-child response fails ten and passes eleven", () => {
    const request = validFixture("resolve-request-box-migration.json");
    const response = validFixture("resolve-response-box-migration-duplicate-child.json");
    const ten = withValue(request, "/limits/maxCandidates", 10);
    expect(rulesAndPaths(checkPair(schemas, ten, response, bindingFor(ten)))).toEqual([
      ["RESP_CANDIDATE_MAXIMUM", "/knowledge/resources"],
    ]);
    const eleven = withValue(request, "/limits/maxCandidates", 11);
    expect(checkPair(schemas, eleven, response, bindingFor(eleven))).toEqual(OK);
  });

  it("passes exactly limits.maxCandidates node objects, nested nodes and the repeat included", () => {
    const { request, response } = limitedBox(NESTED_BOX_MIGRATION_NODE_COUNT);
    expect(checkPair(schemas, request, response, bindingFor(request))).toEqual(OK);
  });

  it("fails one node over limits.maxCandidates, at /knowledge/resources", () => {
    const { request, response } = limitedBox(NESTED_BOX_MIGRATION_NODE_COUNT - 1);
    expect(rulesAndPaths(checkPair(schemas, request, response, bindingFor(request)))).toEqual([
      ["RESP_CANDIDATE_MAXIMUM", "/knowledge/resources"],
    ]);
  });

  it("counts each repeat: nine distinct resourceIds still fail a maximum of nine", () => {
    const { request, response } = limitedBox(9);
    expect(rules(checkPair(schemas, request, response, bindingFor(request)))).toEqual(["RESP_CANDIDATE_MAXIMUM"]);
  });

  it("counts nested nodes, not top-level nodes only: three top-level nodes fail a maximum of three", () => {
    const { request, response } = limitedBox(3);
    expect(rulesAndPaths(checkPair(schemas, request, response, bindingFor(request)))).toEqual([
      ["RESP_CANDIDATE_MAXIMUM", "/knowledge/resources"],
    ]);
  });

  it("fails the limit-3 fixtures: one top-level node with four node objects under a maximum of 3", () => {
    const request = validFixture("resolve-request-box-migration-limit-3.json");
    const response = invalidFixture("resolve-response-box-migration-limit-3-over-maximum.json");
    expect(rulesAndPaths(checkPair(schemas, request, response, bindingFor(request)))).toEqual([
      ["RESP_CANDIDATE_MAXIMUM", "/knowledge/resources"],
    ]);
    const four = withValue(request, "/limits/maxCandidates", 4);
    expect(checkPair(schemas, four, response, bindingFor(four))).toEqual(OK);
  });

  it("counts nodes at any depth: a fourth level under svc-1 makes eleven", () => {
    const { request, response } = limitedBox(NESTED_BOX_MIGRATION_NODE_COUNT);
    const deeper = withValue(response, `${BOX.svc1}/contains`, [
      { resourceId: "svc-1/vlan-210", resourceType: "vlan" },
    ]);
    expect(rulesAndPaths(checkPair(schemas, request, deeper, bindingFor(request)))).toEqual([
      ["RESP_CANDIDATE_MAXIMUM", "/knowledge/resources"],
    ]);
  });

  it("reports nothing for a response with no knowledge.resources, which RESP_SCHEMA reports", () => {
    const { request, response } = hospitalResolvePair();
    const limited = withValue(request, "/limits/maxCandidates", 1);
    const found = rules(checkPair(schemas, limited, without(response, "/knowledge"), bindingFor(limited)));
    expect(found).toContain("RESP_SCHEMA");
    expect(found).not.toContain("RESP_CANDIDATE_MAXIMUM");
  });

  // CR-001: the response is counted against the request's limits.maxCandidates
  // (RESP_CANDIDATE_MAXIMUM), and the request against the binding's maxCandidates
  // (REQ_CANDIDATE_MAXIMUM); the two rules stay separate.
  it("counts the response against the request, and the request against the binding, separately", () => {
    const { request, response } = boxMigrationResolvePair();
    const limited = withValue(request, "/limits/maxCandidates", BOX_MIGRATION_NODE_COUNT - 1);
    expect(rules(checkPair(schemas, limited, response, bindingFor(limited)))).toEqual(["RESP_CANDIDATE_MAXIMUM"]);
    expect(
      rulesAndPaths(
        checkPair(schemas, request, response, bindingFor(request, { maxCandidates: BOX_MIGRATION_NODE_COUNT })),
      ),
    ).toEqual([["REQ_CANDIDATE_MAXIMUM", "/limits/maxCandidates"]]);
    expect(rules(checkPair(schemas, limited, response, bindingFor(limited, { maxCandidates: 500 })))).toEqual([
      "REQ_CANDIDATE_MAXIMUM",
      "RESP_CANDIDATE_MAXIMUM",
    ]);
  });
});

// CR-001. II MS sends the binding's candidate maximum as limits.maxCandidates and asks only for
// kinds in the binding's knowledgeKinds (contract section 2, binding fields; section 4). The call
// has no operation (issue #937), so both rules apply to every request, and report nothing for an
// absent or mistyped member, which REQ_SCHEMA reports. The hospital request asks for 200
// candidates and for location-service, candidate-resources, capability-metrics,
// current-performance, sla, target-references and profile (indexes 0 to 6).
const HOSPITAL_KINDS = [
  "location-service",
  "candidate-resources",
  "capability-metrics",
  "current-performance",
  "sla",
  "target-references",
  "profile",
];

describe("checkPair: REQ_CANDIDATE_MAXIMUM, every request (CR-001; contract §2, §4; II-AC-034)", () => {
  it("passes a request whose limits.maxCandidates equals the binding's maxCandidates", () => {
    const { request, response } = hospitalResolvePair();
    expect(checkPair(schemas, request, response, adapterBinding({ maxCandidates: 200 }))).toEqual(OK);
  });

  it.each([199, 201, 1, 500])(
    "fails a binding maxCandidates of %s against the request's 200, at /limits/maxCandidates",
    (maxCandidates) => {
      const { request, response } = hospitalResolvePair();
      const result = checkPair(schemas, request, response, adapterBinding({ maxCandidates }));
      expect(rulesAndPaths(result)).toEqual([["REQ_CANDIDATE_MAXIMUM", "/limits/maxCandidates"]]);
      expect(result.violations[0].keyword).toBeUndefined();
      expect(result.violations[0].message.length).toBeGreaterThan(0);
    },
  );

  it.each([
    ["no limits", "/limits", undefined],
    ["no limits.maxCandidates", "/limits/maxCandidates", undefined],
    ["a string limits.maxCandidates", "/limits/maxCandidates", "200"],
    ["a limits that is not an object", "/limits", 200],
  ])("reports nothing for %s, which REQ_SCHEMA reports", (_label, pointer, value) => {
    const { request, response } = hospitalResolvePair();
    const broken = value === undefined ? without(request, pointer) : withValue(request, pointer, value);
    const found = rules(checkPair(schemas, broken, response, adapterBinding({ maxCandidates: 1 })));
    expect(found).toContain("REQ_SCHEMA");
    expect(found).not.toContain("REQ_CANDIDATE_MAXIMUM");
  });
});

describe("checkPair: REQ_KNOWLEDGE_KIND, every request (CR-001; contract §2, §4; II-AC-037)", () => {
  it("passes when every knowledgeRequired kind is in knowledgeKinds, exactly or as a subset", () => {
    const { request, response } = hospitalResolvePair();
    expect(checkPair(schemas, request, response, adapterBinding({ knowledgeKinds: HOSPITAL_KINDS }))).toEqual(OK);
    const superset = [...HOSPITAL_KINDS, "historical-performance", "services-on-ports"];
    expect(checkPair(schemas, request, response, adapterBinding({ knowledgeKinds: superset }))).toEqual(OK);
  });

  it("fails a kind the binding does not list, at its index in knowledgeRequired", () => {
    const { request, response } = hospitalResolvePair();
    const knowledgeKinds = HOSPITAL_KINDS.filter((kind) => kind !== "sla");
    const result = checkPair(schemas, request, response, adapterBinding({ knowledgeKinds }));
    expect(rulesAndPaths(result)).toEqual([["REQ_KNOWLEDGE_KIND", "/knowledgeRequired/4"]]);
    expect(result.violations[0].keyword).toBeUndefined();
    expect(result.violations[0].message.length).toBeGreaterThan(0);
  });

  it("reports one violation per kind the binding does not list, in index order", () => {
    const { request, response } = hospitalResolvePair();
    const knowledgeKinds = ["location-service", "capability-metrics", "current-performance", "sla"];
    expect(rulesAndPaths(checkPair(schemas, request, response, adapterBinding({ knowledgeKinds })))).toEqual([
      ["REQ_KNOWLEDGE_KIND", "/knowledgeRequired/1"],
      ["REQ_KNOWLEDGE_KIND", "/knowledgeRequired/5"],
      ["REQ_KNOWLEDGE_KIND", "/knowledgeRequired/6"],
    ]);
  });

  it("fails every kind against an empty knowledgeKinds", () => {
    const { request, response } = hospitalResolvePair();
    expect(rulesAndPaths(checkPair(schemas, request, response, adapterBinding({ knowledgeKinds: [] })))).toEqual(
      HOSPITAL_KINDS.map((_kind, index) => ["REQ_KNOWLEDGE_KIND", `/knowledgeRequired/${String(index)}`]),
    );
  });

  it("fails a domain kind the binding does not list: box migration's services-on-ports and containment", () => {
    const { request, response } = boxMigrationResolvePair();
    const binding = bindingFor(request, { knowledgeKinds: HOSPITAL_KINDS });
    expect(rulesAndPaths(checkPair(schemas, request, response, binding))).toEqual([
      ["REQ_KNOWLEDGE_KIND", "/knowledgeRequired/0"],
      ["REQ_KNOWLEDGE_KIND", "/knowledgeRequired/1"],
    ]);
  });

  it("compares kinds exactly, with no case folding", () => {
    const { request, response } = hospitalResolvePair();
    const knowledgeKinds = HOSPITAL_KINDS.map((kind) => (kind === "sla" ? "SLA" : kind));
    expect(rulesAndPaths(checkPair(schemas, request, response, adapterBinding({ knowledgeKinds })))).toEqual([
      ["REQ_KNOWLEDGE_KIND", "/knowledgeRequired/4"],
    ]);
  });

  it.each([
    ["no knowledgeRequired", undefined],
    ["a string knowledgeRequired", "sla"],
    ["an object knowledgeRequired", { sla: true }],
  ])("reports nothing for %s, which REQ_SCHEMA reports", (_label, value) => {
    const { request, response } = hospitalResolvePair();
    const broken =
      value === undefined ? without(request, "/knowledgeRequired") : withValue(request, "/knowledgeRequired", value);
    const found = rules(checkPair(schemas, broken, response, adapterBinding({ knowledgeKinds: [] })));
    expect(found).toContain("REQ_SCHEMA");
    expect(found).not.toContain("REQ_KNOWLEDGE_KIND");
  });

  // The developer's choice, pinned at the GREEN re-check, where its mutant survived.
  it("skips a non-string knowledgeRequired item, which REQ_SCHEMA reports", () => {
    const { request, response } = hospitalResolvePair();
    const withNumber = withValue(request, "/knowledgeRequired", [...HOSPITAL_KINDS, 42]);
    const result = checkPair(schemas, withNumber, response, adapterBinding({ knowledgeKinds: HOSPITAL_KINDS }));
    expect(result.violations).toContainEqual(
      expect.objectContaining({
        rule: "REQ_SCHEMA",
        keyword: "type",
        path: `/knowledgeRequired/${String(HOSPITAL_KINDS.length)}`,
      }),
    );
    expect(rules(result)).not.toContain("REQ_KNOWLEDGE_KIND");
  });

  it("orders request rules before response rules: major, candidate maximum, then kinds", () => {
    const { request, response } = hospitalResolvePair();
    const [majorTwoRequest, majorTwoResponse] = [request, response].map((body) =>
      withValue(body, "/intentSpecification/major", 2),
    );
    const binding = adapterBinding({
      maxCandidates: 199,
      knowledgeKinds: HOSPITAL_KINDS.filter((kind) => kind !== "sla"),
    });
    expect(rulesAndPaths(checkPair(schemas, majorTwoRequest, majorTwoResponse, binding))).toEqual([
      ["REQ_MAJOR_VERSION", "/intentSpecification/major"],
      ["REQ_CANDIDATE_MAXIMUM", "/limits/maxCandidates"],
      ["REQ_KNOWLEDGE_KIND", "/knowledgeRequired/4"],
      ["RESP_MAJOR_VERSION", "/intentSpecification/major"],
    ]);
  });
});

describe("checkPair: RESP_TRUNCATED_NOT_PARTIAL (contract §4 Rules; II-AC-034)", () => {
  const truncated = [{ code: "truncated", severity: "warning", message: "candidate maximum reached" }];

  function partialResolve(completeness: string | undefined): { request: unknown; response: unknown } {
    const { request, response } = hospitalResolvePair();
    let changed = withValues(response, { "/status": "partial", "/issues": truncated });
    changed =
      completeness === undefined
        ? without(changed, "/completeness")
        : withValue(changed, "/completeness", completeness);
    return { request, response: changed };
  }

  it("fails a truncated issue while completeness is complete", () => {
    const { request, response } = partialResolve("complete");
    expect(rules(checkPair(schemas, request, response, adapterBinding()))).toEqual(["RESP_TRUNCATED_NOT_PARTIAL"]);
  });

  it("fails a truncated issue with no completeness", () => {
    const { request, response } = partialResolve(undefined);
    expect(rules(checkPair(schemas, request, response, adapterBinding()))).toEqual(["RESP_TRUNCATED_NOT_PARTIAL"]);
  });

  it("passes a truncated issue with completeness partial and status partial", () => {
    const { request, response } = partialResolve("partial");
    expect(checkPair(schemas, request, response, adapterBinding())).toEqual(OK);
  });
});

// Issue #937 (task 4.3): the call carries no operation (contract section 3, Call; II-AC-059), so the
// request's candidate maximum and knowledge kinds against the binding, and the response's
// candidate count and truncation, key on nothing in the request and run for every request. A
// body-level operation, whatever its value, is REQ_SCHEMA's to report (keyword `not`, at the root),
// and the response is never compared with it.
describe("checkPair: the candidate, knowledge-kind and truncation rules run for every request (contract §3 Call, §4; II-AC-034, II-AC-037, II-AC-059)", () => {
  interface Case {
    readonly request: JsonObject;
    readonly response: JsonObject;
    readonly binding: ReturnType<typeof adapterBinding>;
  }

  /** Each rule with the path it reports and a hospital or box-migration pair that breaks it alone. */
  const CASES: readonly (readonly [string, string, () => Case])[] = [
    [
      "REQ_CANDIDATE_MAXIMUM",
      "/limits/maxCandidates",
      () => ({ ...hospitalResolvePair(), binding: adapterBinding({ maxCandidates: 1 }) }),
    ],
    [
      "REQ_KNOWLEDGE_KIND",
      "/knowledgeRequired/4",
      () => ({
        ...hospitalResolvePair(),
        binding: adapterBinding({ knowledgeKinds: HOSPITAL_KINDS.filter((kind) => kind !== "sla") }),
      }),
    ],
    [
      "RESP_CANDIDATE_MAXIMUM",
      "/knowledge/resources",
      () => {
        const { request, response } = boxMigrationResolvePair();
        const limited = withValue(request, "/limits/maxCandidates", BOX_MIGRATION_NODE_COUNT - 1);
        return { request: limited, response, binding: bindingFor(limited) };
      },
    ],
    [
      "RESP_TRUNCATED_NOT_PARTIAL",
      "/completeness",
      () => {
        const { request, response } = hospitalResolvePair();
        const truncated = [{ code: "truncated", severity: "warning" }];
        return {
          request,
          response: withValues(response, { "/status": "partial", "/issues": truncated }),
          binding: adapterBinding(),
        };
      },
    ],
  ];

  it.each(CASES)("runs %s on a request with no operation member, at %s", (rule, path, build) => {
    const { request, response, binding } = build();
    expect(valueAt(request, "/operation")).toBeUndefined();
    expect(valueAt(response, "/operation")).toBeUndefined();
    expect(rulesAndPaths(checkPair(schemas, request, response, binding))).toEqual([[rule, path]]);
  });

  it.each(
    CASES.flatMap(([rule, path, build]) =>
      ["resolve", "revalidate", "profile"].map((operation) => [rule, operation, path, build] as const),
    ),
  )(
    "runs %s on a request that carries operation %s, beside REQ_SCHEMA `not` at the root and with no echo of it",
    (rule, operation, path, build) => {
      const { request, response, binding } = build();
      const result = checkPair(schemas, withValue(request, "/operation", operation), response, binding);
      expect(ruleKeywordPaths(result)).toEqual([
        ["REQ_SCHEMA", "not", ""],
        [rule, undefined, path],
      ]);
    },
  );
});

describe("checkPair: RESP_STATUS_SEVERITY (contract §4 Rules, §5; II-AC-036, II-AC-037)", () => {
  function resolveWith(changes: Record<string, unknown>): { request: unknown; response: unknown } {
    const { request, response } = hospitalResolvePair();
    return { request, response: withValues(response, changes) };
  }

  it.each(ISSUE_CODES.flatMap((code) => [[code, "ok"] as const, [code, "pending"] as const]))(
    "fails an issue %s while status is %s, at /status",
    (code, status) => {
      const { request, response } = resolveWith({ "/status": status, "/issues": [{ code, severity: "warning" }] });
      const result = checkPair(schemas, request, response, adapterBinding());
      expect(result.ok).toBe(false);
      expect(result.violations).toContainEqual(
        expect.objectContaining({ rule: "RESP_STATUS_SEVERITY", path: "/status" }),
      );
    },
  );

  it.each(["ok", "pending"])("fails completeness partial while status is %s, at /status", (status) => {
    const { request, response } = resolveWith({ "/status": status, "/completeness": "partial" });
    const result = checkPair(schemas, request, response, adapterBinding());
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_STATUS_SEVERITY", path: "/status" }),
    );
  });

  it("reports only RESP_STATUS_SEVERITY for a pending response with a stale issue", () => {
    const { request, response } = resolveWith({
      "/status": "pending",
      "/issues": [{ code: "stale", severity: "warning" }],
    });
    expect(rulesAndPaths(checkPair(schemas, request, response, adapterBinding()))).toEqual([
      ["RESP_STATUS_SEVERITY", "/status"],
    ]);
  });

  it.each(["partial", "needs-enrichment", "ambiguous", "not-found", "stale", "unavailable"])(
    "passes completeness partial and a truncated issue while status is %s, as severe as partial or more",
    (status) => {
      const { request, response } = resolveWith({
        "/status": status,
        "/completeness": "partial",
        "/issues": [{ code: "truncated", severity: "warning" }],
      });
      expect(checkPair(schemas, request, response, adapterBinding())).toEqual(OK);
    },
  );

  it.each(ISSUE_CODES)("passes an issue %s while status is stale", (code) => {
    const { request, response } = resolveWith({
      "/status": "stale",
      "/completeness": "partial",
      "/issues": [{ code, severity: "warning" }],
    });
    expect(checkPair(schemas, request, response, adapterBinding())).toEqual(OK);
  });

  it("counts a status not in section 5 as unavailable, so it passes", () => {
    const { request, response } = resolveWith({
      "/status": "rebooting",
      "/completeness": "partial",
      "/issues": [{ code: "part-unavailable", severity: "error" }],
    });
    expect(checkPair(schemas, request, response, adapterBinding())).toEqual(OK);
  });

  it("passes a domain issue code while status is ok", () => {
    const { request, response } = resolveWith({ "/issues": [{ code: "vendor-maintenance-note", severity: "info" }] });
    expect(checkPair(schemas, request, response, adapterBinding())).toEqual(OK);
  });
});

describe("checkPair: RESP_TARGET_NOT_ALLOWED on every node and the profile (contract §8 Target references; II-AC-035)", () => {
  it.each(KINDS)("fails a top-level node's %s target not in allowedTargets: the hospital location service", (kind) => {
    const pointer = `${LOCATION_SERVICE}/targetReferences/${kind}/target`;
    expect(rulesAndPaths(checkHospital({ [pointer]: "rogue-target" }))).toEqual([["RESP_TARGET_NOT_ALLOWED", pointer]]);
  });

  it.each(KINDS)("fails a resolve response's profile %s target not in allowedTargets", (kind) => {
    const pointer = `/knowledge/profile/targetReferences/${kind}/target`;
    expect(rulesAndPaths(checkBox({ [pointer]: "rogue-target" }))).toEqual([["RESP_TARGET_NOT_ALLOWED", pointer]]);
  });

  it.each(KINDS)(
    "fails a %s target not in allowedTargets in a profile that had no targetReferences: the hospital",
    (kind) => {
      const { request, response } = hospitalResolvePair();
      expect(valueAt(response, "/knowledge/profile/targetReferences")).toBeUndefined();
      const references = { [kind]: { target: "rogue-target" } };
      const result = checkPair(
        schemas,
        request,
        withValue(response, "/knowledge/profile/targetReferences", references),
        adapterBinding(),
      );
      expect(rulesAndPaths(result)).toEqual([
        ["RESP_TARGET_NOT_ALLOWED", `/knowledge/profile/targetReferences/${kind}/target`],
      ]);
    },
  );

  it.each(KINDS)("fails a %s target on a node three levels deep, at its path", (kind) => {
    const result = checkBox({ [`${BOX.svc1}/targetReferences`]: { [kind]: { target: "rogue-target" } } });
    expect(rulesAndPaths(result)).toEqual([["RESP_TARGET_NOT_ALLOWED", `${BOX.svc1}/targetReferences/${kind}/target`]]);
  });

  it("passes a target on a node three levels deep that the binding allows for its kind", () => {
    const result = checkBox({
      [`${BOX.svc1}/targetReferences`]: { orchestrator: { target: "manual-field-planner", profile: "svc-relink-v1" } },
    });
    expect(result).toEqual(OK);
  });

  it("checks every node, at its own path, and passes an allowed target beside a rogue one", () => {
    const result = checkHospital({
      "/knowledge/resources/1/targetReferences": {
        observer: { target: "rogue-target" },
        orchestrator: { target: "t7-network-orchestrator" },
      },
      "/knowledge/resources/2/targetReferences": { orchestrator: { target: "rogue-target" } },
    });
    expect(rulesAndPaths(result)).toEqual([
      ["RESP_TARGET_NOT_ALLOWED", "/knowledge/resources/1/targetReferences/observer/target"],
      ["RESP_TARGET_NOT_ALLOWED", "/knowledge/resources/2/targetReferences/orchestrator/target"],
    ]);
  });

  it.each(KINDS)("allows no %s target when the binding has no list for that kind", (kind) => {
    const { request, response } = hospitalResolvePair();
    const allowedTargets = { ...adapterBinding().allowedTargets };
    delete allowedTargets[kind];
    const result = checkPair(schemas, request, response, adapterBinding({ allowedTargets }));
    expect(rulesAndPaths(result)).toEqual([
      ["RESP_TARGET_NOT_ALLOWED", `${LOCATION_SERVICE}/targetReferences/${kind}/target`],
    ]);
  });

  it("allows no target from an empty list", () => {
    const { request, response } = hospitalResolvePair();
    const allowedTargets = { ...adapterBinding().allowedTargets, observer: [] };
    expect(rulesAndPaths(checkPair(schemas, request, response, adapterBinding({ allowedTargets })))).toEqual([
      ["RESP_TARGET_NOT_ALLOWED", `${LOCATION_SERVICE}/targetReferences/observer/target`],
    ]);
  });

  it("checks each kind against its own list: a target allowed for another kind is not allowed", () => {
    const { request, response } = hospitalResolvePair();
    const allowedTargets = {
      optimiser: [],
      orchestrator: ["t7-network-orchestrator", "t7-gurobi-optimiser"],
      observer: ["t7-observability-platform"],
    };
    expect(rulesAndPaths(checkPair(schemas, request, response, adapterBinding({ allowedTargets })))).toEqual([
      ["RESP_TARGET_NOT_ALLOWED", `${LOCATION_SERVICE}/targetReferences/optimiser/target`],
    ]);
  });

  it("passes a response with no target references under a binding that allows nothing", () => {
    const { request, response } = hospitalResolvePair();
    const changed = without(response, `${LOCATION_SERVICE}/targetReferences`);
    expect(checkPair(schemas, request, changed, adapterBinding({ allowedTargets: {} }))).toEqual(OK);
  });
});

describe("checkPair: RESP_SLA_UNKNOWN_TARGET (contract §4 Rules, §8 Tree; II-AC-043)", () => {
  const HOSPITAL_SLA_KEYS = ["maxJitterMs", "maxLatencyMs", "maxPacketLossPercent", "minAvailabilityPercent"];

  it("passes sla keys profile.targetNames lists, at any depth, a name with an empty description included", () => {
    // maxDowntimeMinutes has an empty description in profile.targetNames; it is still a target name.
    expect(checkBox({ [`${BOX.svc1}/sla`]: { maxDowntimeMinutes: 5, minLinkSpeedMbps: 1000 } })).toEqual(OK);
  });

  it("fails an sla key three levels deep that profile.targetNames does not list, at that key", () => {
    expect(rulesAndPaths(checkBox({ [`${BOX.svc1}/sla`]: { maxPortFlapsPerDay: 3 } }))).toEqual([
      ["RESP_SLA_UNKNOWN_TARGET", `${BOX.svc1}/sla/maxPortFlapsPerDay`],
    ]);
  });

  it("fails an unknown sla key on a top-level node: the hospital location service", () => {
    expect(rulesAndPaths(checkHospital({ [`${LOCATION_SERVICE}/sla/maxBurstMs`]: 5 }))).toEqual([
      ["RESP_SLA_UNKNOWN_TARGET", `${LOCATION_SERVICE}/sla/maxBurstMs`],
    ]);
  });

  it("reports one violation per unknown key, each at its own path, and none for the known keys beside them", () => {
    const result = checkBox({
      [`${BOX.port}/sla`]: { minLinkSpeedMbps: 1000, maxPortFlapsPerDay: 3, maxErrorsPerHour: 1 },
      [`${BOX.spe}/sla`]: { maxFanSpeedRpm: 2 },
    });
    expect(rulesAndPaths(result)).toEqual([
      ["RESP_SLA_UNKNOWN_TARGET", `${BOX.port}/sla/maxErrorsPerHour`],
      ["RESP_SLA_UNKNOWN_TARGET", `${BOX.port}/sla/maxPortFlapsPerDay`],
      ["RESP_SLA_UNKNOWN_TARGET", `${BOX.spe}/sla/maxFanSpeedRpm`],
    ]);
  });

  it("escapes the key in its path as a JSON Pointer token: max~rate/sec is max~0rate~1sec", () => {
    // The test helper unescapes the pointer, so this writes the key max~rate/sec.
    const escaped = `${LOCATION_SERVICE}/sla/max~0rate~1sec`;
    expect(
      Object.keys(
        valueAt(
          withValue(validFixture("resolve-response-hospital.json"), escaped, 5),
          `${LOCATION_SERVICE}/sla`,
        ) as object,
      ),
    ).toContain("max~rate/sec");
    expect(rulesAndPaths(checkHospital({ [escaped]: 5 }))).toEqual([["RESP_SLA_UNKNOWN_TARGET", escaped]]);
  });

  it("counts every sla key as unknown when the response has no profile", () => {
    const { request, response } = hospitalResolvePair();
    const result = checkPair(schemas, request, without(response, "/knowledge/profile"), adapterBinding());
    expect(rulesAndPaths(result)).toEqual(
      HOSPITAL_SLA_KEYS.map((key) => ["RESP_SLA_UNKNOWN_TARGET", `${LOCATION_SERVICE}/sla/${key}`]),
    );
  });

  it("counts every sla key as unknown when the profile has no targetNames", () => {
    const { request, response } = hospitalResolvePair();
    const result = checkPair(schemas, request, without(response, "/knowledge/profile/targetNames"), adapterBinding());
    expect(rulesAndPaths(result)).toEqual(
      HOSPITAL_SLA_KEYS.map((key) => ["RESP_SLA_UNKNOWN_TARGET", `${LOCATION_SERVICE}/sla/${key}`]),
    );
  });

  it("counts the sla keys of nested nodes as unknown too when the response has no profile", () => {
    const { request, response } = nestedBoxMigrationResolvePair();
    const result = checkPair(schemas, request, without(response, "/knowledge/profile"), bindingFor(request));
    expect(new Set(rules(result))).toEqual(new Set(["RESP_SLA_UNKNOWN_TARGET"]));
    for (const path of [
      `${BOX.port}/sla/minLinkSpeedMbps`,
      `${BOX.box2Port1}/sla/minAvailabilityPercent`,
      `${BOX.svc3First}/sla/minLinkSpeedMbps`,
      `${BOX.box2Port2}/sla/minAvailabilityPercent`,
    ]) {
      expect(result.violations, path).toContainEqual(
        expect.objectContaining({ rule: "RESP_SLA_UNKNOWN_TARGET", path }),
      );
    }
  });

  it("reads only targetNames' own members: an sla key named constructor is unknown", () => {
    expect(rulesAndPaths(checkHospital({ [`${LOCATION_SERVICE}/sla/constructor`]: 1 }))).toEqual([
      ["RESP_SLA_UNKNOWN_TARGET", `${LOCATION_SERVICE}/sla/constructor`],
    ]);
  });

  it("runs on any status: a partial resolve response", () => {
    const result = checkHospital({
      "/status": "partial",
      "/completeness": "partial",
      "/issues": [{ code: "truncated", severity: "warning" }],
      [`${LOCATION_SERVICE}/sla/maxBurstMs`]: 5,
    });
    expect(rulesAndPaths(result)).toEqual([["RESP_SLA_UNKNOWN_TARGET", `${LOCATION_SERVICE}/sla/maxBurstMs`]]);
  });

  it("runs on a response whose knowledge holds one top-level node and no profile", () => {
    const result = checkHospital({
      "/knowledge": {
        resources: [{ resourceId: "SYD-SEC-01", resourceType: "access-resource", sla: { maxLatencyMs: 10 } }],
      },
    });
    expect(rulesAndPaths(result)).toEqual([["RESP_SLA_UNKNOWN_TARGET", "/knowledge/resources/0/sla/maxLatencyMs"]]);
  });

  it("still runs when RESP_SCHEMA fails, beside it", () => {
    const result = checkHospital({
      [`${LOCATION_SERVICE}/sla/maxLatencyMs`]: "10",
      [`${LOCATION_SERVICE}/sla/maxBurstMs`]: 5,
    });
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_SCHEMA", keyword: "type", path: `${LOCATION_SERVICE}/sla/maxLatencyMs` }),
    );
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_SLA_UNKNOWN_TARGET", path: `${LOCATION_SERVICE}/sla/maxBurstMs` }),
    );
  });

  it("skips an sla that is not an object, which RESP_SCHEMA reports, without throwing", () => {
    const found = rules(checkHospital({ [`${LOCATION_SERVICE}/sla`]: "fast" }));
    expect(found).toContain("RESP_SCHEMA");
    expect(found).not.toContain("RESP_SLA_UNKNOWN_TARGET");
  });
});

describe("checkPair: RESP_SLA_UNKNOWN_TARGET on profile.classSla (contract §4 Rules, §8 Tree; II-AC-043)", () => {
  // The box-migration profile's classSla holds minAvailabilityPercent for critical-gold, standard
  // and best-effort; its targetNames list maxDowntimeMinutes (empty description),
  // minAvailabilityPercent, maxMigrationDurationHours and minLinkSpeedMbps.
  const CLASS_SLA = "/knowledge/profile/classSla";

  function classSlaPaths(result: ReturnType<typeof checkPair>): [string, string][] {
    return rulesAndPaths(result).filter(([, path]) => path.startsWith(`${CLASS_SLA}/`));
  }

  it("passes classSla keys profile.targetNames lists, a name with an empty description included", () => {
    expect(checkBox({ [`${CLASS_SLA}/standard/maxDowntimeMinutes`]: 30 })).toEqual(OK);
  });

  it("fails a classSla key profile.targetNames does not list, at /knowledge/profile/classSla/<class>/<key>", () => {
    expect(rulesAndPaths(checkBox({ [`${CLASS_SLA}/standard/maxJitterMs`]: 5 }))).toEqual([
      ["RESP_SLA_UNKNOWN_TARGET", `${CLASS_SLA}/standard/maxJitterMs`],
    ]);
  });

  it("fails the class-sla-unknown-target fixture there and nowhere else", () => {
    const request = validFixture("resolve-request-box-migration.json");
    const response = invalidFixture("resolve-response-box-migration-class-sla-unknown-target.json");
    expect(rulesAndPaths(checkPair(schemas, request, response, bindingFor(request)))).toEqual([
      ["RESP_SLA_UNKNOWN_TARGET", `${CLASS_SLA}/standard/maxJitterMs`],
    ]);
  });

  it("reports one violation per unknown key, in every class, and none for the known keys beside them", () => {
    const result = checkBox({
      [`${CLASS_SLA}/standard/maxJitterMs`]: 5,
      [`${CLASS_SLA}/standard/maxBurstMs`]: 2,
      [`${CLASS_SLA}/best-effort/maxErrorsPerHour`]: 1,
    });
    expect(rulesAndPaths(result)).toEqual([
      ["RESP_SLA_UNKNOWN_TARGET", `${CLASS_SLA}/best-effort/maxErrorsPerHour`],
      ["RESP_SLA_UNKNOWN_TARGET", `${CLASS_SLA}/standard/maxBurstMs`],
      ["RESP_SLA_UNKNOWN_TARGET", `${CLASS_SLA}/standard/maxJitterMs`],
    ]);
  });

  it("escapes the class and the key as JSON Pointer tokens: gold/plus and max~rate", () => {
    // The test helper unescapes the pointer, so this writes the class gold/plus.
    const result = checkBox({ [`${CLASS_SLA}/gold~1plus`]: { "max~rate": 1 } });
    expect(rulesAndPaths(result)).toEqual([["RESP_SLA_UNKNOWN_TARGET", `${CLASS_SLA}/gold~1plus/max~0rate`]]);
  });

  it("counts every classSla key as unknown when the profile has no targetNames", () => {
    const { request, response } = boxMigrationResolvePair();
    const result = checkPair(
      schemas,
      request,
      without(response, "/knowledge/profile/targetNames"),
      bindingFor(request),
    );
    expect(new Set(rules(result))).toEqual(new Set(["RESP_SLA_UNKNOWN_TARGET"]));
    expect(classSlaPaths(result)).toEqual([
      ["RESP_SLA_UNKNOWN_TARGET", `${CLASS_SLA}/best-effort/minAvailabilityPercent`],
      ["RESP_SLA_UNKNOWN_TARGET", `${CLASS_SLA}/critical-gold/minAvailabilityPercent`],
      ["RESP_SLA_UNKNOWN_TARGET", `${CLASS_SLA}/standard/minAvailabilityPercent`],
    ]);
  });

  it("has no classSla to check when the response has no profile: only the nodes' sla keys are reported", () => {
    // classSla lives in the profile, so with no profile every reported key is a node's own sla key.
    const { request, response } = boxMigrationResolvePair();
    const result = checkPair(schemas, request, without(response, "/knowledge/profile"), bindingFor(request));
    expect(result.violations.length).toBeGreaterThan(0);
    expect(new Set(rules(result))).toEqual(new Set(["RESP_SLA_UNKNOWN_TARGET"]));
    expect(result.violations.filter((violation) => violation.path.startsWith("/knowledge/profile/"))).toEqual([]);
  });

  it("reads only targetNames' own members: a classSla key named constructor is unknown", () => {
    expect(rulesAndPaths(checkBox({ [`${CLASS_SLA}/standard/constructor`]: 1 }))).toEqual([
      ["RESP_SLA_UNKNOWN_TARGET", `${CLASS_SLA}/standard/constructor`],
    ]);
  });

  it("still runs when RESP_SCHEMA fails, beside it: a classSla value that is text", () => {
    const pointer = `${CLASS_SLA}/standard/maxJitterMs`;
    const result = checkBox({ [pointer]: "5" });
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_SCHEMA", keyword: "type", path: pointer }),
    );
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_SLA_UNKNOWN_TARGET", path: pointer }),
    );
  });

  // The text and null entries were added at the round-2 GREEN re-check, where the mutant that drops
  // the entry guard survived: a number has no keys, but text has one per character and null throws.
  it.each([
    ["a classSla entry that is a number", `${CLASS_SLA}/standard`, 99.5],
    ["a classSla entry that is text", `${CLASS_SLA}/standard`, "99.5"],
    ["a classSla entry that is null", `${CLASS_SLA}/standard`, null],
    ["a classSla that is text", CLASS_SLA, "standard"],
  ])("skips %s, which RESP_SCHEMA reports, without throwing", (_label, pointer, value) => {
    let found: string[] = [];
    expect(() => {
      found = rules(checkBox({ [pointer]: value }));
    }).not.toThrow();
    expect(found).toContain("RESP_SCHEMA");
    expect(found).not.toContain("RESP_SLA_UNKNOWN_TARGET");
  });

  it("runs on a response whose profile holds only targetNames and classSla, beside one top-level node", () => {
    const result = checkHospital({
      "/knowledge": {
        profile: { targetNames: { maxLatencyMs: "" }, classSla: { gold: { maxLatencyMs: 10, maxBurstMs: 1 } } },
        resources: [{ resourceId: "SYD-SEC-01", resourceType: "access-resource" }],
      },
    });
    expect(rulesAndPaths(result)).toEqual([["RESP_SLA_UNKNOWN_TARGET", `${CLASS_SLA}/gold/maxBurstMs`]]);
  });

  // Orchestrator decision, round 2: the classSla check runs on any response that carries
  // knowledge.profile.classSla, with or without nodes in knowledge.resources; the node sla, conflict
  // and cycle checks stay with knowledge.resources. With no operation (issue #937), II MS asks for
  // the profile kind in the one knowledge call, so these use the box-migration pair with a request
  // for the profile kind alone and an answer with no node.
  function profileKindOnly(changes: Readonly<Record<string, unknown>>): ReturnType<typeof checkPair> {
    const { request, response } = boxMigrationResolvePair();
    const asked = withValue(request, "/knowledgeRequired", ["profile"]);
    const changed = withValues(response, { "/knowledge/resources": [], ...changes });
    return checkPair(schemas, asked, changed, bindingFor(asked));
  }

  it("checks classSla on the answer to a request for the profile kind alone, with no node in knowledge.resources", () => {
    expect(rulesAndPaths(profileKindOnly({ [`${CLASS_SLA}/standard/maxJitterMs`]: 5 }))).toEqual([
      ["RESP_SLA_UNKNOWN_TARGET", `${CLASS_SLA}/standard/maxJitterMs`],
    ]);
  });

  it("passes the answer to a request for the profile kind alone whose classSla keys are all target names", () => {
    expect(profileKindOnly({ [`${CLASS_SLA}/standard/maxDowntimeMinutes`]: 30 })).toEqual(OK);
  });

  it("checks classSla on a partial resolve response with no knowledge.resources", () => {
    const { request, response } = boxMigrationResolvePair();
    const changed = withValues(without(response, "/knowledge/resources"), {
      "/status": "partial",
      "/completeness": "partial",
      "/issues": [{ code: "part-unavailable", severity: "error" }],
      [`${CLASS_SLA}/standard/maxJitterMs`]: 5,
    });
    expect(rulesAndPaths(checkPair(schemas, request, changed, bindingFor(request)))).toEqual([
      ["RESP_SLA_UNKNOWN_TARGET", `${CLASS_SLA}/standard/maxJitterMs`],
    ]);
  });

  it("checks classSla on a partial hospital response whose knowledge holds the profile only", () => {
    const result = checkHospital({
      "/status": "partial",
      "/completeness": "partial",
      "/issues": [{ code: "part-unavailable", severity: "error" }],
      "/knowledge": {
        profile: { targetNames: { maxLatencyMs: "" }, classSla: { gold: { maxLatencyMs: 10, maxBurstMs: 1 } } },
      },
    });
    expect(rulesAndPaths(result)).toEqual([["RESP_SLA_UNKNOWN_TARGET", `${CLASS_SLA}/gold/maxBurstMs`]]);
  });
});

describe("checkPair: RESP_NODE_CONFLICT (contract §4 Rules, §8 Tree; II-AC-043)", () => {
  it("passes a node repeated with identical fields, its contains included: svc-3 under two ports", () => {
    const child = [{ resourceId: "svc-3/vlan-210", resourceType: "vlan", attributes: { tagging: "dot1q" } }];
    expect(checkBox({ [`${BOX.svc3First}/contains`]: child, [`${BOX.svc3Second}/contains`]: child })).toEqual(OK);
  });

  it("ignores key order: a repeat with its members, and its nested members, in another order passes", () => {
    const { response } = nestedBoxMigrationResolvePair();
    const first = valueAt(response, BOX.svc3First) as Record<string, unknown>;
    const reordered = Object.fromEntries(
      Object.entries(first)
        .reverse()
        .map(([key, value]) => [
          key,
          value !== null && typeof value === "object" && !Array.isArray(value)
            ? Object.fromEntries(Object.entries(value).reverse())
            : value,
        ]),
    );
    expect(Object.keys(reordered)).not.toEqual(Object.keys(first));
    expect(checkBox({ [BOX.svc3Second]: reordered })).toEqual(OK);
  });

  it("fails a repeat that differs in one field, once, at the later occurrence", () => {
    expect(rulesAndPaths(checkBox({ [`${BOX.svc3Second}/resourceClass`]: "best-effort" }))).toEqual([
      ["RESP_NODE_CONFLICT", BOX.svc3Second],
    ]);
  });

  it("fails a repeat that differs only in its contains", () => {
    const child = [{ resourceId: "svc-3/vlan-210", resourceType: "vlan" }];
    expect(rulesAndPaths(checkBox({ [`${BOX.svc3Second}/contains`]: child }))).toEqual([
      ["RESP_NODE_CONFLICT", BOX.svc3Second],
    ]);
  });

  it("fails a repeat whose contains differ only further down, at the repeat", () => {
    const grandchild = { resourceId: "svc-3/vlan-210/queue-1", resourceType: "queue" };
    const child = (inner: unknown) => [{ resourceId: "svc-3/vlan-210", resourceType: "vlan", contains: [inner] }];
    const result = checkBox({
      [`${BOX.svc3First}/contains`]: child(grandchild),
      [`${BOX.svc3Second}/contains`]: child({ ...grandchild, attributes: { scheduler: "wfq" } }),
    });
    expect(new Set(rules(result))).toEqual(new Set(["RESP_NODE_CONFLICT"]));
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_NODE_CONFLICT", path: BOX.svc3Second }),
    );
  });

  it("compares unknown members: a repeat with an additive member the first lacks fails", () => {
    expect(rulesAndPaths(checkBox({ [`${BOX.svc3Second}/placement`]: { vlan: 210 } }))).toEqual([
      ["RESP_NODE_CONFLICT", BOX.svc3Second],
    ]);
  });

  it("compares each later occurrence with the first: two that differ from it fail, though they agree", () => {
    const { response } = nestedBoxMigrationResolvePair();
    const differing = nodeWith(response, BOX.svc3First, { "/resourceClass": "best-effort" });
    const thirdPort = { resourceId: "box-2/internet-port-3", resourceType: "port", contains: [differing] };
    const result = checkBox({ [BOX.svc3Second]: differing, "/knowledge/resources/1/contains/2": thirdPort });
    expect(rulesAndPaths(result)).toEqual([
      ["RESP_NODE_CONFLICT", BOX.svc3Second],
      ["RESP_NODE_CONFLICT", "/knowledge/resources/1/contains/2/contains/0"],
    ]);
  });

  it("walks depth-first in pre-order: a top-level copy after box-1 is later than box-1's nested svc-1", () => {
    const { response } = nestedBoxMigrationResolvePair();
    const resources = valueAt(response, "/knowledge/resources") as unknown[];
    const topLevelCopy = { resourceId: "svc-1", resourceType: "service" };
    const result = checkBox({ "/knowledge/resources": [resources[0], topLevelCopy, ...resources.slice(1)] });
    expect(rulesAndPaths(result)).toEqual([["RESP_NODE_CONFLICT", "/knowledge/resources/1"]]);
  });

  it("treats a resourceId reused outside its ancestors as a conflict, not a cycle", () => {
    // svc-5 renamed box-2 comes first in pre-order, so the real box-2 is the later occurrence.
    expect(rulesAndPaths(checkBox({ [`${BOX.svc5}/resourceId`]: "box-2" }))).toEqual([
      ["RESP_NODE_CONFLICT", BOX.box2],
    ]);
  });

  it("ignores object member order at every depth: the second svc-3 with every object's members reversed passes", () => {
    const { response } = nestedBoxMigrationResolvePair();
    const first = valueAt(response, BOX.svc3First);
    const reversed = reverseMembers(first);
    expect(JSON.stringify(reversed)).not.toBe(JSON.stringify(first));
    expect(checkBox({ [BOX.svc3Second]: reversed })).toEqual(OK);
  });

  it.each([
    ["roles", "/roles", ["primary", "secondary"], ["secondary", "primary"]],
    [
      "contains",
      "/contains",
      [
        { resourceId: "svc-3/vlan-210", resourceType: "vlan" },
        { resourceId: "svc-3/vlan-211", resourceType: "vlan" },
      ],
      [
        { resourceId: "svc-3/vlan-211", resourceType: "vlan" },
        { resourceId: "svc-3/vlan-210", resourceType: "vlan" },
      ],
    ],
  ])(
    "treats array order as significant: a repeat with its %s in another order fails",
    (_label, member, first, second) => {
      const result = checkBox({ [`${BOX.svc3First}${member}`]: first, [`${BOX.svc3Second}${member}`]: second });
      expect(rulesAndPaths(result)).toEqual([["RESP_NODE_CONFLICT", BOX.svc3Second]]);
    },
  );

  it("passes a child listed twice in one contains: svc-1 twice under box-1's port", () => {
    const { response } = nestedBoxMigrationResolvePair();
    const result = checkBox({ [`${BOX.port}/contains/2`]: nodeWith(response, BOX.svc1) });
    expect(result).toEqual(OK);
  });

  it("fails a child listed twice in one contains when the copies differ, at the later one", () => {
    const { response } = nestedBoxMigrationResolvePair();
    const differing = nodeWith(response, BOX.svc1, { "/resourceClass": "standard" });
    expect(rulesAndPaths(checkBox({ [`${BOX.port}/contains/2`]: differing }))).toEqual([
      ["RESP_NODE_CONFLICT", `${BOX.port}/contains/2`],
    ]);
  });

  it("passes the reordered-repeat and duplicate-child fixtures, which differ from the base only in those ways", () => {
    const request = validFixture("resolve-request-box-migration.json");
    const reordered = validFixture("resolve-response-box-migration-reordered-repeat.json");
    const duplicate = validFixture("resolve-response-box-migration-duplicate-child.json");
    expect(Object.keys(valueAt(reordered, BOX.svc3Second) as object)).not.toEqual(
      Object.keys(valueAt(reordered, BOX.svc3First) as object),
    );
    expect(valueAt(duplicate, `${BOX.port}/contains/2`)).toEqual(valueAt(duplicate, BOX.svc1));
    for (const response of [reordered, duplicate]) {
      expect(checkPair(schemas, request, response, bindingFor(request))).toEqual(OK);
    }
  });

  it("runs on a response whose knowledge holds two top-level nodes and no profile: one resourceId, two types", () => {
    const result = checkHospital({
      "/knowledge": {
        resources: [
          { resourceId: "SYD-SEC-01", resourceType: "access-resource" },
          { resourceId: "SYD-SEC-01", resourceType: "mobile-access" },
        ],
      },
    });
    expect(rulesAndPaths(result)).toEqual([["RESP_NODE_CONFLICT", "/knowledge/resources/1"]]);
  });
});

describe("checkPair: RESP_NODE_CYCLE (contract §4 Rules, §8 Tree; II-AC-043)", () => {
  it("fails a node directly inside a node with its own resourceId, once, and not also as a conflict", () => {
    const inner = `${BOX.port}/contains/2`;
    expect(rulesAndPaths(checkBox({ [inner]: { resourceId: "box-1/ethernet-port-2", resourceType: "port" } }))).toEqual(
      [["RESP_NODE_CYCLE", inner]],
    );
  });

  it("fails a deeper cycle: box-1 inside its own service, three levels down, at the repeated node", () => {
    const result = checkBox({ [`${BOX.svc1}/contains`]: [{ resourceId: "box-1", resourceType: "device" }] });
    expect(rulesAndPaths(result)).toEqual([["RESP_NODE_CYCLE", `${BOX.svc1}/contains/0`]]);
  });

  it("does not descend into the repeated node: a second cycle and a conflicting copy under it are not reported", () => {
    // Without the stop, box-1 under box-1 would be a second cycle, and the real svc-5, later in
    // pre-order than this copy, would conflict with it.
    const cycle = {
      resourceId: "box-1",
      resourceType: "device",
      contains: [
        { resourceId: "box-1", resourceType: "device" },
        { resourceId: "svc-5", resourceType: "service", resourceClass: "critical-gold" },
      ],
    };
    expect(rulesAndPaths(checkBox({ [`${BOX.svc1}/contains`]: [cycle] }))).toEqual([
      ["RESP_NODE_CYCLE", `${BOX.svc1}/contains/0`],
    ]);
  });

  it("does not count a repeat in another branch as a cycle: svc-3 under two ports of box-2", () => {
    expect(rules(checkBox({}))).not.toContain("RESP_NODE_CYCLE");
  });

  it("runs on a box-migration response whose tree is one device that holds itself", () => {
    const result = checkLinked({
      "/knowledge/resources": [
        { resourceId: "box-1", resourceType: "device", contains: [{ resourceId: "box-1", resourceType: "device" }] },
      ],
    });
    expect(rulesAndPaths(result)).toEqual([["RESP_NODE_CYCLE", "/knowledge/resources/0/contains/0"]]);
  });
});

describe("RESP_NODE_MISPLACED: a node only in knowledge.resources[] or a contains[] (contract §4 Rules, §8 Tree; II-AC-053)", () => {
  // A node is an object with both resourceId and resourceType; these carry nothing else, so only the
  // placement rule can fail them.
  const stray = (id = "stray-1"): JsonObject => ({ resourceId: id, resourceType: "device" });

  it.each([
    ["a root additive member", "/hiddenNode"],
    ["knowledge.extension", "/knowledge/extension"],
    ["a node's metrics", "/knowledge/resources/1/metrics/extra"],
    ["a node's metrics.current", "/knowledge/resources/2/metrics/current/extra"],
    ["an additive member of a node", `${LOCATION_SERVICE}/twin`],
  ])("fails a node in %s, once, at its path", (_label, pointer) => {
    const result = checkHospital({ [pointer]: stray() });
    expect(rulesAndPaths(result)).toEqual([["RESP_NODE_MISPLACED", pointer]]);
    expect(result.violations[0].keyword).toBeUndefined();
    expect(result.violations[0].message.length).toBeGreaterThan(0);
  });

  it("fails a node inside an array, at its index: a root additive array and a node's additive array", () => {
    const result = checkHospital({
      "/extras": [{ note: "not a node" }, stray("stray-1")],
      [`${LOCATION_SERVICE}/tags`]: ["primary-site", stray("stray-2")],
    });
    expect(rulesAndPaths(result)).toEqual([
      ["RESP_NODE_MISPLACED", "/extras/1"],
      ["RESP_NODE_MISPLACED", `${LOCATION_SERVICE}/tags/1`],
    ]);
  });

  it("fails a node in an additive member of a node three levels deep", () => {
    const pointer = `${BOX.svc1}/placement`;
    expect(rulesAndPaths(checkBox({ [pointer]: { vlan: 210, twin: stray() } }))).toEqual([
      ["RESP_NODE_MISPLACED", `${pointer}/twin`],
    ]);
  });

  it("reports one violation per misplaced node", () => {
    const result = checkHospital({ "/hiddenNode": stray("stray-1"), "/knowledge/extension": stray("stray-2") });
    expect(rulesAndPaths(result)).toEqual([
      ["RESP_NODE_MISPLACED", "/hiddenNode"],
      ["RESP_NODE_MISPLACED", "/knowledge/extension"],
    ]);
  });

  it("does not descend into a misplaced node: nodes in its contains and its members are not reported again", () => {
    const outer = {
      ...stray("stray-1"),
      contains: [stray("stray-2")],
      twin: stray("stray-3"),
      list: [stray("stray-4")],
    };
    expect(rulesAndPaths(checkHospital({ "/knowledge/extension": outer }))).toEqual([
      ["RESP_NODE_MISPLACED", "/knowledge/extension"],
    ]);
  });

  // Orchestrator decision (a): a misplaced node gets RESP_NODE_MISPLACED only. The target and sla
  // rules do not read its data, and nothing inside it is reported.
  it("reports a misplaced node with an undeclared sla name and a forbidden target once, as RESP_NODE_MISPLACED only", () => {
    const hidden = {
      resourceId: "hidden-node",
      resourceType: "device",
      sla: { undeclaredTarget: 1 },
      targetReferences: { optimiser: { target: "forbidden-target" } },
      contains: [
        {
          resourceId: "hidden-child",
          resourceType: "port",
          sla: { anotherUndeclaredTarget: 2 },
          targetReferences: { observer: { target: "another-forbidden-target" } },
        },
      ],
    };
    expect(rulesAndPaths(checkHospital({ "/knowledge/extension": hidden }))).toEqual([
      ["RESP_NODE_MISPLACED", "/knowledge/extension"],
    ]);
  });

  it("does not count a misplaced node toward the candidate maximum", () => {
    // The hospital response has three placed nodes; a maximum of 3 passes them, and the misplaced
    // node is reported only as misplaced.
    const { request, response } = hospitalResolvePair();
    const limited = withValue(request, "/limits/maxCandidates", 3);
    const changed = withValue(response, "/knowledge/extension", stray());
    expect(rulesAndPaths(checkPair(schemas, limited, changed, bindingFor(limited)))).toEqual([
      ["RESP_NODE_MISPLACED", "/knowledge/extension"],
    ]);
  });

  // Orchestrator decision (a): a node is placed only as an item of knowledge.resources[] or of the
  // contains[] of a placed node, because contains[] is a node field.
  it.each([
    ["a non-node additive object under knowledge", "/knowledge/extension", "/knowledge/extension/contains/0"],
    ["a root additive object", "/wrapper", "/wrapper/contains/0"],
    [
      "a non-node additive member of a placed node",
      `${LOCATION_SERVICE}/placement`,
      `${LOCATION_SERVICE}/placement/contains/0`,
    ],
  ])("reports a node in the contains of %s as misplaced, at its own path", (_label, pointer, nodePath) => {
    expect(rulesAndPaths(checkHospital({ [pointer]: { note: "not a node", contains: [stray()] } }))).toEqual([
      ["RESP_NODE_MISPLACED", nodePath],
    ]);
  });

  it("reports a node in a resources array anywhere but knowledge.resources as misplaced", () => {
    expect(rulesAndPaths(checkHospital({ "/knowledge/extension": { resources: [stray()] } }))).toEqual([
      ["RESP_NODE_MISPLACED", "/knowledge/extension/resources/0"],
    ]);
  });

  // Added at the GREEN re-check, where the mutant that places knowledge.resources at any depth
  // survived: only the response's own knowledge.resources places a node.
  it.each([
    ["a root additive member", "/wrapper", { knowledge: { resources: [stray()] } }, "/wrapper/knowledge/resources/0"],
    [
      "a placed node's additive member",
      `${LOCATION_SERVICE}/knowledge`,
      { resources: [stray()] },
      `${LOCATION_SERVICE}/knowledge/resources/0`,
    ],
  ])("reports a node in a knowledge.resources nested in %s as misplaced", (_label, pointer, value, nodePath) => {
    expect(rulesAndPaths(checkHospital({ [pointer]: value }))).toEqual([["RESP_NODE_MISPLACED", nodePath]]);
  });

  it("reports a misplaced node that has a contains at its own path only, its children unreported", () => {
    const outer = { ...stray("stray-1"), contains: [stray("stray-2"), stray("stray-3")] };
    expect(rulesAndPaths(checkHospital({ "/knowledge/extension": outer }))).toEqual([
      ["RESP_NODE_MISPLACED", "/knowledge/extension"],
    ]);
  });

  // Orchestrator decision (a): an object in a placed position counts as placed even when it lacks
  // resourceType, as treeNodes reads it, so its children stay placed; RESP_SCHEMA reports the gap.
  it("keeps the children of a placed item with no resourceType placed: only RESP_SCHEMA reports it", () => {
    const result = checkBox({
      [BOX.port]: without(valueAt(nestedBoxMigrationResolvePair().response, BOX.port), "/resourceType"),
    });
    expect(new Set(rules(result))).toEqual(new Set(["RESP_SCHEMA"]));
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_SCHEMA", keyword: "required", path: `${BOX.port}/resourceType` }),
    );
  });

  it("passes a relationship item, which has no resourceType and is not a node", () => {
    const relationships = [{ type: "servedBy", resourceId: "SYD-PRI-01", note: "an additive member" }];
    expect(checkHospital({ [`${LOCATION_SERVICE}/relationships`]: relationships })).toEqual(OK);
  });

  it("fails a relationship item that also carries resourceType, which makes it a node", () => {
    const relationships = [{ type: "servedBy", resourceId: "SYD-PRI-01", resourceType: "access-resource" }];
    expect(rulesAndPaths(checkHospital({ [`${LOCATION_SERVICE}/relationships`]: relationships }))).toEqual([
      ["RESP_NODE_MISPLACED", `${LOCATION_SERVICE}/relationships/0`],
    ]);
  });

  it.each([
    ["only resourceId", { resourceId: "stray-1", note: "x" }],
    ["only resourceType", { resourceType: "device", note: "x" }],
  ])("passes an additive object with %s, which is not a node", (_label, value) => {
    expect(checkHospital({ "/knowledge/extension": value })).toEqual(OK);
  });

  it("passes every node in knowledge.resources[] and in contains[] at any depth: the nested and linked box responses", () => {
    expect(rules(checkBox({}))).not.toContain("RESP_NODE_MISPLACED");
    expect(rules(checkLinked({}))).not.toContain("RESP_NODE_MISPLACED");
  });

  it("runs on the linked box-migration response and on the hospital response with no profile, each with a node in an additive member", () => {
    expect(rulesAndPaths(checkLinked({ "/knowledge/extension": stray() }))).toEqual([
      ["RESP_NODE_MISPLACED", "/knowledge/extension"],
    ]);
    const request = validFixture("resolve-request-hospital.json");
    const response = withValue(validFixture("resolve-response-hospital-no-profile.json"), "/hiddenNode", stray());
    expect(rulesAndPaths(checkPair(schemas, request, response, bindingFor(request)))).toEqual([
      ["RESP_NODE_MISPLACED", "/hiddenNode"],
    ]);
  });

  it("needs no request: checkUnpairedResponse reports it", () => {
    const { response } = hospitalResolvePair();
    expect(rulesAndPaths(checkUnpairedResponse(schemas, withValue(response, "/knowledge/extension", stray())))).toEqual(
      [["RESP_NODE_MISPLACED", "/knowledge/extension"]],
    );
  });

  it("still runs when RESP_SCHEMA fails, beside it", () => {
    const { request, response } = hospitalResolvePair();
    const broken = withValue(without(response, "/kpVersion"), "/knowledge/extension", stray());
    const result = checkPair(schemas, request, broken, adapterBinding());
    expect(result.violations).toContainEqual(expect.objectContaining({ rule: "RESP_SCHEMA", path: "/kpVersion" }));
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_NODE_MISPLACED", path: "/knowledge/extension" }),
    );
  });

  it("fails the node-misplaced fixture there and nowhere else", () => {
    const request = validFixture("resolve-request-hospital.json");
    const response = invalidFixture("resolve-response-hospital-node-misplaced.json");
    expect(rulesAndPaths(checkPair(schemas, request, response, bindingFor(request)))).toEqual([
      ["RESP_NODE_MISPLACED", "/knowledge/extension"],
    ]);
  });
});

// Containment links (design.md of docs-adapter-linked-services-gzip, Rule details for the harness;
// contract §4 Rules and §8 Tree). A containment type is a key of knowledge.profile.relationshipTypes
// whose meaning is exactly "containment"; with no profile nothing is a containment link. A
// containment link is a relationship item, on a placed node, whose type is a containment type; it
// names the container of the node that carries it. Neither rule needs a request.
const CONTAINMENT_RULES: readonly string[] = ["RESP_CONTAINMENT_UNRESOLVED", "RESP_CONTAINMENT_CYCLE"];

/** The containment violations of `result`, as [rule, path]. */
function containmentFindings(result: { violations: readonly { rule: string; path: string }[] }): [string, string][] {
  return rulesAndPaths(result).filter(([rule]) => CONTAINMENT_RULES.includes(rule));
}

function link(type: string, resourceId: string): { type: string; resourceId: string } {
  return { type, resourceId };
}

/** The relationships of the linked box response's node at `pointer`; none when it has no member. */
function linksAt(pointer: string): unknown[] {
  return (valueAt(boxMigrationResolvePair().response, `${pointer}/relationships`) as unknown[] | undefined) ?? [];
}

describe("checkPair: RESP_CONTAINMENT_UNRESOLVED (contract §4 Rules, §8 Tree; II-AC-055)", () => {
  it("passes the linked box response: every containment link names a node in it, top-level or nested", () => {
    const { response } = boxMigrationResolvePair();
    expect(valueAt(response, `${LINKED.svc1}/relationships/2`)).toEqual(link("carriedOn", "box-1/ethernet-port-2"));
    expect(valueAt(response, `${LINKED.port}/resourceId`)).toBe("box-1/ethernet-port-2");
    expect(checkLinked({})).toEqual(OK);
  });

  it("fails a containment link to a missing node, once, at the relationship item, with no keyword", () => {
    const pointer = `${LINKED.svc1}/relationships/2`;
    const result = checkLinked({ [`${pointer}/resourceId`]: "box-1/ethernet-port-9" });
    expect(rulesAndPaths(result)).toEqual([["RESP_CONTAINMENT_UNRESOLVED", pointer]]);
    expect(result.violations[0].keyword).toBeUndefined();
    expect(result.violations[0].message.length).toBeGreaterThan(0);
  });

  it("fails the containment-unresolved fixture there and nowhere else", () => {
    const request = validFixture("resolve-request-box-migration.json");
    const response = invalidFixture("resolve-response-box-migration-containment-unresolved.json");
    expect(rulesAndPaths(checkPair(schemas, request, response, bindingFor(request)))).toEqual([
      ["RESP_CONTAINMENT_UNRESOLVED", "/knowledge/resources/3/relationships/2"],
    ]);
  });

  it("reports one violation per bad link, each at its own path, for each containment type, in path order", () => {
    const result = checkLinked({
      [`${LINKED.svc5}/relationships/1/resourceId`]: "box-1/ethernet-port-9",
      [`${LINKED.svc1}/relationships/2/resourceId`]: "box-1/ethernet-port-9",
      [`${LINKED.svc1}/relationships/0/resourceId`]: "box-9",
    });
    expect(rulesAndPaths(result)).toEqual([
      ["RESP_CONTAINMENT_UNRESOLVED", `${LINKED.svc1}/relationships/0`],
      ["RESP_CONTAINMENT_UNRESOLVED", `${LINKED.svc1}/relationships/2`],
      ["RESP_CONTAINMENT_UNRESOLVED", `${LINKED.svc5}/relationships/1`],
    ]);
  });

  it("checks the links of a nested node, at its own relationship item", () => {
    const result = checkLinked({ [`${LINKED.port}/relationships`]: [link("supportedBy", "box-9")] });
    expect(rulesAndPaths(result)).toEqual([["RESP_CONTAINMENT_UNRESOLVED", `${LINKED.port}/relationships/0`]]);
  });

  it("passes a link to a nested node and to a top-level node from a nested node", () => {
    const result = checkLinked({
      [`${LINKED.box2Port1}/relationships`]: [link("supportedBy", "spe-1"), link("carriedOn", "box-1/ethernet-port-2")],
    });
    expect(result).toEqual(OK);
  });

  it("reports a repeated node's bad link at each occurrence: a vlan nested in both ports of box-2", () => {
    const vlan = { resourceId: "box-2/vlan-7", resourceType: "vlan", relationships: [link("supportedBy", "box-9")] };
    const result = checkLinked({ [`${LINKED.box2Port1}/contains`]: [vlan], [`${LINKED.box2Port2}/contains`]: [vlan] });
    expect(rulesAndPaths(result)).toEqual([
      ["RESP_CONTAINMENT_UNRESOLVED", `${LINKED.box2Port1}/contains/0/relationships/0`],
      ["RESP_CONTAINMENT_UNRESOLVED", `${LINKED.box2Port2}/contains/0/relationships/0`],
    ]);
  });

  it("does not check a type whose meaning is not containment: the hospital's links to resources it does not return pass", () => {
    const { response } = hospitalResolvePair();
    const ids = (valueAt(response, "/knowledge/resources") as JsonObject[]).map((node) => node.resourceId);
    expect(valueAt(response, `${LOCATION_SERVICE}/relationships/1`)).toEqual(link("servedBy", "SYD-PRI-02"));
    expect(ids).not.toContain("SYD-PRI-02");
    expect(checkHospital({})).toEqual(OK);
  });

  it("does not check a link once its type's meaning is no longer containment", () => {
    const result = checkLinked({
      "/knowledge/profile/relationshipTypes/carriedOn/meaning": "The service rides on the named port.",
      [`${LINKED.svc1}/relationships/2/resourceId`]: "box-1/ethernet-port-9",
    });
    expect(result).toEqual(OK);
  });

  it.each(["Containment", "CONTAINMENT", " containment", "containment ", "contains", "containment link"])(
    "compares the meaning exactly: %j is not containment",
    (meaning) => {
      const result = checkLinked({
        "/knowledge/profile/relationshipTypes/carriedOn/meaning": meaning,
        [`${LINKED.svc1}/relationships/2/resourceId`]: "box-1/ethernet-port-9",
      });
      expect(result).toEqual(OK);
    },
  );

  it("does not check a type the profile does not declare", () => {
    expect(checkLinked({ [`${LINKED.svc1}/relationships/2`]: link("hostedOn", "box-1/ethernet-port-9") })).toEqual(OK);
  });

  it("reads only relationshipTypes' own members: a link of type constructor is not containment", () => {
    expect(checkLinked({ [`${LINKED.svc1}/relationships/2`]: link("constructor", "box-1/ethernet-port-9") })).toEqual(
      OK,
    );
  });

  it("treats nothing as containment when the response has no profile", () => {
    const { request, response } = boxMigrationResolvePair();
    const changed = withValue(
      without(response, "/knowledge/profile"),
      `${LINKED.svc1}/relationships/2/resourceId`,
      "x",
    );
    const result = checkPair(schemas, request, changed, bindingFor(request));
    expect(new Set(rules(result))).toEqual(new Set(["RESP_SLA_UNKNOWN_TARGET"]));
  });

  it("treats nothing as containment when the profile has no relationshipTypes", () => {
    const { request, response } = boxMigrationResolvePair();
    const changed = withValue(
      without(response, "/knowledge/profile/relationshipTypes"),
      `${LINKED.svc1}/relationships/2/resourceId`,
      "box-1/ethernet-port-9",
    );
    expect(checkPair(schemas, request, changed, bindingFor(request))).toEqual(OK);
  });

  it("counts placed nodes only: a link to an id that only a misplaced node carries is unresolved", () => {
    const result = checkLinked({
      "/knowledge/extension": { resourceId: "box-9", resourceType: "device" },
      [`${LINKED.svc1}/relationships/0/resourceId`]: "box-9",
    });
    expect(rulesAndPaths(result)).toEqual([
      ["RESP_CONTAINMENT_UNRESOLVED", `${LINKED.svc1}/relationships/0`],
      ["RESP_NODE_MISPLACED", "/knowledge/extension"],
    ]);
  });

  it("does not check a misplaced node's links: it is reported as RESP_NODE_MISPLACED only", () => {
    const stray = { resourceId: "stray-1", resourceType: "device", relationships: [link("supportedBy", "box-9")] };
    expect(rulesAndPaths(checkLinked({ "/knowledge/extension": stray }))).toEqual([
      ["RESP_NODE_MISPLACED", "/knowledge/extension"],
    ]);
  });

  it("runs on any status: a partial resolve response", () => {
    const result = checkLinked({
      "/status": "partial",
      "/completeness": "partial",
      "/issues": [{ code: "part-unavailable", severity: "error" }],
      [`${LINKED.svc1}/relationships/2/resourceId`]: "box-1/ethernet-port-9",
    });
    expect(rulesAndPaths(result)).toEqual([["RESP_CONTAINMENT_UNRESOLVED", `${LINKED.svc1}/relationships/2`]]);
  });

  it("runs on a response whose knowledge holds one top-level node and a profile with one containment type", () => {
    const result = checkHospital({
      "/knowledge": {
        profile: { relationshipTypes: { carriedOn: { meaning: "containment" } } },
        resources: [
          {
            resourceId: "SYD-SEC-01",
            resourceType: "access-resource",
            relationships: [link("carriedOn", "SYD-SEC-09")],
          },
        ],
      },
    });
    expect(rulesAndPaths(result)).toEqual([["RESP_CONTAINMENT_UNRESOLVED", "/knowledge/resources/0/relationships/0"]]);
  });

  it("needs no request: checkUnpairedResponse reports it", () => {
    const response = invalidFixture("resolve-response-box-migration-containment-unresolved.json");
    expect(rulesAndPaths(checkUnpairedResponse(schemas, response))).toEqual([
      ["RESP_CONTAINMENT_UNRESOLVED", "/knowledge/resources/3/relationships/2"],
    ]);
  });

  it("still runs when RESP_SCHEMA fails, beside it", () => {
    const { request, response } = boxMigrationResolvePair();
    const broken = withValue(
      without(response, "/kpVersion"),
      `${LINKED.svc1}/relationships/2/resourceId`,
      "box-1/ethernet-port-9",
    );
    const result = checkPair(schemas, request, broken, bindingFor(request));
    expect(result.violations).toContainEqual(expect.objectContaining({ rule: "RESP_SCHEMA", path: "/kpVersion" }));
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_CONTAINMENT_UNRESOLVED", path: `${LINKED.svc1}/relationships/2` }),
    );
  });
});

describe("checkPair: RESP_CONTAINMENT_CYCLE (contract §4 Rules, §8 Tree; II-AC-043)", () => {
  // A cycle in the graph of containers, nesting edges plus containment links, that uses at least
  // one containment link. It is reported at the node of the cycle that comes first in depth-first
  // pre-order. A cycle of nesting alone stays RESP_NODE_CYCLE.
  it("passes the linked box response: its containers form no cycle", () => {
    expect(rules(checkLinked({}))).not.toContain("RESP_CONTAINMENT_CYCLE");
  });

  it("fails a two-node link cycle once, at its first node in pre-order: spe-1 and svc-1 name each other", () => {
    const result = checkLinked({ [`${LINKED.spe}/relationships`]: [link("supportedBy", "svc-1")] });
    expect(rulesAndPaths(result)).toEqual([["RESP_CONTAINMENT_CYCLE", LINKED.spe]]);
    expect(result.violations[0].keyword).toBeUndefined();
    expect(result.violations[0].message.length).toBeGreaterThan(0);
  });

  it("fails the containment-cycle fixture there and nowhere else", () => {
    // box-1 and svc-1 name each other as containers; svc-1's port sits in box-1, so a second loop
    // runs box-1, svc-1, the port. Both pass through box-1, which comes first: one violation there.
    const request = validFixture("resolve-request-box-migration.json");
    const response = invalidFixture("resolve-response-box-migration-containment-cycle.json");
    expect(rulesAndPaths(checkPair(schemas, request, response, bindingFor(request)))).toEqual([
      ["RESP_CONTAINMENT_CYCLE", "/knowledge/resources/0"],
    ]);
  });

  it("fails a cycle that mixes nesting and a link: box-1 named as carried on its own port", () => {
    const result = checkLinked({ [`${LINKED.box1}/relationships`]: [link("carriedOn", "box-1/ethernet-port-2")] });
    expect(rulesAndPaths(result)).toEqual([["RESP_CONTAINMENT_CYCLE", LINKED.box1]]);
  });

  it("fails a cycle through a nested node's link, at the nested node when it comes first", () => {
    // The port names svc-5 as its container, and svc-5 is carriedOn the port.
    const result = checkLinked({ [`${LINKED.port}/relationships`]: [link("supportedBy", "svc-5")] });
    expect(rulesAndPaths(result)).toEqual([["RESP_CONTAINMENT_CYCLE", LINKED.port]]);
  });

  it.each([
    ["a top-level node", LINKED.svc3, "svc-3"],
    ["a nested node", LINKED.box2Port2, "box-2/internet-port-2"],
  ])("fails a self-link on %s: a node named as its own container", (_label, pointer, id) => {
    const existing = linksAt(pointer);
    const result = checkLinked({ [`${pointer}/relationships`]: [...existing, link("supportedBy", id)] });
    expect(rulesAndPaths(result)).toEqual([["RESP_CONTAINMENT_CYCLE", pointer]]);
  });

  it("fails two separate cycles once each, at each one's first node, in path order", () => {
    const svc3Links = linksAt(LINKED.svc3);
    const result = checkLinked({
      [`${LINKED.svc3}/relationships`]: [...svc3Links, link("supportedBy", "svc-3")],
      [`${LINKED.spe}/relationships`]: [link("supportedBy", "svc-1")],
    });
    expect(rulesAndPaths(result)).toEqual([
      ["RESP_CONTAINMENT_CYCLE", LINKED.spe],
      ["RESP_CONTAINMENT_CYCLE", LINKED.svc3],
    ]);
  });

  // Tester's reading of "once per cycle", to confirm: cycles that share a node are one group of
  // mutual containers and are reported once, at the group's first node, because listing every
  // distinct cycle can grow exponentially with the number of links.
  it("reports cycles that share a node once, at their first node: box-1 and spe-1 both contained by svc-1", () => {
    const result = checkLinked({
      [`${LINKED.box1}/relationships`]: [link("supportedBy", "svc-1")],
      [`${LINKED.spe}/relationships`]: [link("supportedBy", "svc-1")],
    });
    expect(rulesAndPaths(result)).toEqual([["RESP_CONTAINMENT_CYCLE", LINKED.box1]]);
  });

  it("leaves a cycle of nesting alone to RESP_NODE_CYCLE, though containment links point into it", () => {
    // box-1 nested in its own port: svc-1 and svc-5 link to both, but no link closes the loop.
    const inner = `${LINKED.port}/contains/0`;
    const result = checkLinked({ [`${LINKED.port}/contains`]: [{ resourceId: "box-1", resourceType: "device" }] });
    expect(rulesAndPaths(result)).toEqual([["RESP_NODE_CYCLE", inner]]);
  });

  it("leaves the nested node-cycle fixture to RESP_NODE_CYCLE alone", () => {
    const request = validFixture("resolve-request-box-migration.json");
    const response = invalidFixture("resolve-response-box-migration-node-cycle.json");
    expect(rulesAndPaths(checkPair(schemas, request, response, bindingFor(request)))).toEqual([
      ["RESP_NODE_CYCLE", "/knowledge/resources/0/contains/0/contains/2"],
    ]);
  });

  it("closes no cycle with a type that is not containment, or with no profile", () => {
    expect(checkLinked({ [`${LINKED.spe}/relationships`]: [link("monitors", "svc-1")] })).toEqual(OK);
    const { request, response } = boxMigrationResolvePair();
    const changed = withValue(without(response, "/knowledge/profile"), `${LINKED.spe}/relationships`, [
      link("supportedBy", "svc-1"),
    ]);
    expect(rules(checkPair(schemas, request, changed, bindingFor(request)))).not.toContain("RESP_CONTAINMENT_CYCLE");
  });

  it("runs on a response whose knowledge holds two top-level nodes and a profile with one containment type", () => {
    const result = checkHospital({
      "/knowledge": {
        profile: { relationshipTypes: { supportedBy: { meaning: "containment" } } },
        resources: [
          {
            resourceId: "SYD-SEC-01",
            resourceType: "access-resource",
            relationships: [link("supportedBy", "SYD-SEC-02")],
          },
          {
            resourceId: "SYD-SEC-02",
            resourceType: "access-resource",
            relationships: [link("supportedBy", "SYD-SEC-01")],
          },
        ],
      },
    });
    expect(rulesAndPaths(result)).toEqual([["RESP_CONTAINMENT_CYCLE", "/knowledge/resources/0"]]);
  });

  it("needs no request: checkUnpairedResponse reports it", () => {
    const response = invalidFixture("resolve-response-box-migration-containment-cycle.json");
    expect(rulesAndPaths(checkUnpairedResponse(schemas, response))).toEqual([
      ["RESP_CONTAINMENT_CYCLE", "/knowledge/resources/0"],
    ]);
  });

  it("still runs when RESP_SCHEMA fails, beside it", () => {
    const request = validFixture("resolve-request-box-migration.json");
    const broken = without(invalidFixture("resolve-response-box-migration-containment-cycle.json"), "/kpVersion");
    const result = checkPair(schemas, request, broken, bindingFor(request));
    expect(result.violations).toContainEqual(expect.objectContaining({ rule: "RESP_SCHEMA", path: "/kpVersion" }));
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_CONTAINMENT_CYCLE", path: "/knowledge/resources/0" }),
    );
  });
});

// Issue #934. Resource ids compare case-insensitively, folding ASCII letters only (contract section
// 4, Rules, and section 8, Tree; II-AC-058). A resource id is the resourceId of a node or of a
// relationship item, whatever the relationship type; every other value compares exactly. The fold
// maps A to Z onto a to z and leaves every other character as it is, so the letters below, which
// Unicode case mappings fold, stay different. Backing: the design of
// test-intelligence-adapter-harness-case-ids-size-cap, Rules and Tests (T6 to T17); a guard passes
// before and after the fold and fails a plausible wrong one.
const E_ACUTE = String.fromCodePoint(0x00e9);
const CAPITAL_E_ACUTE = String.fromCodePoint(0x00c9);
/** U+212A, which lowercases to k. */
const KELVIN_SIGN = String.fromCodePoint(0x212a);
/** U+017F, which uppercases to S. */
const LONG_S = String.fromCodePoint(0x017f);
/** U+0131, which uppercases to I. */
const DOTLESS_I = String.fromCodePoint(0x0131);

describe("checkPair: RESP_NODE_CYCLE folds ASCII case in resource ids (contract §4 Rules, §8 Tree; II-AC-058)", () => {
  // T6 (RED).
  it.each([
    [
      "the port's own id, spelled BOX-1/ETHERNET-PORT-2, directly inside the port",
      `${BOX.port}/contains/2`,
      { resourceId: "BOX-1/ETHERNET-PORT-2", resourceType: "port" },
      `${BOX.port}/contains/2`,
    ],
    [
      "box-1's id, spelled BOX-1, inside svc-1, three levels down",
      `${BOX.svc1}/contains`,
      [{ resourceId: "BOX-1", resourceType: "device" }],
      `${BOX.svc1}/contains/0`,
    ],
    // The ancestor, not the node, is in capitals, so the ancestors' ids are folded too.
    [
      "svc-1/vlan-1 inside its parent, spelled SVC-1/VLAN-1",
      `${BOX.svc1}/contains`,
      [
        {
          resourceId: "SVC-1/VLAN-1",
          resourceType: "vlan",
          contains: [{ resourceId: "svc-1/vlan-1", resourceType: "vlan" }],
        },
      ],
      `${BOX.svc1}/contains/0/contains/0`,
    ],
  ])("fails %s once, at that node, and not also as a conflict", (_label, pointer, value, at) => {
    expect(rulesAndPaths(checkBox({ [pointer]: value }))).toEqual([["RESP_NODE_CYCLE", at]]);
  });

  // T7 (guard).
  it.each([
    [`svc-${CAPITAL_E_ACUTE}`, `svc-${E_ACUTE}`],
    [`svc-${E_ACUTE}`, `svc-${CAPITAL_E_ACUTE}`],
  ])("does not fold a non-ASCII letter: a node %s inside its ancestor %s is not a cycle", (inner, ancestor) => {
    const result = checkBox({
      [`${BOX.svc1}/resourceId`]: ancestor,
      [`${BOX.svc1}/contains`]: [{ resourceId: inner, resourceType: "vlan" }],
    });
    expect(result).toEqual(OK);
  });
});

describe("checkPair: RESP_NODE_CONFLICT folds ASCII case in resource ids (contract §4 Rules, §8 Tree; II-AC-058)", () => {
  const SPELLINGS = [
    ["svc-3", "SVC-3"],
    ["SVC-3", "svc-3"],
    ["Svc-3", "sVC-3"],
  ];

  function vlan(id: string, extra: Readonly<Record<string, unknown>> = {}): JsonObject {
    return { resourceId: id, resourceType: "vlan", ...extra };
  }

  // T8 (guard).
  it.each(SPELLINGS)("passes copies %s and %s that differ only in the ASCII case of their own ids", (first, second) => {
    const result = checkBox({ [`${BOX.svc3First}/resourceId`]: first, [`${BOX.svc3Second}/resourceId`]: second });
    expect(result).toEqual(OK);
  });

  // T9 (RED).
  it.each(SPELLINGS)(
    "fails copies %s and %s, whose own ids differ only in ASCII case, once, at the later copy, when another field differs",
    (first, second) => {
      const result = checkBox({
        [`${BOX.svc3First}/resourceId`]: first,
        [`${BOX.svc3Second}/resourceId`]: second,
        [`${BOX.svc3Second}/resourceClass`]: "best-effort",
      });
      expect(rulesAndPaths(result)).toEqual([["RESP_NODE_CONFLICT", BOX.svc3Second]]);
    },
  );

  // T10 (RED). Both copies are spelled svc-3; only a resource id inside them differs in case.
  it.each([
    ["a nested node's id", "/contains", [vlan("svc-3/vlan-210")], [vlan("SVC-3/VLAN-210")]],
    [
      "the id of a node two levels down",
      "/contains",
      [vlan("svc-3/vlan-210", { contains: [{ resourceId: "svc-3/vlan-210/queue-1", resourceType: "queue" }] })],
      [vlan("svc-3/vlan-210", { contains: [{ resourceId: "Svc-3/Vlan-210/Queue-1", resourceType: "queue" }] })],
    ],
    ["a containment link's id", "/relationships", [link("supportedBy", "box-2")], [link("supportedBy", "BOX-2")]],
    [
      "the id of a link whose type is not containment",
      "/relationships",
      [link("monitors", "mon-1")],
      [link("monitors", "MON-1")],
    ],
    [
      "the id of a nested node's link",
      "/contains",
      [vlan("svc-3/vlan-210", { relationships: [link("supportedBy", "box-2")] })],
      [vlan("svc-3/vlan-210", { relationships: [link("supportedBy", "Box-2")] })],
    ],
  ])("passes copies of one spelling that differ only in the ASCII case of %s", (_label, member, first, second) => {
    const result = checkBox({ [`${BOX.svc3First}${member}`]: first, [`${BOX.svc3Second}${member}`]: second });
    expect(result).toEqual(OK);
  });

  // T11 (guard).
  it.each([
    ["its resourceType", "/resourceType", "service", "SERVICE"],
    ["its resourceClass", "/resourceClass", "standard", "STANDARD"],
    ["an attribute", "/attributes", { tagging: "dot1q" }, { tagging: "DOT1Q" }],
    ["a relationship type", "/relationships", [link("supportedBy", "box-2")], [link("SupportedBy", "box-2")]],
    ["a resourceId inside an unknown member", "/placement", { resourceId: "box-2" }, { resourceId: "BOX-2" }],
  ])(
    "fails copies that differ only in the ASCII case of %s, which is not a resource id, once, at the later copy",
    (_label, member, first, second) => {
      const result = checkBox({ [`${BOX.svc3First}${member}`]: first, [`${BOX.svc3Second}${member}`]: second });
      expect(rulesAndPaths(result)).toEqual([["RESP_NODE_CONFLICT", BOX.svc3Second]]);
    },
  );

  // T12 (guard). The second id also differs in ASCII case, which alone would make the ids one.
  it.each([
    ["é and É", `svc-${E_ACUTE}`, `SVC-${CAPITAL_E_ACUTE}`],
    ["k and the Kelvin sign", "svc-k", `SVC-${KELVIN_SIGN}`],
    ["s and ſ", "svc-3", `${LONG_S}VC-3`],
    ["i and ı", "svc-i", `SVC-${DOTLESS_I}`],
  ])(
    "treats ids that differ in %s as different resources: no conflict, though another field differs",
    (_label, first, second) => {
      const result = checkBox({
        [`${BOX.svc3First}/resourceId`]: first,
        [`${BOX.svc3Second}/resourceId`]: second,
        [`${BOX.svc3Second}/resourceClass`]: "best-effort",
      });
      expect(result).toEqual(OK);
    },
  );
});

describe("checkPair: RESP_CONTAINMENT_UNRESOLVED folds ASCII case in resource ids (contract §4 Rules, §8 Tree; II-AC-058)", () => {
  // T13 (RED).
  it.each([
    ["box-1, a top-level node, named BOX-1", `${LINKED.svc1}/relationships/0/resourceId`, "BOX-1"],
    ["spe-1, a top-level node, named Spe-1", `${LINKED.svc1}/relationships/1/resourceId`, "Spe-1"],
    [
      "box-1/ethernet-port-2, a nested node, named BOX-1/ETHERNET-PORT-2",
      `${LINKED.svc1}/relationships/2/resourceId`,
      "BOX-1/ETHERNET-PORT-2",
    ],
  ])("resolves svc-1's containment link to %s", (_label, pointer, id) => {
    expect(checkLinked({ [pointer]: id })).toEqual(OK);
  });

  it("resolves all three of svc-1's containment links named in another ASCII case at once", () => {
    const result = checkLinked({
      [`${LINKED.svc1}/relationships/0/resourceId`]: "BOX-1",
      [`${LINKED.svc1}/relationships/1/resourceId`]: "Spe-1",
      [`${LINKED.svc1}/relationships/2/resourceId`]: "BOX-1/ETHERNET-PORT-2",
    });
    expect(result).toEqual(OK);
  });

  // T14 (guard).
  it("keeps a case variant of a missing node unresolved: BOX-1/ETHERNET-PORT-9, once, at the link", () => {
    const pointer = `${LINKED.svc1}/relationships/2`;
    const result = checkLinked({ [`${pointer}/resourceId`]: "BOX-1/ETHERNET-PORT-9" });
    expect(rulesAndPaths(result)).toEqual([["RESP_CONTAINMENT_UNRESOLVED", pointer]]);
  });

  // T15 (guard). spe-1 is renamed; svc-1's link to it differs from the new id in one letter only.
  it.each([
    ["É for é", `sp${E_ACUTE}-1`, `sp${CAPITAL_E_ACUTE}-1`],
    ["the Kelvin sign for k", "spe-k-1", `spe-${KELVIN_SIGN}-1`],
    ["ſ for s", "spe-1", `${LONG_S}pe-1`],
    ["ı for i", "spe-i-1", `spe-${DOTLESS_I}-1`],
  ])(
    "does not fold a non-ASCII letter: a link that differs from its node only by %s is unresolved, once",
    (_label, node, named) => {
      const pointer = `${LINKED.svc1}/relationships/1`;
      const result = checkLinked({ [`${LINKED.spe}/resourceId`]: node, [`${pointer}/resourceId`]: named });
      expect(rulesAndPaths(result)).toEqual([["RESP_CONTAINMENT_UNRESOLVED", pointer]]);
    },
  );
});

describe("checkPair: RESP_CONTAINMENT_CYCLE folds ASCII case in resource ids (contract §4 Rules, §8 Tree; II-AC-058)", () => {
  // T16 (RED).
  it.each([
    [
      "links only: spe-1 is supportedBy SVC-1, and svc-1 is supportedBy spe-1",
      LINKED.spe,
      () => ({ [`${LINKED.spe}/relationships`]: [link("supportedBy", "SVC-1")] }),
    ],
    [
      "a self-link: svc-3 is supportedBy SVC-3",
      LINKED.svc3,
      () => ({ [`${LINKED.svc3}/relationships`]: [...linksAt(LINKED.svc3), link("supportedBy", "SVC-3")] }),
    ],
    [
      "nesting and a link: box-1 is carriedOn BOX-1/ETHERNET-PORT-2, its own port",
      LINKED.box1,
      () => ({ [`${LINKED.box1}/relationships`]: [link("carriedOn", "BOX-1/ETHERNET-PORT-2")] }),
    ],
    // The nested node, not the link, is in capitals, so the nesting edges are folded too.
    [
      "nesting and a link: box-1 is carriedOn box-1/ethernet-port-2, its own port, spelled BOX-1/ETHERNET-PORT-2",
      LINKED.box1,
      () => ({
        [`${LINKED.port}/resourceId`]: "BOX-1/ETHERNET-PORT-2",
        [`${LINKED.box1}/relationships`]: [link("carriedOn", "box-1/ethernet-port-2")],
      }),
    ],
  ])(
    "fails a cycle that closes only by ASCII case once, at its first node, with no unresolved link: %s",
    (_label, first, changes) => {
      expect(rulesAndPaths(checkLinked(changes()))).toEqual([["RESP_CONTAINMENT_CYCLE", first]]);
    },
  );

  // T17 (guard). svc-1 already names spe-1; spe-1's link back to svc-1 differs from svc-1's id in
  // a non-ASCII letter as well as in ASCII case, so it names no node.
  it.each([
    ["é named É", `svc-${E_ACUTE}`, `SVC-${CAPITAL_E_ACUTE}`],
    ["s named ſ", "svc-1", `${LONG_S}VC-1`],
  ])(
    "does not close a loop whose closing link differs from its node in a non-ASCII letter (%s): the link is unresolved and no cycle is reported",
    (_label, svc1, named) => {
      const result = checkLinked({
        [`${LINKED.svc1}/resourceId`]: svc1,
        [`${LINKED.spe}/relationships`]: [link("supportedBy", named)],
      });
      expect(rulesAndPaths(result)).toEqual([["RESP_CONTAINMENT_UNRESOLVED", `${LINKED.spe}/relationships/0`]]);
    },
  );
});

describe("checkPair: the tree-rule fixtures keep the nested form and their rows (design: Harness impact 4)", () => {
  const expected = new Map(Object.entries(loadExpectedFailures()));
  const validRequests = listFixtures(repoExamplesDir, "valid").filter((name) => parseName(name)?.kind === "request");

  function checkFixture(set: "valid" | "invalid", name: string): ReturnType<typeof checkPair> {
    const request = validFixture(pairedRequestName(name, validRequests) ?? "");
    const response = set === "valid" ? validFixture(name) : invalidFixture(name);
    return checkPair(schemas, request, response, bindingFor(request));
  }

  // The case-variant fixtures are issue #934's (T21): resource ids that differ only in ASCII letter
  // case are one id; ids that differ in a non-ASCII letter are not (II-AC-058).
  it.each([
    "resolve-response-box-migration-reordered-repeat.json",
    "resolve-response-box-migration-duplicate-child.json",
    "resolve-response-box-migration-depth-64.json",
    "resolve-response-box-migration-case-variant-ids.json",
  ])("passes the valid fixture %s", (name) => {
    expect(checkFixture("valid", name)).toEqual(OK);
  });

  it.each([
    "resolve-response-box-migration-limit-3-over-maximum.json",
    "resolve-response-box-migration-node-conflict.json",
    "resolve-response-box-migration-node-cycle.json",
    "resolve-response-box-migration-array-order-conflict.json",
    "resolve-response-box-migration-sla-unknown-target.json",
    "resolve-response-box-migration-class-sla-unknown-target.json",
    "resolve-response-box-migration-forbidden-target.json",
    "resolve-response-box-migration-case-variant-ancestor.json",
    "resolve-response-box-migration-case-variant-node-conflict.json",
    "resolve-response-box-migration-case-variant-containment-unresolved.json",
    "resolve-response-box-migration-case-variant-non-ascii.json",
    "resolve-response-box-migration-case-variant-containment-cycle.json",
  ])("fails the invalid fixture %s with its row's rule and path alone", (name) => {
    const row = expected.get(name);
    expect(row, name).toBeDefined();
    expect(rulesAndPaths(checkFixture("invalid", name))).toEqual([[row?.rule, row?.path]]);
  });
});

describe("containment links: long chains walked iteratively (design: Rule details for the harness)", () => {
  // 50,000 top-level nodes, each supportedBy the next: far more than a recursive walk's stack holds,
  // at a nesting depth of six levels only.
  const LENGTH = 50_000;

  /** The linked box response with its resources replaced by a chain of `LENGTH` linked nodes. */
  function chainResponse(lastTarget: string | undefined): JsonObject {
    const resources = Array.from({ length: LENGTH }, (_unused, index) => {
      const next = index + 1 < LENGTH ? `chain-${String(index + 1)}` : lastTarget;
      return {
        resourceId: `chain-${String(index)}`,
        resourceType: "device",
        ...(next === undefined ? {} : { relationships: [link("supportedBy", next)] }),
      };
    });
    return withValue(boxMigrationResolvePair().response, "/knowledge/resources", resources);
  }

  function findings(response: JsonObject): [string, string][] {
    let result: ReturnType<typeof checkUnpairedResponse> | undefined;
    expect(() => {
      result = checkUnpairedResponse(schemas, response);
    }).not.toThrow();
    return containmentFindings(result ?? { violations: [] });
  }

  it("passes an open chain", () => {
    expect(findings(chainResponse(undefined))).toEqual([]);
  });

  it("fails a chain closed into a ring once, at its first node", () => {
    expect(findings(chainResponse("chain-0"))).toEqual([["RESP_CONTAINMENT_CYCLE", "/knowledge/resources/0"]]);
  });

  it("fails a chain whose last link names a missing node, at that link", () => {
    expect(findings(chainResponse("chain-missing"))).toEqual([
      ["RESP_CONTAINMENT_UNRESOLVED", `/knowledge/resources/${String(LENGTH - 1)}/relationships/0`],
    ]);
  });
});

describe("checkPair: containment links read defensively (design: Rule details for the harness)", () => {
  /** Runs checkLinked, failing the test if it throws. */
  function safely(changes: Readonly<Record<string, unknown>>): ReturnType<typeof checkPair> {
    let result: ReturnType<typeof checkPair> | undefined;
    expect(() => {
      result = checkLinked(changes);
    }).not.toThrow();
    return result ?? { ok: false, violations: [] };
  }

  it.each([
    ["relationships that is an object", { type: "supportedBy", resourceId: "box-9" }],
    ["relationships that is text", "box-9"],
    ["relationships that is null", null],
    ["relationship items that are not objects", [null, 3, "box-9", ["supportedBy", "box-9"]]],
  ])("reports RESP_SCHEMA for %s, and no containment rule, without throwing", (_label, value) => {
    const found = rules(safely({ [`${LINKED.svc1}/relationships`]: value }));
    expect(found).toContain("RESP_SCHEMA");
    expect(found).not.toContain("RESP_CONTAINMENT_UNRESOLVED");
    expect(found).not.toContain("RESP_CONTAINMENT_CYCLE");
  });

  it.each([
    ["a link with no resourceId", { type: "supportedBy" }],
    ["a link whose resourceId is not text", { type: "supportedBy", resourceId: 42 }],
    ["a link with no type", { resourceId: "box-9" }],
    ["a link whose type is not text", { type: ["supportedBy"], resourceId: "box-9" }],
  ])("reports RESP_SCHEMA for %s, without throwing", (_label, value) => {
    expect(rules(safely({ [`${LINKED.svc1}/relationships/2`]: value }))).toContain("RESP_SCHEMA");
  });

  it.each([
    ["a relationshipTypes that is text", "/knowledge/profile/relationshipTypes", "containment"],
    ["a relationshipTypes that is an array", "/knowledge/profile/relationshipTypes", ["carriedOn"]],
    ["a relationshipTypes entry that is text", "/knowledge/profile/relationshipTypes/carriedOn", "containment"],
    ["a meaning that is not text", "/knowledge/profile/relationshipTypes/carriedOn/meaning", ["containment"]],
    ["a profile that is an array", "/knowledge/profile", []],
  ])(
    "reports RESP_SCHEMA for %s and treats carriedOn as no containment type, without throwing",
    (_label, pointer, value) => {
      const found = rules(
        safely({ [pointer]: value, [`${LINKED.svc1}/relationships/2/resourceId`]: "box-1/ethernet-port-9" }),
      );
      expect(found).toContain("RESP_SCHEMA");
      expect(found).not.toContain("RESP_CONTAINMENT_UNRESOLVED");
    },
  );
});

describe("checkPair: the tree rules read a malformed tree defensively (design: Harness rules)", () => {
  it.each([
    ["knowledge.resources that is not an array", "/knowledge/resources", { resourceId: "box-1" }],
    ["a knowledge that is an array", "/knowledge", []],
    ["a contains that is not an array", `${BOX.port}/contains`, { resourceId: "svc-1", resourceType: "service" }],
    ["contains items that are not objects", `${BOX.port}/contains`, [null, 3, "svc-1", ["svc-5"]]],
    ["a node that is null", BOX.svc5, null],
    ["a resourceId that is not text", `${BOX.svc3Second}/resourceId`, 42],
  ])("reports RESP_SCHEMA for %s, without throwing", (_label, pointer, value) => {
    let result: ReturnType<typeof checkPair> | undefined;
    expect(() => {
      result = checkBox({ [pointer]: value });
    }).not.toThrow();
    expect(rules(result ?? { violations: [] })).toContain("RESP_SCHEMA");
  });
});

describe("checkPair result (design: pure checkers, stable order)", () => {
  it("orders violations by rule id, then by path", () => {
    const { request, response } = boxMigrationResolvePair();
    const limited = withValue(request, "/limits/maxCandidates", 3);
    const changed = withValues(response, {
      "/specKey": "other-spec",
      "/requestId": "req-kp-999",
      "/issues": [{ code: "stale", severity: "warning" }],
      "/knowledge/profile/targetReferences/observer/target": "rogue-target",
    });
    expect(rulesAndPaths(checkPair(schemas, limited, changed, bindingFor(limited)))).toEqual([
      ["RESP_ECHO_MISMATCH", "/requestId"],
      ["RESP_ECHO_MISMATCH", "/specKey"],
      ["RESP_CANDIDATE_MAXIMUM", "/knowledge/resources"],
      ["RESP_STATUS_SEVERITY", "/status"],
      ["RESP_TARGET_NOT_ALLOWED", "/knowledge/profile/targetReferences/observer/target"],
    ]);
  });

  it("does not mutate its inputs, a tree with a conflict, a cycle and an unknown sla key included", () => {
    const { request, response } = nestedBoxMigrationResolvePair();
    const limited = withValue(request, "/limits/maxCandidates", 3);
    const changed = withValues(response, {
      "/requestId": "req-kp-999",
      [`${BOX.svc3Second}/resourceClass`]: "best-effort",
      [`${BOX.svc1}/contains`]: [{ resourceId: "box-1", resourceType: "device" }],
      [`${BOX.port}/sla/maxPortFlapsPerDay`]: 3,
    });
    const frozen = deepFreeze({ request: limited, response: changed, binding: bindingFor(limited) });
    let result: ReturnType<typeof checkPair> | undefined;
    expect(() => {
      result = checkPair(schemas, frozen.request, frozen.response, frozen.binding);
    }).not.toThrow();
    expect(frozen.request).toEqual(withValue(request, "/limits/maxCandidates", 3));
    expect(frozen.response).toEqual(changed);
    expect(rules(result ?? { violations: [] })).toEqual(
      expect.arrayContaining(["RESP_NODE_CONFLICT", "RESP_NODE_CYCLE", "RESP_SLA_UNKNOWN_TARGET"]),
    );
  });

  it("never puts the body in a violation message", () => {
    const marker = "MARKER-BODY-VALUE-4417";
    const { request, response } = hospitalResolvePair();
    const changed = withValues(response, {
      "/entities/0/displayName": marker,
      "/requestId": "req-kp-999",
      "/status": "pending",
      "/completeness": "partial",
      [`${LOCATION_SERVICE}/targetReferences/observer/target`]: "rogue-target",
    });
    const result = checkPair(schemas, request, changed, adapterBinding());
    expect(result.violations.length).toBeGreaterThanOrEqual(3);
    for (const violation of result.violations) {
      expect(violation.message.length).toBeGreaterThan(0);
      expect(violation.message).not.toContain(marker);
    }
  });

  it("orders the containment rules after RESP_NODE_CYCLE, unresolved before cycle, and before RESP_NODE_MISPLACED", () => {
    // The cycle's path sorts before the unresolved link's, so only the rule order puts the link first.
    const result = checkLinked({
      [`${LINKED.port}/contains`]: [{ resourceId: "box-1", resourceType: "device" }],
      [`${LINKED.svc1}/relationships/2/resourceId`]: "box-1/ethernet-port-9",
      [`${LINKED.spe}/relationships`]: [link("supportedBy", "svc-1")],
      "/knowledge/extension": { resourceId: "stray-1", resourceType: "device" },
    });
    expect(rulesAndPaths(result)).toEqual([
      ["RESP_NODE_CYCLE", `${LINKED.port}/contains/0`],
      ["RESP_CONTAINMENT_UNRESOLVED", `${LINKED.svc1}/relationships/2`],
      ["RESP_CONTAINMENT_CYCLE", LINKED.spe],
      ["RESP_NODE_MISPLACED", "/knowledge/extension"],
    ]);
  });

  it("does not mutate its inputs, a containment cycle and an unresolved link included", () => {
    const { request, response } = boxMigrationResolvePair();
    const changed = withValues(response, {
      [`${LINKED.svc5}/relationships/1/resourceId`]: "box-1/ethernet-port-9",
      [`${LINKED.spe}/relationships`]: [link("supportedBy", "svc-1")],
    });
    const frozen = deepFreeze({ request, response: changed, binding: bindingFor(request) });
    let result: ReturnType<typeof checkPair> | undefined;
    expect(() => {
      result = checkPair(schemas, frozen.request, frozen.response, frozen.binding);
    }).not.toThrow();
    expect(frozen.response).toEqual(changed);
    expect(rulesAndPaths(result ?? { violations: [] })).toEqual([
      ["RESP_CONTAINMENT_UNRESOLVED", `${LINKED.svc5}/relationships/1`],
      ["RESP_CONTAINMENT_CYCLE", LINKED.spe],
    ]);
  });

  it("never puts a resourceId or a relationship type from the body in a containment rule's message", () => {
    const id = "MARKER-BODY-VALUE-6629";
    const type = "MARKER-BODY-TYPE-6630";
    const result = checkLinked({
      [`/knowledge/profile/relationshipTypes/${type}`]: { meaning: "containment" },
      [`${LINKED.svc1}/relationships/2`]: link(type, id),
      [`${LINKED.spe}/relationships`]: [link(type, "svc-1")],
    });
    expect(rules(result)).toEqual(["RESP_CONTAINMENT_UNRESOLVED", "RESP_CONTAINMENT_CYCLE"]);
    for (const violation of result.violations) {
      expect(violation.message.length).toBeGreaterThan(0);
      expect(violation.message).not.toContain(id);
      expect(violation.message).not.toContain(type);
    }
  });

  it("never puts a resourceId or an sla key from the body in a tree rule's message", () => {
    const marker = "MARKER-BODY-VALUE-5518";
    const result = checkBox({
      [`${BOX.svc5}/resourceId`]: marker,
      [`${BOX.svc3First}/resourceId`]: marker,
      [`${BOX.svc1}/contains`]: [{ resourceId: "box-1", resourceType: "device" }],
      [`${BOX.port}/sla/${marker}`]: 3,
    });
    expect(rules(result)).toEqual(
      expect.arrayContaining(["RESP_NODE_CONFLICT", "RESP_NODE_CYCLE", "RESP_SLA_UNKNOWN_TARGET"]),
    );
    for (const violation of result.violations) {
      expect(violation.message.length).toBeGreaterThan(0);
      expect(violation.message).not.toContain(marker);
    }
  });
});

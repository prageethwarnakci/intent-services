// REQ_DEPTH_LIMIT and RESP_DEPTH_LIMIT: checkRequest, checkResponseSchema, checkPair and
// checkUnpairedResponse measure nesting depth first, without recursion, with the file reader's limit
// of 64 levels of objects and arrays, the root counting as 1. Over the limit, each returns exactly
// one violation at "" and runs no other check, so nothing recursive sees the body. Backing: design,
// Harness rules and Unit-test-only cases; contract section 8 (Size, depth and time); II-AC-051.
// Deep bodies are built in loops and never handed to expect(), so a failing test cannot itself
// overflow the stack.
import { beforeAll, describe, expect, it } from "vitest";
import { checkResponseSchema } from "../../src/index.ts";
import { checkPair, checkUnpairedResponse } from "../../src/pair.ts";
import { checkRequest } from "../../src/request.ts";
import { loadSchemaSet } from "../../src/schemas.ts";
import type { CheckResult, IntelligenceAdapterBinding, SchemaSet } from "../../src/types.ts";
import { bindingFor } from "../cases/bindings.ts";
import { withValue, without } from "../cases/json.ts";
import { type JsonObject, invalidFixture, repoSchemasDir, validFixture } from "../cases/repo.ts";

const LIMIT = 64;
const OK = { ok: true, violations: [] };

let schemas: SchemaSet;
beforeAll(async () => {
  schemas = await loadSchemaSet(repoSchemasDir);
});

/** The test's own depth oracle, iterative: objects and arrays count, the root as 1. */
function depthOf(value: unknown): number {
  let deepest = 0;
  const pending: { node: unknown; depth: number }[] = [{ node: value, depth: 1 }];
  for (let next = pending.pop(); next !== undefined; next = pending.pop()) {
    if (next.node === null || typeof next.node !== "object") continue;
    deepest = Math.max(deepest, next.depth);
    for (const child of Object.values(next.node)) pending.push({ node: child, depth: next.depth + 1 });
  }
  return deepest;
}

/** An object chain `levels` levels deep: 1 is `{}`. */
function chain(levels: number): JsonObject {
  let value: JsonObject = {};
  for (let level = 1; level < levels; level += 1) value = { n: value };
  return value;
}

/** `body` with an additive member that makes the whole body exactly `levels` deep. */
function deepBody(body: JsonObject, levels: number): JsonObject {
  const deep = { ...body, deep: chain(levels - 1) };
  return deep;
}

/** A 2,000-node contains chain, the first node at the top, built without recursion. */
function containsChain(nodes: number): JsonObject {
  let node: JsonObject = { resourceId: `chain-${String(nodes - 1)}`, resourceType: "device" };
  for (let index = nodes - 2; index >= 0; index -= 1) {
    node = { resourceId: `chain-${String(index)}`, resourceType: "device", contains: [node] };
  }
  return node;
}

/** The box-migration response with its resources replaced by a 2,000-node contains chain. */
function chainResponse(): JsonObject {
  const response = validFixture("resolve-response-box-migration.json");
  const knowledge = response.knowledge as JsonObject;
  return { ...response, knowledge: { ...knowledge, resources: [containsChain(2_000)] } };
}

/** The box-migration request carrying a 2,000-node contains chain as an additive member. */
function chainRequest(): JsonObject {
  return { ...validFixture("resolve-request-box-migration.json"), chain: containsChain(2_000) };
}

/** Runs `check`, failing the test with a short message if it throws; never prints the body. */
function run(check: () => CheckResult): CheckResult {
  let result: CheckResult | undefined;
  let thrown: unknown;
  try {
    result = check();
  } catch (error) {
    thrown = error;
  }
  expect(thrown instanceof Error ? `${thrown.name}: ${thrown.message}` : thrown, "the check threw").toBeUndefined();
  return result ?? { ok: false, violations: [] };
}

/** The single depth violation, with nothing else: rule, path "", no keyword, a message. */
function expectOnlyDepthViolation(result: CheckResult, rule: "REQ_DEPTH_LIMIT" | "RESP_DEPTH_LIMIT"): void {
  expect(result.ok).toBe(false);
  expect(result.violations.map((violation) => [violation.rule, violation.path])).toEqual([[rule, ""]]);
  expect(result.violations[0].keyword).toBeUndefined();
  expect(result.violations[0].message.length).toBeGreaterThan(0);
}

describe("the test's deep bodies have the depth they claim", () => {
  it("builds request and response bodies of exactly 64 and 65 levels, and a 2,000-node chain far deeper", () => {
    const request = validFixture("resolve-request-hospital.json");
    const response = validFixture("resolve-response-hospital.json");
    expect(depthOf(request)).toBeLessThan(LIMIT);
    expect(depthOf(response)).toBeLessThan(LIMIT);
    for (const levels of [LIMIT, LIMIT + 1]) {
      expect(depthOf(deepBody(request, levels))).toBe(levels);
      expect(depthOf(deepBody(response, levels))).toBe(levels);
    }
    expect(depthOf(chainResponse())).toBeGreaterThan(2_000);
    expect(depthOf(chainRequest())).toBeGreaterThan(2_000);
  });
});

describe("checkRequest: REQ_DEPTH_LIMIT (contract §8 Size, depth and time; II-AC-051)", () => {
  const request = (): JsonObject => validFixture("resolve-request-hospital.json");

  it("passes a request of exactly 64 levels", () => {
    expect(run(() => checkRequest(schemas, deepBody(request(), LIMIT)))).toEqual(OK);
  });

  it("fails a request of 65 levels with the single depth violation at the root", () => {
    expectOnlyDepthViolation(
      run(() => checkRequest(schemas, deepBody(request(), LIMIT + 1))),
      "REQ_DEPTH_LIMIT",
    );
  });

  it("runs no other check over the limit: a 65-level request with no limits reports the depth only", () => {
    expectOnlyDepthViolation(
      run(() => checkRequest(schemas, deepBody(without(request(), "/limits"), LIMIT + 1))),
      "REQ_DEPTH_LIMIT",
    );
  });

  it("fails a request carrying a 2,000-node contains chain with the depth violation and no exception", () => {
    expectOnlyDepthViolation(
      run(() => checkRequest(schemas, chainRequest())),
      "REQ_DEPTH_LIMIT",
    );
  });
});

describe("checkResponseSchema: RESP_DEPTH_LIMIT (contract §8 Size, depth and time; II-AC-051)", () => {
  const response = (): JsonObject => validFixture("resolve-response-hospital.json");

  it("passes a response of exactly 64 levels", () => {
    expect(run(() => checkResponseSchema(schemas, deepBody(response(), LIMIT)))).toEqual(OK);
  });

  it("fails a response of 65 levels with the single depth violation at the root", () => {
    expectOnlyDepthViolation(
      run(() => checkResponseSchema(schemas, deepBody(response(), LIMIT + 1))),
      "RESP_DEPTH_LIMIT",
    );
  });

  it("runs no other check over the limit: a 65-level response with no kpVersion reports the depth only", () => {
    expectOnlyDepthViolation(
      run(() => checkResponseSchema(schemas, deepBody(without(response(), "/kpVersion"), LIMIT + 1))),
      "RESP_DEPTH_LIMIT",
    );
  });

  it("fails a 2,000-node contains chain with the depth violation and no exception", () => {
    expectOnlyDepthViolation(
      run(() => checkResponseSchema(schemas, chainResponse())),
      "RESP_DEPTH_LIMIT",
    );
  });
});

describe("checkPair: REQ_DEPTH_LIMIT and RESP_DEPTH_LIMIT (contract §8 Size, depth and time; II-AC-051)", () => {
  const hospital = (): { request: JsonObject; response: JsonObject; binding: IntelligenceAdapterBinding } => {
    const request = validFixture("resolve-request-hospital.json");
    return { request, response: validFixture("resolve-response-hospital.json"), binding: bindingFor(request) };
  };

  it("passes a request and a response of exactly 64 levels each", () => {
    const { request, response, binding } = hospital();
    expect(run(() => checkPair(schemas, deepBody(request, LIMIT), deepBody(response, LIMIT), binding))).toEqual(OK);
  });

  it("fails a 65-level response with the single RESP_DEPTH_LIMIT violation, and no request or response rule", () => {
    const { request, response, binding } = hospital();
    expectOnlyDepthViolation(
      run(() => checkPair(schemas, request, deepBody(response, LIMIT + 1), binding)),
      "RESP_DEPTH_LIMIT",
    );
  });

  it("runs no other check over the limit: a 65-level response that also breaks its echo reports the depth only", () => {
    const { request, response, binding } = hospital();
    const broken = deepBody({ ...response, requestId: "req-kp-999" }, LIMIT + 1);
    expectOnlyDepthViolation(
      run(() => checkPair(schemas, request, broken, binding)),
      "RESP_DEPTH_LIMIT",
    );
  });

  it("runs no other check over the limit: a 65-level box response with a containment cycle and a bad link reports the depth only", () => {
    const request = validFixture("resolve-request-box-migration.json");
    const looped = invalidFixture("resolve-response-box-migration-containment-cycle.json");
    const broken = withValue(looped, "/knowledge/resources/3/relationships/2/resourceId", "box-1/ethernet-port-9");
    expectOnlyDepthViolation(
      run(() => checkPair(schemas, request, deepBody(broken, LIMIT + 1), bindingFor(request))),
      "RESP_DEPTH_LIMIT",
    );
  });

  it("fails a 65-level request with the single REQ_DEPTH_LIMIT violation", () => {
    const { request, response, binding } = hospital();
    expectOnlyDepthViolation(
      run(() => checkPair(schemas, deepBody(request, LIMIT + 1), response, binding)),
      "REQ_DEPTH_LIMIT",
    );
  });

  // Orchestrator decision (a): with both bodies too deep, checkPair reports both depth violations
  // at the root and nothing else.
  it("fails a 65-level request and a 65-level response with both depth violations and nothing else", () => {
    const { request, response, binding } = hospital();
    const result = run(() => checkPair(schemas, deepBody(request, LIMIT + 1), deepBody(response, LIMIT + 1), binding));
    expect(result.ok).toBe(false);
    expect(result.violations.map((violation) => [violation.rule, violation.path])).toEqual([
      ["REQ_DEPTH_LIMIT", ""],
      ["RESP_DEPTH_LIMIT", ""],
    ]);
  });

  it("fails a response that is a 2,000-node contains chain with the depth violation and no exception", () => {
    const request = validFixture("resolve-request-box-migration.json");
    expectOnlyDepthViolation(
      run(() => checkPair(schemas, request, chainResponse(), bindingFor(request))),
      "RESP_DEPTH_LIMIT",
    );
  });

  it("fails a request carrying a 2,000-node contains chain with the depth violation and no exception", () => {
    const request = chainRequest();
    expectOnlyDepthViolation(
      run(() =>
        checkPair(
          schemas,
          request,
          validFixture("resolve-response-box-migration.json"),
          bindingFor(validFixture("resolve-request-box-migration.json")),
        ),
      ),
      "REQ_DEPTH_LIMIT",
    );
  });
});

describe("checkUnpairedResponse: RESP_DEPTH_LIMIT (contract §8 Size, depth and time; II-AC-051)", () => {
  const response = (): JsonObject => validFixture("resolve-response-hospital.json");

  it("passes a response of exactly 64 levels", () => {
    expect(run(() => checkUnpairedResponse(schemas, deepBody(response(), LIMIT)))).toEqual(OK);
  });

  it("fails a response of 65 levels with the single depth violation at the root", () => {
    expectOnlyDepthViolation(
      run(() => checkUnpairedResponse(schemas, deepBody(response(), LIMIT + 1))),
      "RESP_DEPTH_LIMIT",
    );
  });

  it("runs no other check over the limit: a 65-level response with a misplaced node reports the depth only", () => {
    const misplaced = { ...response(), stray: { resourceId: "stray-1", resourceType: "device" } };
    expectOnlyDepthViolation(
      run(() => checkUnpairedResponse(schemas, deepBody(misplaced, LIMIT + 1))),
      "RESP_DEPTH_LIMIT",
    );
  });

  it("fails a 2,000-node contains chain with the depth violation and no exception", () => {
    expectOnlyDepthViolation(
      run(() => checkUnpairedResponse(schemas, chainResponse())),
      "RESP_DEPTH_LIMIT",
    );
  });

  it("runs no other check over the limit: a 65-level response with a containment cycle reports the depth only", () => {
    const looped = invalidFixture("resolve-response-box-migration-containment-cycle.json");
    expectOnlyDepthViolation(
      run(() => checkUnpairedResponse(schemas, deepBody(looped, LIMIT + 1))),
      "RESP_DEPTH_LIMIT",
    );
  });
});

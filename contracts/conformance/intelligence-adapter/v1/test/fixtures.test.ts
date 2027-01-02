// The v1 fixtures, run through the checkers and through the fixture runner. Every valid fixture
// passes; every invalid fixture fails with the expected failure that expected-failures.json gives
// it; and an unmatched expectation or fixture, or a file name that does not parse, fails the run.
// A response, valid or invalid, that a valid request pairs with is checked with that request too.
// Backing: contract section 12 (Conformance) and section 8 (Schema, Candidates, Tree); II-AC-031,
// II-AC-034, II-AC-043, II-AC-058. Directories: CONFORMANCE_SCHEMAS and CONFORMANCE_EXAMPLES,
// defaulting to the repository's v1 copies.
import { cpSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, beforeAll, describe, expect, it } from "vitest";
import { runCli } from "../src/cli.ts";
import {
  type ExpectedFailure as RunnerExpectation,
  type Fixture,
  fixtureBinding,
  parseFixtureName,
  pairedRequestName as runnerPairedRequestName,
  runFixtures,
} from "../src/fixtures.ts";
import { RULES, checkResponseSchema } from "../src/index.ts";
import { checkPair } from "../src/pair.ts";
import { checkRequest } from "../src/request.ts";
import { loadSchemaSet } from "../src/schemas.ts";
import type { CheckResult, SchemaSet } from "../src/types.ts";
import { bindingFor } from "./cases/bindings.ts";
import { valueAt, withValue, withValues, without } from "./cases/json.ts";
import {
  fixtureRunDirs,
  invalidFixture,
  listFixtures,
  loadExpectedFailures,
  pairedRequestName,
  parseName,
  readJson,
  repoExamplesDir,
  repoSchemasDir,
  validFixture,
} from "./cases/repo.ts";

const { schemasDir, examplesDir } = fixtureRunDirs();
const validFiles = listFixtures(examplesDir, "valid");
const invalidFiles = listFixtures(examplesDir, "invalid");
const validRequests = validFiles.filter((name) => parseName(name)?.kind === "request");
const validResponses = validFiles.filter((name) => parseName(name)?.kind === "response");
const expected = loadExpectedFailures();

/** The harness rules an invalid request fixture may name: neither is a schema keyword. */
const HARNESS_REQUEST_RULES = ["REQ_MAJOR_VERSION", "REQ_CONTEXT_SIZE_LIMIT"];

/** The harness rules an invalid response fixture may name: none is a schema keyword. */
const HARNESS_RESPONSE_RULES = [
  "RESP_SLA_UNKNOWN_TARGET",
  "RESP_NODE_CONFLICT",
  "RESP_NODE_CYCLE",
  "RESP_CONTAINMENT_UNRESOLVED",
  "RESP_CONTAINMENT_CYCLE",
  "RESP_NODE_MISPLACED",
  "RESP_CANDIDATE_MAXIMUM",
  "RESP_TARGET_NOT_ALLOWED",
  "RESP_ECHO_MISMATCH",
  "RESP_MAJOR_VERSION",
];

function fixture(set: "valid" | "invalid", name: string): unknown {
  return readJson(join(examplesDir, set, name));
}

/** An invalid response is checked with its paired valid request when one pairs, else on its schema. */
function checkInvalid(name: string, body: unknown): CheckResult {
  if (parseName(name)?.kind === "request") return checkRequest(schemas, body);
  const requestName = pairedRequestName(name, validRequests);
  if (requestName === undefined) return checkResponseSchema(schemas, body);
  const request = fixture("valid", requestName);
  return checkPair(schemas, request, body, bindingFor(request));
}

let schemas: SchemaSet;
beforeAll(async () => {
  schemas = await loadSchemaSet(schemasDir);
});

describe("v1 fixtures through the checkers (contract §12, §8 Schema; II-AC-031)", () => {
  it("finds valid and invalid fixtures, each with a name that parses", () => {
    expect(validFiles.length).toBeGreaterThan(0);
    expect(invalidFiles.length).toBeGreaterThan(0);
    for (const name of [...validFiles, ...invalidFiles]) expect(parseName(name), name).toBeDefined();
  });

  it("expected-failures.json has exactly one entry per invalid fixture", () => {
    expect(Object.keys(expected).sort()).toEqual(invalidFiles);
  });

  it("each expectation names a listed rule and a JSON Pointer; a schema rule of its fixture's kind has an Ajv keyword", () => {
    const ruleIds: readonly string[] = RULES.map((definition) => definition.id);
    for (const [name, failure] of Object.entries(expected)) {
      const kind = parseName(name)?.kind;
      expect(ruleIds, name).toContain(failure.rule);
      expect(failure.path === "" || failure.path.startsWith("/"), name).toBe(true);
      if (kind === "request" && failure.rule === "REQ_SCHEMA") {
        expect(typeof failure.keyword, name).toBe("string");
      } else if (kind === "request") {
        expect(HARNESS_REQUEST_RULES, name).toContain(failure.rule);
        expect(failure.keyword, name).toBeUndefined();
      } else if (failure.rule === "RESP_SCHEMA") {
        expect(typeof failure.keyword, name).toBe("string");
      } else {
        expect(HARNESS_RESPONSE_RULES, name).toContain(failure.rule);
        expect(failure.keyword, name).toBeUndefined();
      }
    }
  });

  // The five case-variant fixtures are issue #934's (II-AC-058).
  it("names the seventeen harness-only response fixtures with their harness rules", () => {
    const harnessOnly = Object.entries(expected).filter(([, failure]) => HARNESS_RESPONSE_RULES.includes(failure.rule));
    expect(Object.fromEntries(harnessOnly.map(([name, failure]) => [name, failure.rule]))).toEqual({
      "resolve-response-box-migration-array-order-conflict.json": "RESP_NODE_CONFLICT",
      "resolve-response-box-migration-case-variant-ancestor.json": "RESP_NODE_CYCLE",
      "resolve-response-box-migration-case-variant-containment-cycle.json": "RESP_CONTAINMENT_CYCLE",
      "resolve-response-box-migration-case-variant-containment-unresolved.json": "RESP_CONTAINMENT_UNRESOLVED",
      "resolve-response-box-migration-case-variant-node-conflict.json": "RESP_NODE_CONFLICT",
      "resolve-response-box-migration-case-variant-non-ascii.json": "RESP_CONTAINMENT_UNRESOLVED",
      "resolve-response-box-migration-class-sla-unknown-target.json": "RESP_SLA_UNKNOWN_TARGET",
      "resolve-response-box-migration-containment-cycle.json": "RESP_CONTAINMENT_CYCLE",
      "resolve-response-box-migration-containment-unresolved.json": "RESP_CONTAINMENT_UNRESOLVED",
      "resolve-response-box-migration-forbidden-target.json": "RESP_TARGET_NOT_ALLOWED",
      "resolve-response-box-migration-limit-3-over-maximum.json": "RESP_CANDIDATE_MAXIMUM",
      "resolve-response-box-migration-node-conflict.json": "RESP_NODE_CONFLICT",
      "resolve-response-box-migration-node-cycle.json": "RESP_NODE_CYCLE",
      "resolve-response-box-migration-sla-unknown-target.json": "RESP_SLA_UNKNOWN_TARGET",
      "resolve-response-hospital-echo-mismatch.json": "RESP_ECHO_MISMATCH",
      "resolve-response-hospital-major-version-mismatch.json": "RESP_MAJOR_VERSION",
      "resolve-response-hospital-node-misplaced.json": "RESP_NODE_MISPLACED",
    });
  });

  it("each harness-only fixture passes the response schema, so only its harness rule can fail it", () => {
    for (const [name, failure] of Object.entries(expected)) {
      if (!HARNESS_RESPONSE_RULES.includes(failure.rule)) continue;
      expect(checkResponseSchema(schemas, fixture("invalid", name)), name).toEqual({ ok: true, violations: [] });
    }
  });

  it.each(validFiles)("valid fixture %s has no violation", (name) => {
    const body = fixture("valid", name);
    const result =
      parseName(name)?.kind === "request" ? checkRequest(schemas, body) : checkResponseSchema(schemas, body);
    expect(result).toEqual({ ok: true, violations: [] });
  });

  it.each(validResponses)(
    "valid response %s passes checkPair with its paired request and a binding that agrees with that request",
    (name) => {
      const requestName = pairedRequestName(name, validRequests);
      expect(requestName, `no paired request for ${name}`).toBeDefined();
      const request = fixture("valid", requestName ?? "");
      const result = checkPair(schemas, request, fixture("valid", name), bindingFor(request));
      expect(result).toEqual({ ok: true, violations: [] });
    },
  );

  it("pairs a response with the request whose case is its longest prefix", () => {
    expect(pairedRequestName("resolve-response-box-migration-additive-fields.json", validRequests)).toBe(
      "resolve-request-box-migration.json",
    );
    expect(pairedRequestName("resolve-response-box-migration-limit-3-over-maximum.json", validRequests)).toBe(
      "resolve-request-box-migration-limit-3.json",
    );
    for (const name of [
      "resolve-response-box-migration-node-cycle.json",
      "resolve-response-box-migration-class-sla-unknown-target.json",
      "resolve-response-box-migration-reordered-repeat.json",
      "resolve-response-box-migration-duplicate-child.json",
      "resolve-response-box-migration-depth-64.json",
      "resolve-response-box-migration-array-order-conflict.json",
      "resolve-response-box-migration-forbidden-target.json",
      "resolve-response-box-migration-containment-unresolved.json",
      "resolve-response-box-migration-containment-cycle.json",
      "resolve-response-box-migration-case-variant-ids.json",
      "resolve-response-box-migration-case-variant-ancestor.json",
      "resolve-response-box-migration-case-variant-node-conflict.json",
      "resolve-response-box-migration-case-variant-containment-unresolved.json",
      "resolve-response-box-migration-case-variant-non-ascii.json",
      "resolve-response-box-migration-case-variant-containment-cycle.json",
    ]) {
      expect(pairedRequestName(name, validRequests), name).toBe("resolve-request-box-migration.json");
    }
    for (const name of [
      "resolve-response-hospital-no-profile.json",
      "resolve-response-hospital-unavailable-kp-failed.json",
      "resolve-response-hospital-unavailable-still-resolving.json",
      "resolve-response-hospital-echo-mismatch.json",
      "resolve-response-hospital-node-misplaced.json",
      "resolve-response-hospital-major-version-mismatch.json",
    ]) {
      expect(pairedRequestName(name, validRequests), name).toBe("resolve-request-hospital.json");
    }
    // Issue #975: the answer to the context-only request pairs with that request, whose case is longer
    // than box-migration; the box-migration responses above keep their request.
    expect(pairedRequestName("resolve-response-box-migration-context.json", validRequests)).toBe(
      "resolve-request-box-migration-context.json",
    );
  });

  it.each(invalidFiles)("invalid fixture %s fails with its expected-failures.json entry", (name) => {
    const result = checkInvalid(name, fixture("invalid", name));
    expect(result.ok).toBe(false);
    expect(result.violations).toContainEqual(expect.objectContaining(expected[name]));
  });

  // Issue #937: the call has no operation member (contract section 3, Call; II-AC-059). Two fixtures
  // carry one, so the schemas reject it at the root; and the deleted profile fixture's relationship
  // type with no meaning moves to a resolve response.
  it.each([
    ["resolve-request-body-carries-operation.json", { rule: "REQ_SCHEMA", keyword: "not", path: "" }],
    ["resolve-response-body-carries-operation.json", { rule: "RESP_SCHEMA", keyword: "not", path: "" }],
    [
      "resolve-response-relationship-type-without-meaning.json",
      { rule: "RESP_SCHEMA", keyword: "required", path: "/knowledge/profile/relationshipTypes/carriedOn/meaning" },
    ],
  ])("has the invalid fixture %s, which fails with its entry %j", (name, entry) => {
    expect(invalidFiles).toContain(name);
    expect(expected).toHaveProperty([name], entry);
    const result = checkInvalid(name, fixture("invalid", name));
    expect(result.ok).toBe(false);
    expect(result.violations).toContainEqual(expect.objectContaining(entry));
  });

  // Issue #1013: contract section 5 names the cause of an `unavailable` answer in issues[] with
  // kp-failed or still-resolving. One valid response per code, each the answer to the hospital
  // request: no knowledge, one issue, and a message that quotes nothing from the request.
  it.each([
    ["resolve-response-hospital-unavailable-kp-failed.json", "kp-failed"],
    ["resolve-response-hospital-unavailable-still-resolving.json", "still-resolving"],
  ])("has the valid fixture %s: an unavailable answer whose one issue is %s", (name, code) => {
    expect(validFiles).toContain(name);
    expect(pairedRequestName(name, validRequests)).toBe("resolve-request-hospital.json");
    const request = fixture("valid", "resolve-request-hospital.json");
    const response = fixture("valid", name);
    expect(checkPair(schemas, request, response, bindingFor(request))).toEqual({ ok: true, violations: [] });
    expect(valueAt(response, "/status")).toBe("unavailable");
    expect(valueAt(response, "/issues")).toEqual([expect.objectContaining({ code })]);
    expect(valueAt(response, "/knowledge")).toBeUndefined();
    expect(valueAt(response, "/kpVersion")).toBeUndefined();
    const message = valueAt(response, "/issues/0/message");
    expect(typeof message).toBe("string");
    for (const pointer of ["/scope/entities/0/term", "/intentId"]) {
      expect(message, pointer).not.toContain(valueAt(request, pointer));
    }
    // The issue is checked, not ignored: with its code removed the response fails its schema.
    expect(checkResponseSchema(schemas, without(response, "/issues/0/code")).violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_SCHEMA", keyword: "required", path: "/issues/0/code" }),
    );
  });

  it("has an operation member in the two body-carries-operation fixtures only", () => {
    const carrying = [
      ...validFiles.map((name) => ({ name, body: fixture("valid", name) })),
      ...invalidFiles.map((name) => ({ name, body: fixture("invalid", name) })),
    ]
      .filter(({ body }) => valueAt(body, "/operation") !== undefined)
      .map(({ name }) => name);
    expect(carrying).toEqual([
      "resolve-request-body-carries-operation.json",
      "resolve-response-body-carries-operation.json",
    ]);
  });
});

describe("fixture runner (design: Fixtures; contract §12)", () => {
  interface RunOutput {
    results: { file: string; outcome: string; violations: { rule: string; path: string; keyword?: string }[] }[];
    summary: { passed: number; failed: number };
  }

  let tempDirs: string[] = [];
  afterEach(() => {
    for (const dir of tempDirs) rmSync(dir, { recursive: true, force: true });
    tempDirs = [];
  });

  /** A temporary copy of the repository's v1 examples; only the copy is changed. */
  function examplesCopy(): string {
    const dir = mkdtempSync(join(tmpdir(), "ia-conformance-examples-"));
    tempDirs.push(dir);
    cpSync(repoExamplesDir, dir, { recursive: true });
    return dir;
  }

  async function run(examples: string): Promise<{ exitCode: number; output: RunOutput }> {
    const { exitCode, stdout } = await runCli([
      "--schemas",
      repoSchemasDir,
      "--examples",
      examples,
      "--format",
      "json",
    ]);
    return { exitCode, output: JSON.parse(stdout) as RunOutput };
  }

  function resultFor(output: RunOutput, name: string) {
    return output.results.find((result) => result.file.endsWith(name));
  }

  function writeJson(path: string, value: unknown): void {
    writeFileSync(path, `${JSON.stringify(value, null, 2)}\n`);
  }

  it("passes every v1 fixture of the directories it is given", async () => {
    const { exitCode, stdout } = await runCli(["--schemas", schemasDir, "--examples", examplesDir, "--format", "json"]);
    const output = JSON.parse(stdout) as RunOutput;
    expect(exitCode).toBe(0);
    expect(output.results).toHaveLength(validFiles.length + invalidFiles.length);
    for (const name of [...validFiles, ...invalidFiles]) expect(resultFor(output, name)?.outcome, name).toBe("PASS");
    expect(output.summary).toEqual({ passed: validFiles.length + invalidFiles.length, failed: 0 });
  });

  it("fails an expectation that has no fixture", async () => {
    const dir = examplesCopy();
    rmSync(join(dir, "invalid", "resolve-request-missing-limits.json"));
    const { exitCode, output } = await run(dir);
    expect(exitCode).toBe(1);
    expect(resultFor(output, "resolve-request-missing-limits.json")?.outcome).toBe("FAIL");
    expect(output.summary.failed).toBeGreaterThanOrEqual(1);
  });

  it("fails an invalid fixture that has no expectation", async () => {
    const dir = examplesCopy();
    const body = readJson(join(dir, "invalid", "resolve-request-missing-limits.json"));
    writeJson(join(dir, "invalid", "resolve-request-unlisted-case.json"), body);
    const { exitCode, output } = await run(dir);
    expect(exitCode).toBe(1);
    expect(resultFor(output, "resolve-request-unlisted-case.json")?.outcome).toBe("FAIL");
    expect(resultFor(output, "resolve-request-missing-limits.json")?.outcome).toBe("PASS");
  });

  it("fails an invalid fixture that fails for another reason than its expectation", async () => {
    const dir = examplesCopy();
    const otherReason = readJson(join(dir, "invalid", "resolve-request-major-zero.json"));
    writeJson(join(dir, "invalid", "resolve-request-missing-limits.json"), otherReason);
    const { exitCode, output } = await run(dir);
    expect(exitCode).toBe(1);
    expect(resultFor(output, "resolve-request-missing-limits.json")?.outcome).toBe("FAIL");
  });

  it("fails an invalid fixture that passes", async () => {
    const dir = examplesCopy();
    const valid = readJson(join(dir, "valid", "resolve-request-hospital.json"));
    writeJson(join(dir, "invalid", "resolve-request-missing-limits.json"), valid);
    const { exitCode, output } = await run(dir);
    expect(exitCode).toBe(1);
    expect(resultFor(output, "resolve-request-missing-limits.json")?.outcome).toBe("FAIL");
  });

  // The expectation for resolve-request-missing-limits.json is REQ_SCHEMA, `required`, /limits.
  // Each of the next two bodies matches it in all but one part, so the runner must compare all three.
  it("fails an invalid fixture with its expected rule and path but another keyword", async () => {
    const dir = examplesCopy();
    const wrongType = withValue(readJson(join(dir, "valid", "resolve-request-hospital.json")), "/limits", "200");
    writeJson(join(dir, "invalid", "resolve-request-missing-limits.json"), wrongType);
    const { exitCode, output } = await run(dir);
    expect(exitCode).toBe(1);
    const result = resultFor(output, "resolve-request-missing-limits.json");
    expect(result?.outcome).toBe("FAIL");
    expect(result?.violations).toContainEqual(
      expect.objectContaining({ rule: "REQ_SCHEMA", keyword: "type", path: "/limits" }),
    );
  });

  it("fails an invalid fixture with its expected rule and keyword but at another path", async () => {
    const dir = examplesCopy();
    const otherMember = readJson(join(dir, "invalid", "resolve-request-missing-major.json"));
    writeJson(join(dir, "invalid", "resolve-request-missing-limits.json"), otherMember);
    const { exitCode, output } = await run(dir);
    expect(exitCode).toBe(1);
    const result = resultFor(output, "resolve-request-missing-limits.json");
    expect(result?.outcome).toBe("FAIL");
    expect(result?.violations).toContainEqual(
      expect.objectContaining({ rule: "REQ_SCHEMA", keyword: "required", path: "/intentSpecification/major" }),
    );
  });

  it("fails a valid response that no valid request pairs with, so its pair check cannot be skipped", async () => {
    const dir = examplesCopy();
    rmSync(join(dir, "valid", "resolve-request-hospital.json"));
    const { exitCode, output } = await run(dir);
    expect(exitCode).toBe(1);
    expect(resultFor(output, "resolve-response-hospital.json")?.outcome).toBe("FAIL");
    expect(resultFor(output, "resolve-response-hospital-no-profile.json")?.outcome).toBe("FAIL");
    expect(resultFor(output, "resolve-response-box-migration.json")?.outcome).toBe("PASS");
  });

  it("fails a valid fixture that has a violation", async () => {
    const dir = examplesCopy();
    const path = join(dir, "valid", "resolve-request-hospital.json");
    writeJson(path, without(readJson(path), "/limits"));
    const { exitCode, output } = await run(dir);
    expect(exitCode).toBe(1);
    const result = resultFor(output, "resolve-request-hospital.json");
    expect(result?.outcome).toBe("FAIL");
    expect(result?.violations).toContainEqual(
      expect.objectContaining({ rule: "REQ_SCHEMA", keyword: "required", path: "/limits" }),
    );
  });

  it("runs a valid response through checkPair: one that passes its schema but not its echo fails", async () => {
    const dir = examplesCopy();
    const path = join(dir, "valid", "resolve-response-hospital.json");
    writeJson(path, withValue(readJson(path), "/requestId", "req-kp-999"));
    const { exitCode, output } = await run(dir);
    expect(exitCode).toBe(1);
    const result = resultFor(output, "resolve-response-hospital.json");
    expect(result?.outcome).toBe("FAIL");
    expect(result?.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_ECHO_MISMATCH", path: "/requestId" }),
    );
  });

  it("pairs a valid response with the request whose case is its longest prefix", async () => {
    const dir = examplesCopy();
    // A shorter prefix, `box`, with another requestId: pairing with it would fail the echo.
    const shorter = withValue(
      readJson(join(dir, "valid", "resolve-request-box-migration.json")),
      "/requestId",
      "req-kp-555",
    );
    writeJson(join(dir, "valid", "resolve-request-box.json"), shorter);
    const { exitCode, output } = await run(dir);
    expect(resultFor(output, "resolve-response-box-migration.json")?.outcome).toBe("PASS");
    expect(resultFor(output, "resolve-response-box-migration-additive-fields.json")?.outcome).toBe("PASS");
    expect(exitCode).toBe(0);
  });

  // The call has no operation, so only a `resolve-` name parses (issue #937).
  it.each([
    ["a revalidate name", "revalidate-request-hospital.json"],
    ["a profile name", "profile-request-box-migration.json"],
    ["an unknown kind", "resolve-reply-hospital.json"],
    ["no case", "resolve-request.json"],
  ])("fails a fixture whose name does not parse: %s", async (_label, name) => {
    const dir = examplesCopy();
    writeFileSync(join(dir, "valid", name), readFileSync(join(dir, "valid", "resolve-request-hospital.json")));
    const { exitCode, output } = await run(dir);
    expect(exitCode).toBe(1);
    expect(resultFor(output, name)?.outcome).toBe("FAIL");
  });

  it("selects the schema by name: a request body under a response name fails", async () => {
    const dir = examplesCopy();
    const request = readJson(join(dir, "valid", "resolve-request-hospital.json"));
    writeJson(join(dir, "valid", "resolve-response-hospital-misnamed.json"), request);
    const { exitCode, output } = await run(dir);
    expect(exitCode).toBe(1);
    const result = resultFor(output, "resolve-response-hospital-misnamed.json");
    expect(result?.outcome).toBe("FAIL");
    expect(result?.violations).toContainEqual(expect.objectContaining({ rule: "RESP_SCHEMA" }));
  });

  /** The result for exactly `file` (`valid/<name>` or `invalid/<name>`), not a name that ends the same. */
  function resultAt(output: RunOutput, file: string) {
    return output.results.find((result) => result.file === file);
  }

  // Issue #937: the call has no operation, so a profile-, revalidate- or domain-profile- name does
  // not parse, even beside a request of the same name family that would pair with it.
  it("refuses a profile-, revalidate- or domain-profile- name: each such valid fixture fails, though its body is valid", async () => {
    const dir = examplesCopy();
    const copies: Record<string, string> = {
      "profile-request-box-migration.json": "resolve-request-box-migration.json",
      "profile-response-box-migration.json": "resolve-response-box-migration.json",
      "revalidate-request-hospital.json": "resolve-request-hospital.json",
      "revalidate-response-hospital.json": "resolve-response-hospital.json",
      "domain-profile-request-box-migration.json": "resolve-request-box-migration.json",
      "domain-profile-response-box-migration.json": "resolve-response-box-migration.json",
    };
    for (const [name, source] of Object.entries(copies)) {
      writeJson(join(dir, "valid", name), readJson(join(dir, "valid", source)));
    }
    const { exitCode, output } = await run(dir);
    for (const name of Object.keys(copies)) expect(resultAt(output, `valid/${name}`)?.outcome, name).toBe("FAIL");
    expect(resultAt(output, "valid/resolve-request-box-migration.json")?.outcome).toBe("PASS");
    expect(resultAt(output, "valid/resolve-response-box-migration.json")?.outcome).toBe("PASS");
    expect(exitCode).toBe(1);
  });

  it("pairs an invalid response with its valid request: the limit-3 fixture passes only beside its limit-3 request", async () => {
    const { output } = await run(repoExamplesDir);
    expect(resultAt(output, "invalid/resolve-response-box-migration-limit-3-over-maximum.json")?.outcome).toBe("PASS");
    const dir = examplesCopy();
    // Without it, the fixture pairs with resolve-request-box-migration (500 candidates) and nothing fails it.
    rmSync(join(dir, "valid", "resolve-request-box-migration-limit-3.json"));
    const { exitCode, output: without3 } = await run(dir);
    expect(exitCode).toBe(1);
    expect(resultAt(without3, "invalid/resolve-response-box-migration-limit-3-over-maximum.json")?.outcome).toBe(
      "FAIL",
    );
  });

  // The linked resolve-response-box-migration writes each service once, so these two use the
  // reordered-repeat response, which keeps the nested form: svc-1 three levels deep and svc-3 repeated.
  it("runs the tree rules on a valid response: a repeat that differs fails it", async () => {
    const dir = examplesCopy();
    const name = "resolve-response-box-migration-reordered-repeat.json";
    const path = join(dir, "valid", name);
    writeJson(path, withValue(readJson(path), "/knowledge/resources/1/contains/1/contains/0/resourceClass", "gold"));
    const { exitCode, output } = await run(dir);
    expect(exitCode).toBe(1);
    const result = resultAt(output, `valid/${name}`);
    expect(result?.outcome).toBe("FAIL");
    expect(result?.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_NODE_CONFLICT", path: "/knowledge/resources/1/contains/1/contains/0" }),
    );
  });

  it("runs the containment rules on a valid response: a containment link to a missing node fails it", async () => {
    const dir = examplesCopy();
    const path = join(dir, "valid", "resolve-response-box-migration.json");
    writeJson(path, withValue(readJson(path), "/knowledge/resources/3/relationships/2/resourceId", "box-1/port-9"));
    const { exitCode, output } = await run(dir);
    expect(exitCode).toBe(1);
    const result = resultAt(output, "valid/resolve-response-box-migration.json");
    expect(result?.outcome).toBe("FAIL");
    expect(result?.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_CONTAINMENT_UNRESOLVED", path: "/knowledge/resources/3/relationships/2" }),
    );
  });

  it("allows a valid response's target on a node at any depth: the test binding reads every node", async () => {
    const dir = examplesCopy();
    const name = "resolve-response-box-migration-reordered-repeat.json";
    const path = join(dir, "valid", name);
    const targetReferences = { observer: { target: "svc-1-observer", profile: "svc-assurance-v1" } };
    writeJson(
      path,
      withValue(readJson(path), "/knowledge/resources/0/contains/0/contains/0/targetReferences", targetReferences),
    );
    const { exitCode, output } = await run(dir);
    expect(resultAt(output, `valid/${name}`)?.outcome).toBe("PASS");
    expect(exitCode).toBe(0);
  });
});

describe("runFixtures: invalid responses, pairing and the tree rules (design: Fixture runner; II-AC-034, II-AC-043)", () => {
  let repoSchemas: SchemaSet;
  beforeAll(async () => {
    repoSchemas = await loadSchemaSet(repoSchemasDir);
  });

  const repoValid: readonly Fixture[] = listFixtures(repoExamplesDir, "valid").map((name) => ({
    name,
    body: validFixture(name),
  }));
  const requestNames = repoValid.map((fixture) => fixture.name).filter((name) => parseName(name)?.kind === "request");

  /** The runner's result for one invalid fixture and its expectation, beside `valid`. */
  function runInvalidOne(
    name: string,
    body: unknown,
    expectation: RunnerExpectation,
    valid: readonly Fixture[] = repoValid,
  ): { outcome: string; problem?: string; violations: readonly { rule: string; path: string }[] } | undefined {
    const results = runFixtures(repoSchemas, valid, [{ name, body }], new Map([[name, expectation]]));
    return results.find((result) => result.file === `invalid/${name}`);
  }

  /**
   * `response` as a partial answer whose knowledge holds the profile only, with a classSla key,
   * maxJitterMs, that profile.targetNames does not list: the form the deleted profile fixtures
   * took, now a resolve response (issue #937). A partial answer need not carry knowledge.resources.
   */
  function partialProfileOnly(response: unknown): unknown {
    return withValues(without(response, "/knowledge/resources"), {
      "/status": "partial",
      "/completeness": "partial",
      "/issues": [{ code: "part-unavailable", severity: "error" }],
      "/knowledge/profile/classSla/standard/maxJitterMs": 5,
    });
  }

  // Issue #937: the call has no operation, so a fixture name is resolve-<kind>-<case>.json and
  // gives a kind and a case only.
  it("parses a resolve- name to its kind and case only", () => {
    expect(parseFixtureName("resolve-request-box-migration.json")).toEqual({ kind: "request", case: "box-migration" });
    expect(parseFixtureName("resolve-response-ok-without-kp-version.json")).toEqual({
      kind: "response",
      case: "ok-without-kp-version",
    });
  });

  it.each([
    "profile-request-box-migration.json",
    "profile-response-box-migration.json",
    "revalidate-request-hospital.json",
    "revalidate-response-hospital.json",
    "domain-profile-request-box-migration.json",
    "domain-profile-response-box-migration.json",
  ])("does not parse %s: only a resolve- name parses", (name) => {
    expect(parseFixtureName(name)).toBeUndefined();
  });

  it("pairs no response with a profile- or revalidate- request, which does not parse", () => {
    const withOldNames = [...requestNames, "profile-request-box-migration.json", "revalidate-request-hospital.json"];
    expect(runnerPairedRequestName("profile-response-box-migration.json", withOldNames)).toBeUndefined();
    expect(runnerPairedRequestName("revalidate-response-hospital.json", withOldNames)).toBeUndefined();
    expect(runnerPairedRequestName("resolve-response-hospital.json", withOldNames)).toBe(
      "resolve-request-hospital.json",
    );
  });

  it("fails a profile-, revalidate- or domain-profile- fixture with the name problem, which names resolve-<kind>-<case>.json", () => {
    const valid: Fixture[] = [
      ...repoValid,
      { name: "profile-request-box-migration.json", body: validFixture("resolve-request-box-migration.json") },
      { name: "profile-response-box-migration.json", body: validFixture("resolve-response-box-migration.json") },
      { name: "revalidate-request-hospital.json", body: validFixture("resolve-request-hospital.json") },
      { name: "revalidate-response-hospital.json", body: validFixture("resolve-response-hospital.json") },
      { name: "domain-profile-response-box-migration.json", body: validFixture("resolve-response-box-migration.json") },
    ];
    const results = runFixtures(repoSchemas, valid, [], new Map());
    for (const name of [
      "profile-request-box-migration.json",
      "profile-response-box-migration.json",
      "revalidate-request-hospital.json",
      "revalidate-response-hospital.json",
      "domain-profile-response-box-migration.json",
    ]) {
      const result = results.find((found) => found.file === `valid/${name}`);
      expect(result?.outcome, name).toBe("FAIL");
      expect(result?.problem, name).toContain("resolve-<kind>-<case>.json");
    }
  });

  it.each([
    ["resolve-request-major-version-mismatch.json", "REQ_MAJOR_VERSION"],
    ["resolve-response-hospital-major-version-mismatch.json", "RESP_MAJOR_VERSION"],
  ])("reports the major/version rule for %s, which passes its schema", (name, rule) => {
    const expectation = { rule, path: "/intentSpecification/major" };
    const result = runInvalidOne(name, invalidFixture(name), expectation);
    expect(result?.outcome).toBe("PASS");
    expect(result?.violations).toContainEqual(expect.objectContaining(expectation));
    expect(result?.violations.map((violation) => violation.rule)).not.toContain(
      rule === "REQ_MAJOR_VERSION" ? "REQ_SCHEMA" : "RESP_SCHEMA",
    );
  });

  it("fails the limit-3 fixture with RESP_CANDIDATE_MAXIMUM against its paired request", () => {
    const name = "resolve-response-box-migration-limit-3-over-maximum.json";
    const expectation = { rule: "RESP_CANDIDATE_MAXIMUM", path: "/knowledge/resources" };
    expect(runnerPairedRequestName(name, requestNames)).toBe("resolve-request-box-migration-limit-3.json");
    const result = runInvalidOne(name, invalidFixture(name), expectation);
    expect(result?.outcome).toBe("PASS");
    expect(result?.violations).toContainEqual(expect.objectContaining(expectation));
  });

  it("checks a paired invalid response with the pair rules: an echo mismatch is found", () => {
    const name = "resolve-response-box-migration-echo-mismatch.json";
    const body = withValue(validFixture("resolve-response-box-migration.json"), "/requestId", "req-kp-999");
    expect(runnerPairedRequestName(name, requestNames)).toBe("resolve-request-box-migration.json");
    const result = runInvalidOne(name, body, { rule: "RESP_ECHO_MISMATCH", path: "/requestId" });
    expect(result?.outcome).toBe("PASS");
  });

  it("does not invent a pair: an unpaired invalid response whose only fault is its echo passes, so it fails its run", () => {
    const name = "resolve-response-unpaired-echo-mismatch.json";
    const body = withValue(validFixture("resolve-response-box-migration.json"), "/requestId", "req-kp-999");
    expect(runnerPairedRequestName(name, requestNames)).toBeUndefined();
    const result = runInvalidOne(name, body, { rule: "RESP_ECHO_MISMATCH", path: "/requestId" });
    expect(result?.outcome).toBe("FAIL");
    expect(result?.problem).toBeDefined();
  });

  it.each([
    [
      "resolve-response-unpaired-node-cycle.json",
      () => invalidFixture("resolve-response-box-migration-node-cycle.json"),
      { rule: "RESP_NODE_CYCLE", path: "/knowledge/resources/0/contains/0/contains/2" },
    ],
    [
      "resolve-response-unpaired-node-conflict.json",
      () => invalidFixture("resolve-response-box-migration-node-conflict.json"),
      { rule: "RESP_NODE_CONFLICT", path: "/knowledge/resources/1/contains/1/contains/0" },
    ],
    [
      "resolve-response-unpaired-containment-unresolved.json",
      () => invalidFixture("resolve-response-box-migration-containment-unresolved.json"),
      { rule: "RESP_CONTAINMENT_UNRESOLVED", path: "/knowledge/resources/3/relationships/2" },
    ],
    [
      "resolve-response-unpaired-containment-cycle.json",
      () => invalidFixture("resolve-response-box-migration-containment-cycle.json"),
      { rule: "RESP_CONTAINMENT_CYCLE", path: "/knowledge/resources/0" },
    ],
    [
      "resolve-response-unpaired-sla-unknown-target.json",
      () => invalidFixture("resolve-response-box-migration-sla-unknown-target.json"),
      { rule: "RESP_SLA_UNKNOWN_TARGET", path: "/knowledge/resources/0/contains/0/sla/maxPortFlapsPerDay" },
    ],
    [
      "resolve-response-unpaired-class-sla-unknown-target.json",
      () => invalidFixture("resolve-response-box-migration-class-sla-unknown-target.json"),
      { rule: "RESP_SLA_UNKNOWN_TARGET", path: "/knowledge/profile/classSla/standard/maxJitterMs" },
    ],
    [
      "resolve-response-unpaired-profile-only-class-sla-unknown-target.json",
      () => partialProfileOnly(validFixture("resolve-response-box-migration.json")),
      { rule: "RESP_SLA_UNKNOWN_TARGET", path: "/knowledge/profile/classSla/standard/maxJitterMs" },
    ],
    [
      "resolve-response-unpaired-one-node-sla-unknown-target.json",
      () =>
        withValue(validFixture("resolve-response-box-migration.json"), "/knowledge/resources", [
          { resourceId: "box-1", resourceType: "device", sla: { maxPortFlapsPerDay: 3 } },
        ]),
      { rule: "RESP_SLA_UNKNOWN_TARGET", path: "/knowledge/resources/0/sla/maxPortFlapsPerDay" },
    ],
    [
      "resolve-response-unpaired-top-level-node-conflict.json",
      () =>
        withValue(validFixture("resolve-response-hospital.json"), "/knowledge", {
          resources: [
            { resourceId: "SYD-SEC-01", resourceType: "access-resource" },
            { resourceId: "SYD-SEC-01", resourceType: "mobile-access" },
          ],
        }),
      { rule: "RESP_NODE_CONFLICT", path: "/knowledge/resources/1" },
    ],
  ])("runs the tree rules on %s, which no valid request pairs with", (name, body, expectation) => {
    expect(runnerPairedRequestName(name, requestNames)).toBeUndefined();
    const result = runInvalidOne(name, body(), expectation);
    expect(result?.outcome).toBe("PASS");
    expect(result?.violations).toContainEqual(expect.objectContaining(expectation));
  });

  it("checks classSla on a paired response whose knowledge holds the profile only, with no knowledge.resources", () => {
    const name = "resolve-response-box-migration-profile-only-class-sla-unknown-target.json";
    const body = partialProfileOnly(validFixture("resolve-response-box-migration.json"));
    const expectation = { rule: "RESP_SLA_UNKNOWN_TARGET", path: "/knowledge/profile/classSla/standard/maxJitterMs" };
    expect(runnerPairedRequestName(name, requestNames)).toBe("resolve-request-box-migration.json");
    const result = runInvalidOne(name, body, expectation);
    expect(result?.outcome).toBe("PASS");
    expect(result?.violations).toEqual([expect.objectContaining(expectation)]);
  });

  it("runs the tree rules on an invalid response that also fails its schema", () => {
    const name = "resolve-response-unpaired-cycle-without-kp-version.json";
    const body = without(invalidFixture("resolve-response-box-migration-node-cycle.json"), "/kpVersion");
    const expectation = { rule: "RESP_NODE_CYCLE", path: "/knowledge/resources/0/contains/0/contains/2" };
    const result = runInvalidOne(name, body, expectation);
    expect(result?.outcome).toBe("PASS");
    expect(result?.violations).toContainEqual(expect.objectContaining({ rule: "RESP_SCHEMA", path: "/kpVersion" }));
  });
});

describe("runFixtures: the shadowed-valid binding of an invalid response (design: Fixture runner; II-AC-035)", () => {
  // An invalid response's test binding allows only the targets of the valid response it shadows:
  // the valid response whose case is the longest prefix of its own case. With none, it allows the
  // invalid response's own targets. A valid response keeps its own.
  let repoSchemas: SchemaSet;
  beforeAll(async () => {
    repoSchemas = await loadSchemaSet(repoSchemasDir);
  });

  // The nested node a test target goes on: box-1's port in the linked resolve-response-box-migration.
  const PORT = "/knowledge/resources/0/contains/0";
  const SPE = "/knowledge/resources/2";
  const repoValid = (): Fixture[] =>
    listFixtures(repoExamplesDir, "valid").map((name) => ({ name, body: validFixture(name) }));

  /** The runner's result for `name`, run as the only invalid fixture beside `valid`. */
  function runOne(name: string, body: unknown, expectation: RunnerExpectation, valid: readonly Fixture[]) {
    const results = runFixtures(repoSchemas, valid, [{ name, body }], new Map([[name, expectation]]));
    return results.find((result) => result.file === `invalid/${name}`);
  }

  /** The box-migration response with an observer target on box-1's port that no other fixture names. */
  function boxWithPortTarget(target: string): unknown {
    return withValue(validFixture("resolve-response-box-migration.json"), `${PORT}/targetReferences`, {
      observer: { target },
    });
  }

  it("fails the forbidden-target fixture: its optimiser target is not one its shadowed valid response names", () => {
    const name = "resolve-response-box-migration-forbidden-target.json";
    const expectation = {
      rule: "RESP_TARGET_NOT_ALLOWED",
      path: "/knowledge/profile/targetReferences/optimiser/target",
    };
    const result = runOne(name, invalidFixture(name), expectation, repoValid());
    expect(result?.outcome).toBe("PASS");
    expect(result?.violations).toEqual([expect.objectContaining(expectation)]);
  });

  it("fails an extra target on a nested node of an invalid response, against the valid response it shadows", () => {
    const name = "resolve-response-box-migration-extra-target.json";
    const expectation = { rule: "RESP_TARGET_NOT_ALLOWED", path: `${PORT}/targetReferences/observer/target` };
    const result = runOne(name, boxWithPortTarget("port-observer"), expectation, repoValid());
    expect(result?.outcome).toBe("PASS");
    expect(result?.violations).toEqual([expect.objectContaining(expectation)]);
  });

  it("allows an invalid response's own targets when no valid response's case is a prefix of its case", () => {
    // Without resolve-response-box-migration, nothing is shadowed, so the port's target is allowed and
    // the expected failure does not occur.
    const name = "resolve-response-box-migration-extra-target.json";
    const valid = repoValid().filter((fixture) => fixture.name !== "resolve-response-box-migration.json");
    const expectation = { rule: "RESP_TARGET_NOT_ALLOWED", path: `${PORT}/targetReferences/observer/target` };
    const result = runOne(name, boxWithPortTarget("port-observer"), expectation, valid);
    expect(result?.outcome).toBe("FAIL");
    expect(result?.violations ?? []).toEqual([]);
  });

  it("shadows the longest prefix: a valid response that names the port's target allows it, though a shorter one does not", () => {
    const longer = {
      name: "resolve-response-box-migration-port-observer.json",
      body: boxWithPortTarget("port-observer"),
    };
    const name = "resolve-response-box-migration-port-observer-rogue-spe.json";
    const body = withValue(boxWithPortTarget("port-observer"), `${SPE}/targetReferences`, {
      orchestrator: { target: "rogue-orchestrator" },
    });
    const expectation = { rule: "RESP_TARGET_NOT_ALLOWED", path: `${SPE}/targetReferences/orchestrator/target` };
    const result = runOne(name, body, expectation, [...repoValid(), longer]);
    expect(result?.outcome).toBe("PASS");
    expect(result?.violations).toEqual([expect.objectContaining(expectation)]);
  });

  it("shadows only a valid response whose name parses: a profile-named copy of the box-migration response shadows nothing", () => {
    // profile-response-box-migration carries the box-migration response's targets under a name that
    // does not parse (issue #937), so it does not narrow a resolve response's binding:
    // resolve-response-box-migration does.
    const name = "resolve-response-box-migration-extra-target.json";
    const valid = [
      ...repoValid().filter((fixture) => fixture.name !== "resolve-response-box-migration.json"),
      { name: "profile-response-box-migration.json", body: validFixture("resolve-response-box-migration.json") },
    ];
    const result = runOne(
      name,
      boxWithPortTarget("port-observer"),
      { rule: "RESP_TARGET_NOT_ALLOWED", path: `${PORT}/targetReferences/observer/target` },
      valid,
    );
    expect(result?.outcome).toBe("FAIL");
  });

  it("keeps a valid response's own targets: a valid response with a target no other fixture names passes", () => {
    const valid = [
      ...repoValid().filter((fixture) => fixture.name !== "resolve-response-box-migration.json"),
      { name: "resolve-response-box-migration.json", body: boxWithPortTarget("port-observer") },
    ];
    const results = runFixtures(repoSchemas, valid, [], new Map());
    expect(results.find((result) => result.file === "valid/resolve-response-box-migration.json")?.outcome).toBe("PASS");
  });
});

describe("fixtureBinding: the test binding a pair is checked with (design: Fixture runner)", () => {
  function allowed(binding: ReturnType<typeof fixtureBinding>, kind: "optimiser" | "orchestrator" | "observer") {
    return [...(binding.allowedTargets[kind] ?? [])];
  }

  it("allows the targets of a top-level node: the hospital location service", () => {
    const binding = fixtureBinding(
      validFixture("resolve-request-hospital.json"),
      validFixture("resolve-response-hospital.json"),
    );
    expect(allowed(binding, "optimiser")).toContain("t7-gurobi-optimiser");
    expect(allowed(binding, "orchestrator")).toContain("t7-network-orchestrator");
    expect(allowed(binding, "observer")).toContain("t7-observability-platform");
  });

  it("allows the targets of knowledge.profile.targetReferences", () => {
    const binding = fixtureBinding(
      validFixture("resolve-request-box-migration.json"),
      without(validFixture("resolve-response-box-migration.json"), "/knowledge/resources"),
    );
    expect(allowed(binding, "optimiser")).toContain("optimiser");
    expect(allowed(binding, "orchestrator")).toContain("manual-field-planner");
    expect(allowed(binding, "observer")).toContain("t7-observability-platform");
  });

  it("allows the targets of a node at any depth, beside the profile's", () => {
    const response = withValue(
      validFixture("resolve-response-box-migration.json"),
      "/knowledge/resources/1/contains/0/targetReferences",
      { observer: { target: "port-observer" }, optimiser: { target: "port-optimiser" } },
    );
    const binding = fixtureBinding(validFixture("resolve-request-box-migration.json"), response);
    expect(allowed(binding, "observer")).toEqual(
      expect.arrayContaining(["port-observer", "t7-observability-platform"]),
    );
    expect(allowed(binding, "optimiser")).toEqual(expect.arrayContaining(["port-optimiser", "optimiser"]));
    expect(allowed(binding, "orchestrator")).toContain("manual-field-planner");
  });

  it("allows nothing the response does not name", () => {
    const binding = fixtureBinding(
      validFixture("resolve-request-hospital.json"),
      validFixture("resolve-response-hospital.json"),
    );
    for (const kind of ["optimiser", "orchestrator", "observer"] as const) {
      expect(allowed(binding, kind)).not.toContain("rogue-target");
      expect(allowed(binding, kind).length).toBeGreaterThan(0);
    }
    expect(valueAt(binding, "/maxCandidates")).toBe(200);
  });
});

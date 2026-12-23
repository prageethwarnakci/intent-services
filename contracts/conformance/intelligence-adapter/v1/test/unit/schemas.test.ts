// createSchemaSet and loadSchemaSet: the v1 ResolveRequest and ResolveResponse schemas, compiled
// as JSON Schema Draft 2020-12. Backing: contract section 3 (Versioning: II MS validates every
// response against the schema of the binding's contractVersion) and section 8 (Schema); II-AC-031.
import { copyFileSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import { checkResponseSchema } from "../../src/index.ts";
import { checkRequest } from "../../src/request.ts";
import { createSchemaSet, loadSchemaSet } from "../../src/schemas.ts";
import { valueAt, withValue, without } from "../cases/json.ts";
import { nestedBoxMigrationResolvePair } from "../cases/pairs.ts";
import { repoSchemasDir, requestSchemaJson, responseSchemaJson, validFixture } from "../cases/repo.ts";

const OK = { ok: true, violations: [] };

function ruleKeywordPaths(result: {
  violations: readonly { rule: string; keyword?: string; path: string }[];
}): (string | undefined)[][] {
  return result.violations.map((violation) => [violation.rule, violation.keyword, violation.path]);
}

let tempDirs: string[] = [];
function tempDir(): string {
  const dir = mkdtempSync(join(tmpdir(), "ia-conformance-schemas-"));
  tempDirs.push(dir);
  return dir;
}
afterEach(() => {
  for (const dir of tempDirs) rmSync(dir, { recursive: true, force: true });
  tempDirs = [];
});

describe("loadSchemaSet (contract §3 Versioning, §8 Schema; II-AC-031)", () => {
  // Each rejection test first loads the repository's directory, so a loader that always rejects fails.
  async function control(): Promise<void> {
    await expect(loadSchemaSet(repoSchemasDir)).resolves.toBeDefined();
  }

  it("compiles both v1 schemas from the directory it is given", async () => {
    const schemas = await loadSchemaSet(repoSchemasDir);
    expect(checkRequest(schemas, validFixture("resolve-request-hospital.json"))).toEqual(OK);
    expect(checkResponseSchema(schemas, validFixture("resolve-response-hospital.json"))).toEqual(OK);
  });

  it("rejects a directory with no resolve-response.schema.json", async () => {
    await control();
    const dir = tempDir();
    copyFileSync(join(repoSchemasDir, "resolve-request.schema.json"), join(dir, "resolve-request.schema.json"));
    await expect(loadSchemaSet(dir)).rejects.toThrow();
  });

  it("rejects a directory with no resolve-request.schema.json", async () => {
    await control();
    const dir = tempDir();
    copyFileSync(join(repoSchemasDir, "resolve-response.schema.json"), join(dir, "resolve-response.schema.json"));
    await expect(loadSchemaSet(dir)).rejects.toThrow();
  });

  it("rejects a directory that does not exist", async () => {
    await control();
    await expect(loadSchemaSet(join(tempDir(), "absent"))).rejects.toThrow();
  });

  it("rejects a schema file that is not JSON", async () => {
    await control();
    const dir = tempDir();
    copyFileSync(join(repoSchemasDir, "resolve-request.schema.json"), join(dir, "resolve-request.schema.json"));
    writeFileSync(join(dir, "resolve-response.schema.json"), "{ not json");
    await expect(loadSchemaSet(dir)).rejects.toThrow();
  });
});

describe("createSchemaSet (contract §3 Versioning, §8 Schema; II-AC-031)", () => {
  it("compiles the parsed v1 schemas", () => {
    const schemas = createSchemaSet(requestSchemaJson(), responseSchemaJson());
    expect(checkRequest(schemas, validFixture("resolve-request-box-migration.json"))).toEqual(OK);
    expect(checkResponseSchema(schemas, validFixture("resolve-response-box-migration.json"))).toEqual(OK);
  });

  // Issue #937: the call has no operation member (contract section 3, Call; II-AC-059). Both schemas
  // reject one at the root with `not`, as they reject contractVersion, which the endpoint path holds.
  it("accepts a request and a response that carry no operation member", () => {
    const schemas = createSchemaSet(requestSchemaJson(), responseSchemaJson());
    const request = validFixture("resolve-request-hospital.json");
    const response = validFixture("resolve-response-hospital.json");
    expect(valueAt(request, "/operation")).toBeUndefined();
    expect(valueAt(response, "/operation")).toBeUndefined();
    expect(checkRequest(schemas, request)).toEqual(OK);
    expect(checkResponseSchema(schemas, response)).toEqual(OK);
  });

  it.each([
    ["operation", "resolve"],
    ["operation", "revalidate"],
    ["operation", "profile"],
    ["contractVersion", "1"],
  ])("fails a request that carries %s %j with REQ_SCHEMA `not` at the root, and nothing else", (member, value) => {
    const schemas = createSchemaSet(requestSchemaJson(), responseSchemaJson());
    const request = withValue(validFixture("resolve-request-hospital.json"), `/${member}`, value);
    expect(ruleKeywordPaths(checkRequest(schemas, request))).toEqual([["REQ_SCHEMA", "not", ""]]);
  });

  it.each([
    ["operation", "resolve"],
    ["operation", "revalidate"],
    ["operation", "profile"],
    ["contractVersion", "1"],
  ])("fails a response that carries %s %j with RESP_SCHEMA `not` at the root, and nothing else", (member, value) => {
    const schemas = createSchemaSet(requestSchemaJson(), responseSchemaJson());
    const response = withValue(validFixture("resolve-response-hospital.json"), `/${member}`, value);
    expect(ruleKeywordPaths(checkResponseSchema(schemas, response))).toEqual([["RESP_SCHEMA", "not", ""]]);
  });

  it("keeps the request and response schemas apart: a response is not a valid request, nor the reverse", () => {
    const schemas = createSchemaSet(requestSchemaJson(), responseSchemaJson());
    expect(checkRequest(schemas, validFixture("resolve-response-hospital.json")).ok).toBe(false);
    expect(checkResponseSchema(schemas, validFixture("resolve-request-hospital.json")).ok).toBe(false);
  });

  it.each([
    ["request", "http://json-schema.org/draft-07/schema#"],
    ["request", "https://json-schema.org/draft/2019-09/schema"],
    ["response", "http://json-schema.org/draft-07/schema#"],
    ["response", "https://json-schema.org/draft/2019-09/schema"],
  ])("refuses a %s schema whose $schema is %s, not Draft 2020-12", (which, metaSchema) => {
    expect(() => createSchemaSet(requestSchemaJson(), responseSchemaJson())).not.toThrow();
    const request = which === "request" ? withValue(requestSchemaJson(), "/$schema", metaSchema) : requestSchemaJson();
    const response =
      which === "response" ? withValue(responseSchemaJson(), "/$schema", metaSchema) : responseSchemaJson();
    expect(() => createSchemaSet(request, response)).toThrow();
  });

  it.each(["request", "response"])("refuses a %s schema with no $schema", (which) => {
    expect(() => createSchemaSet(requestSchemaJson(), responseSchemaJson())).not.toThrow();
    const request = which === "request" ? without(requestSchemaJson(), "/$schema") : requestSchemaJson();
    const response = which === "response" ? without(responseSchemaJson(), "/$schema") : responseSchemaJson();
    expect(() => createSchemaSet(request, response)).toThrow();
  });

  it("keeps Ajv's default strict mode: a schema with an unknown keyword does not compile", () => {
    expect(() => createSchemaSet(requestSchemaJson(), responseSchemaJson())).not.toThrow();
    const response = withValue(responseSchemaJson(), "/notAJsonSchemaKeyword", true);
    expect(() => createSchemaSet(requestSchemaJson(), response)).toThrow();
  });

  it("refuses a schema that does not compile", () => {
    expect(() => createSchemaSet(requestSchemaJson(), responseSchemaJson())).not.toThrow();
    const request = withValue(requestSchemaJson(), "/type", "not-a-json-type");
    expect(() => createSchemaSet(request, responseSchemaJson())).toThrow();
  });

  it("checks string formats: a kpVersion generatedAt that is not a date-time fails RESP_SCHEMA `format`", () => {
    const schemas = createSchemaSet(requestSchemaJson(), responseSchemaJson());
    const response = withValue(validFixture("resolve-response-hospital.json"), "/kpVersion/generatedAt", "yesterday");
    const result = checkResponseSchema(schemas, response);
    expect(result.ok).toBe(false);
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_SCHEMA", keyword: "format", path: "/kpVersion/generatedAt" }),
    );
  });

  // The node definition refers to itself through contains, so the schema checks a node at any depth.
  // The nested box-migration response puts svc-5 and svc-3 three levels deep.
  it("evaluates the recursive node definition: a node three levels deep with no resourceId fails RESP_SCHEMA", () => {
    const schemas = createSchemaSet(requestSchemaJson(), responseSchemaJson());
    const deep = "/knowledge/resources/0/contains/0/contains/1";
    const response = without(nestedBoxMigrationResolvePair().response, `${deep}/resourceId`);
    const result = checkResponseSchema(schemas, response);
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_SCHEMA", keyword: "required", path: `${deep}/resourceId` }),
    );
  });

  it("evaluates the recursive node definition: an sla value three levels deep that is text fails RESP_SCHEMA", () => {
    const schemas = createSchemaSet(requestSchemaJson(), responseSchemaJson());
    const pointer = "/knowledge/resources/1/contains/0/contains/0/sla/minLinkSpeedMbps";
    const response = withValue(nestedBoxMigrationResolvePair().response, pointer, "1000");
    const result = checkResponseSchema(schemas, response);
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_SCHEMA", keyword: "type", path: pointer }),
    );
  });

  // Issue #1013: contract section 4 (the issues[] row) and section 5 name six generic issue codes. The
  // two descriptions that list them say so; the schema still takes any issue code that is text.
  it.each([
    ["issues", "/properties/issues/description"],
    ["issue code", "/$defs/issue/properties/code/description"],
  ])("lists the six generic issue codes in its %s description", (_label, pointer) => {
    const description = valueAt(responseSchemaJson(), pointer);
    expect(typeof description).toBe("string");
    for (const code of [
      "stale",
      "truncated",
      "unsupported-knowledge",
      "part-unavailable",
      "kp-failed",
      "still-resolving",
    ]) {
      expect(description, code).toContain(code);
    }
  });

  it.each(["kp-failed", "still-resolving", "vendor-maintenance-note"])(
    "accepts the issue code %s on an unavailable answer: the code is text, not a closed list",
    (code) => {
      const schemas = createSchemaSet(requestSchemaJson(), responseSchemaJson());
      const response = withValue(
        without(without(validFixture("resolve-response-hospital.json"), "/knowledge"), "/kpVersion"),
        "/status",
        "unavailable",
      );
      expect(checkResponseSchema(schemas, withValue(response, "/issues", [{ code, severity: "error" }]))).toEqual(OK);
    },
  );

  it.each([
    ["an empty code", ""],
    ["a code of 257 characters", "k".repeat(257)],
    ["a code that is not text", 7],
  ])("rejects an issue with %s", (_label, code) => {
    const schemas = createSchemaSet(requestSchemaJson(), responseSchemaJson());
    const response = withValue(validFixture("resolve-response-hospital.json"), "/issues", [
      { code, severity: "error" },
    ]);
    expect(checkResponseSchema(schemas, response).violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_SCHEMA", path: "/issues/0/code" }),
    );
  });
});

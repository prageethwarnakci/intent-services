// checkRequest: REQ_SCHEMA, REQ_MAJOR_VERSION and REQ_CONTEXT_SIZE_LIMIT.
// REQ_SCHEMA backing: contract section 3 (Versioning) and section 4; the v1 ResolveRequest schema.
// REQ_MAJOR_VERSION backing: contract section 2 (the major is the number before the first dot of
// the version) and section 3 (Outcomes: such a request is a malformed request, 400); II-AC-022.
// REQ_CONTEXT_SIZE_LIMIT backing: contract section 4 (Rules for the context: at most 64 KiB, 65,536
// bytes, as compact UTF-8 JSON); II-AC-061. Issue #975. The boundary fixtures: issue #986.
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { beforeAll, describe, expect, it } from "vitest";
import { checkRequest } from "../../src/request.ts";
import type { SchemaSet } from "../../src/types.ts";
import { loadSchemaSet } from "../../src/schemas.ts";
import { valueAt, withValue, withValues, without } from "../cases/json.ts";
import {
  type JsonObject,
  deepFreeze,
  invalidFixture,
  listFixtures,
  loadExpectedFailures,
  repoExamplesDir,
  repoSchemasDir,
  validFixture,
} from "../cases/repo.ts";

const validRequests = listFixtures(repoExamplesDir, "valid").filter((name) => name.includes("-request-"));
const invalidRequests = listFixtures(repoExamplesDir, "invalid").filter((name) => name.includes("-request-"));
const expected = loadExpectedFailures();

let schemas: SchemaSet;
beforeAll(async () => {
  schemas = await loadSchemaSet(repoSchemasDir);
});

function rulesAndPaths(result: { violations: readonly { rule: string; path: string }[] }): [string, string][] {
  return result.violations.map((violation) => [violation.rule, violation.path]);
}

describe("checkRequest: REQ_SCHEMA (contract §3 Versioning, §4; ResolveRequest schema)", () => {
  it("has request fixtures to check", () => {
    expect(validRequests.length).toBeGreaterThan(0);
    expect(invalidRequests.length).toBeGreaterThan(0);
  });

  it.each(validRequests)("passes the valid fixture %s", (name) => {
    expect(checkRequest(schemas, validFixture(name))).toEqual({ ok: true, violations: [] });
  });

  const requestExpectations = Object.entries(expected).filter(([name]) => invalidRequests.includes(name));
  const schemaRequests = requestExpectations
    .filter(([, failure]) => failure.rule === "REQ_SCHEMA")
    .map(([name]) => name);

  it("has schema-level invalid request fixtures, and only REQ_SCHEMA, REQ_MAJOR_VERSION or REQ_CONTEXT_SIZE_LIMIT expectations", () => {
    expect(schemaRequests.length).toBeGreaterThan(0);
    expect(requestExpectations.map(([name]) => name).sort()).toEqual(invalidRequests);
    for (const [name, failure] of requestExpectations) {
      expect(["REQ_SCHEMA", "REQ_MAJOR_VERSION", "REQ_CONTEXT_SIZE_LIMIT"], name).toContain(failure.rule);
    }
  });

  it.each(schemaRequests)("fails the invalid fixture %s with REQ_SCHEMA at its expected keyword and path", (name) => {
    const result = checkRequest(schemas, invalidFixture(name));
    expect(result.ok).toBe(false);
    expect(result.violations).toContainEqual(expect.objectContaining(expected[name]));
    for (const violation of result.violations) {
      expect(violation.rule).toBe("REQ_SCHEMA");
      expect(typeof violation.keyword).toBe("string");
    }
  });

  it.each(["purpose", "knowledgeRequired", "freshness", "limits"])(
    "has a resolve request fixture missing only %s, failing REQ_SCHEMA required at its path",
    (member) => {
      const found = requestExpectations.find(
        ([fixture, failure]) => fixture.startsWith("resolve-request-") && failure.path === `/${member}`,
      );
      expect(found, member).toBeDefined();
      expect(found?.[1]).toEqual({ rule: "REQ_SCHEMA", keyword: "required", path: `/${member}` });
    },
  );

  it("reports one violation per Ajv error, with its keyword, ordered by path", () => {
    // Two string members break `type` twice. The request schema has no operation branch, so no
    // `if` is reported at the root.
    const twoStrings = withValue(
      invalidFixture("resolve-request-member-as-string.json"),
      "/scope/entities/0/members/1",
      "box-2",
    );
    const result = checkRequest(schemas, twoStrings);
    expect(result.violations.map((violation) => [violation.rule, violation.keyword, violation.path])).toEqual([
      ["REQ_SCHEMA", "type", "/scope/entities/0/members/0"],
      ["REQ_SCHEMA", "type", "/scope/entities/0/members/1"],
    ]);
  });

  it("points a `required` violation at the missing member: no limits fails at /limits", () => {
    const result = checkRequest(schemas, without(validFixture("resolve-request-hospital.json"), "/limits"));
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "REQ_SCHEMA", keyword: "required", path: "/limits" }),
    );
  });

  it.each([
    ["null", null],
    ["a string", "resolve"],
    ["an array", []],
  ])("fails %s at the root without throwing", (_label, body) => {
    const result = checkRequest(schemas, body);
    expect(result.ok).toBe(false);
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "REQ_SCHEMA", keyword: "type", path: "" }),
    );
  });

  it("allows unknown members, so changes within v1 stay additive", () => {
    const request = withValue(validFixture("resolve-request-hospital.json"), "/futureField", { any: "value" });
    expect(checkRequest(schemas, request)).toEqual({ ok: true, violations: [] });
  });
});

describe("checkRequest: context or scope (contract §3 Versioning, §4; ResolveRequest schema)", () => {
  function contextOnly(): JsonObject {
    return validFixture("resolve-request-box-migration-context.json");
  }

  function scopeOnly(): JsonObject {
    return validFixture("resolve-request-box-migration.json");
  }

  it("passes a request with context and no scope", () => {
    expect(valueAt(contextOnly(), "/scope")).toBeUndefined();
    expect(checkRequest(schemas, contextOnly())).toEqual({ ok: true, violations: [] });
  });

  it("passes a request with context and scope.entities", () => {
    const request = validFixture("resolve-request-hospital-context.json");
    expect(valueAt(request, "/scope/entities/0/kind")).toBe("location");
    expect(checkRequest(schemas, request)).toEqual({ ok: true, violations: [] });
  });

  it("fails a request with neither context nor scope with REQ_SCHEMA anyOf at the root", () => {
    const result = checkRequest(schemas, without(scopeOnly(), "/scope"));
    expect(result.ok).toBe(false);
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "REQ_SCHEMA", keyword: "anyOf", path: "" }),
    );
    expect(expected["resolve-request-missing-context-and-scope.json"]).toEqual({
      rule: "REQ_SCHEMA",
      keyword: "anyOf",
      path: "",
    });
  });

  it.each([
    ["no entities", {}, "required"],
    ["an empty entities", { entities: [] }, "minItems"],
  ])("fails a scope with %s beside a context, with REQ_SCHEMA %s at /scope/entities", (_label, scope, keyword) => {
    const result = checkRequest(schemas, withValue(contextOnly(), "/scope", scope));
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "REQ_SCHEMA", keyword, path: "/scope/entities" }),
    );
  });

  it.each([
    ["a string", "legacy"],
    ["null", null],
    ["an array", [{ boxPairs: [["box-1", "box-2"]] }]],
    ["a number", 1],
  ])("fails a context that is %s with REQ_SCHEMA type at /context, with or without scope", (_label, context) => {
    for (const request of [scopeOnly(), contextOnly()]) {
      const result = checkRequest(schemas, withValue(request, "/context", context));
      expect(result.violations).toContainEqual(
        expect.objectContaining({ rule: "REQ_SCHEMA", keyword: "type", path: "/context" }),
      );
    }
  });

  it("passes the context-not-object fixture once its context is removed: the expected change of v1", () => {
    const fixture = invalidFixture("resolve-request-context-not-object.json");
    expect(valueAt(fixture, "/context")).toBe("legacy");
    expect(checkRequest(schemas, without(fixture, "/context"))).toEqual({ ok: true, violations: [] });
  });
});

describe("checkRequest: REQ_CONTEXT_SIZE_LIMIT (contract §4 Rules for the context; II-AC-061)", () => {
  /** The context-only request with `note` added to its context. */
  function withNote(note: string): JsonObject {
    return withValue(validFixture("resolve-request-box-migration-context.json"), "/context/note", note);
  }

  /** The bytes of `value` as compact UTF-8 JSON, counted here apart from the harness. */
  function compactBytes(value: unknown): number {
    return new TextEncoder().encode(JSON.stringify(value)).length;
  }

  /** The context-only request with an ASCII note that makes its context exactly `bytes` bytes. */
  function contextOf(bytes: number): JsonObject {
    const room = bytes - compactBytes(valueAt(withNote(""), "/context"));
    return withNote("x".repeat(room));
  }

  it("passes a context of exactly 65,536 bytes", () => {
    const request = contextOf(65_536);
    expect(compactBytes(valueAt(request, "/context"))).toBe(65_536);
    expect(checkRequest(schemas, request)).toEqual({ ok: true, violations: [] });
  });

  it("fails a context of 65,537 bytes with REQ_CONTEXT_SIZE_LIMIT at /context, with no Ajv keyword", () => {
    const result = checkRequest(schemas, contextOf(65_537));
    expect(rulesAndPaths(result)).toEqual([["REQ_CONTEXT_SIZE_LIMIT", "/context"]]);
    expect(result.violations[0].keyword).toBeUndefined();
  });

  it("counts UTF-8 bytes, not characters: 32,768 two-byte characters are over the limit", () => {
    const request = withNote("é".repeat(32_768));
    expect(JSON.stringify(valueAt(request, "/context")).length).toBeLessThan(65_536);
    expect(rulesAndPaths(checkRequest(schemas, request))).toEqual([["REQ_CONTEXT_SIZE_LIMIT", "/context"]]);
  });

  it("measures the compact form: a context at the limit passes though its indented form is larger", () => {
    const request = contextOf(65_536);
    expect(JSON.stringify(valueAt(request, "/context"), null, 2).length).toBeGreaterThan(65_536);
    expect(checkRequest(schemas, request).ok).toBe(true);
  });

  it.each([
    [65_536, true],
    [65_537, false],
  ])("measures %i bytes whatever the order of the context's members", (bytes, ok) => {
    const request = contextOf(bytes);
    const context = valueAt(request, "/context") as JsonObject;
    const reordered = Object.fromEntries(Object.entries(context).reverse());
    expect(Object.keys(reordered)).not.toEqual(Object.keys(context));
    expect(compactBytes(reordered)).toBe(bytes);
    expect(checkRequest(schemas, withValue(request, "/context", reordered)).ok).toBe(ok);
  });

  it("is checked only when the schema passes: a 70,000-byte string context reports REQ_SCHEMA type only", () => {
    const request = withValue(
      validFixture("resolve-request-box-migration-context.json"),
      "/context",
      "x".repeat(70_000),
    );
    const result = checkRequest(schemas, request);
    expect(result.violations.map((violation) => [violation.rule, violation.keyword, violation.path])).toEqual([
      ["REQ_SCHEMA", "type", "/context"],
    ]);
  });

  it("reports the size rule beside REQ_MAJOR_VERSION when both apply", () => {
    const request = withValue(contextOf(65_537), "/intentSpecification/major", 2);
    expect(rulesAndPaths(checkRequest(schemas, request))).toEqual([
      ["REQ_MAJOR_VERSION", "/intentSpecification/major"],
      ["REQ_CONTEXT_SIZE_LIMIT", "/context"],
    ]);
  });

  it("fails the over-size fixture, whose context is 65,537 bytes, with its expected entry", () => {
    const fixture = invalidFixture("resolve-request-context-over-size-limit.json");
    expect(compactBytes(valueAt(fixture, "/context"))).toBe(65_537);
    expect(expected["resolve-request-context-over-size-limit.json"]).toEqual({
      rule: "REQ_CONTEXT_SIZE_LIMIT",
      path: "/context",
    });
    expect(rulesAndPaths(checkRequest(schemas, fixture))).toEqual([["REQ_CONTEXT_SIZE_LIMIT", "/context"]]);
  });

  it("never puts the context in the violation message", () => {
    const marker = "MARKER-CONTEXT-VALUE-4417";
    const result = checkRequest(schemas, withNote(marker + "x".repeat(65_536)));
    expect(result.violations).toHaveLength(1);
    expect(result.violations[0].message).not.toContain(marker);
  });
});

/** The UTF-8 bytes of one string or member name, quotes included, written as contract section 4 says. */
function stringBytes(text: string): number {
  let bytes = 2;
  for (const character of text) {
    const code = character.codePointAt(0) ?? 0;
    if (character === '"' || character === "\\") bytes += 2;
    else if ([0x08, 0x09, 0x0a, 0x0c, 0x0d].includes(code)) bytes += 2;
    else if (code < 0x20 || (code >= 0xd800 && code <= 0xdfff)) bytes += 6;
    else if (code < 0x80) bytes += 1;
    else if (code < 0x800) bytes += 2;
    else if (code < 0x10000) bytes += 3;
    else bytes += 4;
  }
  return bytes;
}

/**
 * The UTF-8 bytes of a parsed value written with no whitespace by the rule of contract section 4, made
 * apart from the harness: it never calls JSON.stringify. A number is written as ECMAScript writes it
 * (String), which is the form RFC 8785 cites; a number beyond a double counts as null.
 */
function contractBytes(value: unknown): number {
  if (value === null) return 4;
  if (typeof value === "boolean") return value ? 4 : 5;
  if (typeof value === "number") return Number.isFinite(value) ? String(value).length : 4;
  if (typeof value === "string") return stringBytes(value);
  if (Array.isArray(value)) {
    const items = value as unknown[];
    return 2 + items.reduce<number>((sum, item) => sum + contractBytes(item), 0) + Math.max(0, items.length - 1);
  }
  const members = Object.entries(value as Record<string, unknown>);
  const written = members.reduce((sum, [name, item]) => sum + stringBytes(name) + 1 + contractBytes(item), 0);
  return 2 + written + Math.max(0, members.length - 1);
}

describe("contractBytes, the count the boundary tests use (contract §4 Rules for the context)", () => {
  const parsed = (text: string): unknown => JSON.parse(text);

  it.each([
    ["a newline, written as \\n", "\n", 4],
    ["U+0001, written as \\u0001", "\u0001", 8],
    ['a quote, written as \\"', '"', 4],
    ["a backslash, written as two", "\\", 4],
    ["a lone surrogate, written as \\ud800", "\ud800", 8],
    ["é, as itself", "é", 4],
    ["U+4E16, as itself", "世", 5],
    ["U+20000, as itself", "\u{20000}", 6],
    ["1.0, which counts as 1", parsed("1.0"), 1],
    ["1E2, which counts as 100", parsed("1E2"), 3],
    ["1E21, which counts as 1e+21", parsed("1E21"), 5],
    ["-0, which counts as 0", parsed("-0"), 1],
    ["1e999, beyond a double, which counts as null", parsed("1e999"), 4],
    ["a member name that repeats, which counts once", parsed('{"a":1,"a":22}'), 8],
    ["an object and an array with no whitespace", { a: [1, true, null, false] }, 25],
  ])("counts %s", (_label, value, bytes) => {
    expect(contractBytes(value)).toBe(bytes);
  });
});

describe("checkRequest: the boundary fixtures of the context size limit (contract §4; II-AC-061; issue #986)", () => {
  const ASCII_AT_LIMIT = "resolve-request-context-at-size-limit.json";
  const MULTIBYTE_AT_LIMIT = "resolve-request-context-at-size-limit-multibyte.json";
  const ESCAPES_AT_LIMIT = "resolve-request-context-at-size-limit-escapes-and-numbers.json";
  const MULTIBYTE_OVER_LIMIT = "resolve-request-context-over-size-limit-multibyte.json";
  const ESCAPES_OVER_LIMIT = "resolve-request-context-over-size-limit-escapes-and-numbers.json";
  const WINDOW = "/context/preferences/preferredExecutionWindow";
  const SIZE_FAILURE = { rule: "REQ_CONTEXT_SIZE_LIMIT", path: "/context" };

  function fixtureText(set: "valid" | "invalid", name: string): string {
    return readFileSync(join(repoExamplesDir, set, name), "utf8");
  }

  function paddingOf(request: JsonObject): string {
    return valueAt(request, WINDOW) as string;
  }

  /** Every backslash escape of a file's text, a backslash that is itself escaped counting as one. */
  function escapesIn(text: string): string[] {
    const found: string[] = [];
    for (let index = 0; index < text.length; index += 1) {
      if (text.charAt(index) !== "\\") continue;
      const length = text.charAt(index + 1) === "u" ? 6 : 2;
      found.push(text.slice(index, index + length));
      index += length - 1;
    }
    return found;
  }

  /** The unicode escapes of a file's text, written `\u` and four digits. */
  function unicodeEscapesIn(text: string): string[] {
    return escapesIn(text).filter((escape) => escape.startsWith("\\u"));
  }

  /** The control characters in a file's text, apart from the line feeds that end its lines. */
  function rawControlCharactersIn(text: string): number[] {
    return [...text].map((character) => character.charCodeAt(0)).filter((code) => code < 0x20 && code !== 0x0a);
  }

  function countOf(text: string, character: string): number {
    return [...text].filter((each) => each === character).length;
  }

  function expectNoByteOrderMark(text: string): void {
    expect(text.charCodeAt(0)).not.toBe(0xfeff);
  }

  it("passes the ASCII request on the limit: its context is 65,536 bytes", () => {
    const request = validFixture(ASCII_AT_LIMIT);
    const text = fixtureText("valid", ASCII_AT_LIMIT);
    expect(contractBytes(valueAt(request, "/context"))).toBe(65_536);
    expect(paddingOf(request)).toBe("x".repeat(65_303));
    expect(unicodeEscapesIn(text)).toEqual([]);
    expectNoByteOrderMark(text);
    expect(checkRequest(schemas, request)).toEqual({ ok: true, violations: [] });
  });

  it("passes the multi-byte request on the limit: 65,536 bytes, with a character of each UTF-8 length", () => {
    const request = validFixture(MULTIBYTE_AT_LIMIT);
    const padding = paddingOf(request);
    const text = fixtureText("valid", MULTIBYTE_AT_LIMIT);
    expect(contractBytes(valueAt(request, "/context"))).toBe(65_536);
    expect([...padding]).toHaveLength(32_650);
    expect(contractBytes(padding) - 2).toBeGreaterThan([...padding].length);
    expect(countOf(padding, "\u{20000}")).toBe(1);
    expect(countOf(padding, "世")).toBe(1);
    expect(countOf(padding, "é")).toBe(32_648);
    expect(unicodeEscapesIn(text)).toEqual([]);
    expectNoByteOrderMark(text);
    expect(checkRequest(schemas, request)).toEqual({ ok: true, violations: [] });
  });

  it("passes the escapes-and-numbers request on the limit: 65,536 bytes, escapes and numbers as written", () => {
    const request = validFixture(ESCAPES_AT_LIMIT);
    const text = fixtureText("valid", ESCAPES_AT_LIMIT);
    expect(contractBytes(valueAt(request, "/context"))).toBe(65_536);
    expect(paddingOf(request)).toBe("\b\f\n\r\t\u0001" + "x".repeat(65_251));
    expect(text).toContain("\\b\\f\\n\\r\\t\\u0001");
    expect(unicodeEscapesIn(text)).toEqual(["\\u0001"]);
    expect(rawControlCharactersIn(text)).toEqual([]);
    expect(text).toMatch(/"retryDelayHours": 1\.0[,\n]/);
    expect(text).toMatch(/"batchSize": 1E2[,\n]/);
    expect(valueAt(request, "/context/preferences/retryDelayHours")).toBe(1);
    expect(valueAt(request, "/context/preferences/batchSize")).toBe(100);
    expectNoByteOrderMark(text);
    expect(checkRequest(schemas, request)).toEqual({ ok: true, violations: [] });
  });

  it("fails the multi-byte request one byte over: 65,537 bytes, the same characters as the one on the limit", () => {
    expect(expected[MULTIBYTE_OVER_LIMIT]).toEqual(SIZE_FAILURE);
    const request = invalidFixture(MULTIBYTE_OVER_LIMIT);
    const padding = paddingOf(request);
    const text = fixtureText("invalid", MULTIBYTE_OVER_LIMIT);
    expect(contractBytes(valueAt(request, "/context"))).toBe(65_537);
    expect([...padding]).toHaveLength([...paddingOf(validFixture(MULTIBYTE_AT_LIMIT))].length);
    expect(countOf(padding, "\u{20000}")).toBe(1);
    expect(countOf(padding, "世")).toBe(2);
    expect(countOf(padding, "é")).toBe(32_647);
    expect(unicodeEscapesIn(text)).toEqual([]);
    expectNoByteOrderMark(text);
    const result = checkRequest(schemas, request);
    expect(rulesAndPaths(result)).toEqual([["REQ_CONTEXT_SIZE_LIMIT", "/context"]]);
    expect(result.violations[0].keyword).toBeUndefined();
  });

  it("fails the escapes-and-numbers request one byte over: 65,537 bytes, one more x than the one on the limit", () => {
    expect(expected[ESCAPES_OVER_LIMIT]).toEqual(SIZE_FAILURE);
    const request = invalidFixture(ESCAPES_OVER_LIMIT);
    const onTheLimit = validFixture(ESCAPES_AT_LIMIT);
    const text = fixtureText("invalid", ESCAPES_OVER_LIMIT);
    expect(contractBytes(valueAt(request, "/context"))).toBe(65_537);
    expect(paddingOf(request)).toBe(paddingOf(onTheLimit) + "x");
    const withLimitPadding = withValue(request, WINDOW, paddingOf(onTheLimit));
    expect(without(withLimitPadding, "/$comment")).toEqual(without(onTheLimit, "/$comment"));
    expect(text).toContain("\\b\\f\\n\\r\\t\\u0001");
    expect(unicodeEscapesIn(text)).toEqual(["\\u0001"]);
    expect(rawControlCharactersIn(text)).toEqual([]);
    expect(text).toMatch(/"retryDelayHours": 1\.0[,\n]/);
    expect(text).toMatch(/"batchSize": 1E2[,\n]/);
    expectNoByteOrderMark(text);
    const result = checkRequest(schemas, request);
    expect(rulesAndPaths(result)).toEqual([["REQ_CONTEXT_SIZE_LIMIT", "/context"]]);
    expect(result.violations[0].keyword).toBeUndefined();
  });
});

describe("checkRequest: REQ_MAJOR_VERSION (contract §2, §3 Outcomes; II-AC-022)", () => {
  it("fails the major-version-mismatch fixture, which passes its schema, with REQ_MAJOR_VERSION only", () => {
    const result = checkRequest(schemas, invalidFixture("resolve-request-major-version-mismatch.json"));
    expect(rulesAndPaths(result)).toEqual([["REQ_MAJOR_VERSION", "/intentSpecification/major"]]);
  });

  function request(version: string, major: number): unknown {
    return withValues(validFixture("resolve-request-hospital.json"), {
      "/intentSpecification/version": version,
      "/intentSpecification/major": major,
    });
  }

  it("passes major 1 with version 1.20", () => {
    expect(checkRequest(schemas, request("1.20", 1))).toEqual({ ok: true, violations: [] });
  });

  it("fails major 2 with version 1.20, at /intentSpecification/major, with no Ajv keyword", () => {
    const result = checkRequest(schemas, request("1.20", 2));
    expect(result.ok).toBe(false);
    expect(rulesAndPaths(result)).toEqual([["REQ_MAJOR_VERSION", "/intentSpecification/major"]]);
    expect(result.violations[0].keyword).toBeUndefined();
  });

  it("fails major 1 with version 10.1: the major is the whole number before the first dot", () => {
    expect(rulesAndPaths(checkRequest(schemas, request("10.1", 1)))).toEqual([
      ["REQ_MAJOR_VERSION", "/intentSpecification/major"],
    ]);
  });

  it("passes major 10 with version 10.1", () => {
    expect(checkRequest(schemas, request("10.1", 10))).toEqual({ ok: true, violations: [] });
  });

  it("is checked only when the schema passes: major 0 with version 1.20 reports REQ_SCHEMA only", () => {
    const result = checkRequest(schemas, request("1.20", 0));
    expect(result.ok).toBe(false);
    expect(result.violations.map((violation) => violation.rule)).not.toContain("REQ_MAJOR_VERSION");
    expect(result.violations).toContainEqual(
      expect.objectContaining({ rule: "REQ_SCHEMA", keyword: "minimum", path: "/intentSpecification/major" }),
    );
  });

  it.each(["resolve-request-hospital.json", "resolve-request-box-migration.json"])(
    "applies to every request: %s with major 2 and its major-1 version fails",
    (name) => {
      const body = withValue(validFixture(name), "/intentSpecification/major", 2);
      expect(rulesAndPaths(checkRequest(schemas, body))).toEqual([["REQ_MAJOR_VERSION", "/intentSpecification/major"]]);
    },
  );
});

describe("checkRequest result (design: pure checkers)", () => {
  it("is ok if and only if there are no violations", () => {
    const good = checkRequest(schemas, validFixture("resolve-request-hospital.json"));
    const bad = checkRequest(schemas, invalidFixture("resolve-request-missing-limits.json"));
    expect(good.ok).toBe(good.violations.length === 0);
    expect(bad.ok).toBe(bad.violations.length === 0);
    expect(bad.ok).toBe(false);
  });

  it("does not mutate its input", () => {
    const body = deepFreeze(invalidFixture("resolve-request-member-as-string.json"));
    expect(() => checkRequest(schemas, body)).not.toThrow();
    expect(body).toEqual(invalidFixture("resolve-request-member-as-string.json"));
  });

  it("never puts the body in a violation message", () => {
    const marker = "MARKER-BODY-VALUE-7731";
    const body = withValues(validFixture("resolve-request-hospital.json"), {
      "/scope/entities/0/term": marker,
      "/intentSpecification/major": 2,
    });
    const broken = without(body, "/limits");
    for (const input of [body, broken]) {
      const result = checkRequest(schemas, input);
      expect(result.violations.length).toBeGreaterThan(0);
      for (const violation of result.violations) {
        expect(typeof violation.message).toBe("string");
        expect(violation.message.length).toBeGreaterThan(0);
        expect(violation.message).not.toContain(marker);
      }
    }
  });
});

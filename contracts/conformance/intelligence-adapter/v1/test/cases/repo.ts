// Test-only access to the repository's v1 schemas and fixtures. Every read parses the file again,
// so a test always works on its own copy and never changes a file under contracts/.
import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

export const packageDir = fileURLToPath(new URL("../../", import.meta.url));
const contractsDir = fileURLToPath(new URL("../../../../../", import.meta.url));

export const repoSchemasDir = join(contractsDir, "schemas", "intelligence-adapter", "v1");
export const repoExamplesDir = join(contractsDir, "examples", "intelligence-adapter", "v1");
export const cliPath = join(packageDir, "src", "cli.ts");

export type JsonObject = Record<string, unknown>;

/**
 * The directories the fixture test runs on. They default to the repository's v1 copies;
 * CONFORMANCE_SCHEMAS and CONFORMANCE_EXAMPLES point the same test at another copy, such as the
 * published one.
 */
export function fixtureRunDirs(): { schemasDir: string; examplesDir: string } {
  return {
    schemasDir: process.env.CONFORMANCE_SCHEMAS ?? repoSchemasDir,
    examplesDir: process.env.CONFORMANCE_EXAMPLES ?? repoExamplesDir,
  };
}

export function readJson(path: string): unknown {
  return JSON.parse(readFileSync(path, "utf8"));
}

export function validFixture(name: string): JsonObject {
  return readJson(join(repoExamplesDir, "valid", name)) as JsonObject;
}

export function invalidFixture(name: string): JsonObject {
  return readJson(join(repoExamplesDir, "invalid", name)) as JsonObject;
}

export function requestSchemaJson(): JsonObject {
  return readJson(join(repoSchemasDir, "resolve-request.schema.json")) as JsonObject;
}

export function responseSchemaJson(): JsonObject {
  return readJson(join(repoSchemasDir, "resolve-response.schema.json")) as JsonObject;
}

/** The `.json` file names of one fixture set, sorted. */
export function listFixtures(examplesDir: string, set: "valid" | "invalid"): string[] {
  return readdirSync(join(examplesDir, set))
    .filter((name) => name.endsWith(".json"))
    .sort();
}

export interface ExpectedFailure {
  readonly rule: string;
  readonly keyword?: string;
  readonly path: string;
}

export function loadExpectedFailures(): Record<string, ExpectedFailure> {
  return readJson(join(packageDir, "expected-failures.json")) as Record<string, ExpectedFailure>;
}

/**
 * The test's own reading of the fixture naming rule: `resolve-<kind>-<case>.json`. The call has no
 * operation, so every fixture name starts with `resolve-` and the name gives a kind and a case only.
 */
export function parseName(name: string): { kind: "request" | "response"; case: string } | undefined {
  const match = /^resolve-(request|response)-([a-z0-9]+(?:-[a-z0-9]+)*)\.json$/.exec(name);
  if (match === null) return undefined;
  return { kind: match[1] as "request" | "response", case: match[2] };
}

/** The request a response fixture pairs with: the longest request case that is a prefix of the response's case. */
export function pairedRequestName(responseName: string, requestNames: readonly string[]): string | undefined {
  const response = parseName(responseName);
  if (response === undefined) return undefined;
  let best: { name: string; length: number } | undefined;
  for (const name of requestNames) {
    const request = parseName(name);
    if (request === undefined || request.kind !== "request") continue;
    if (!response.case.startsWith(request.case)) continue;
    if (best === undefined || request.case.length > best.length) best = { name, length: request.case.length };
  }
  return best?.name;
}

/** Freezes a value and everything inside it, so a checker that mutates its input throws. */
export function deepFreeze<T>(value: T): T {
  if (value !== null && typeof value === "object") {
    for (const child of Object.values(value)) deepFreeze(child);
    Object.freeze(value);
  }
  return value;
}

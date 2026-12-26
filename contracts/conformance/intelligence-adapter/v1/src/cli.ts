// The conformance CLI: npm run conformance -- --schemas <dir> --examples <dir> [--format text|json].
// It takes every location by argument, so the same harness runs on any copy of the v1 schemas and
// fixtures, such as a published one. Exit 0: every fixture behaved as expected. Exit 1: at least
// one did not. Exit 2: a usage or input error, including a JSON file over the input limits or a
// fixture entry that is not a regular file. Output names files, rules and paths only, never a
// fixture body, and escapes control characters in what it prints as text.
import { lstat, readdir, stat } from "node:fs/promises";
import { join } from "node:path";
import { parseArgs } from "node:util";
import { JsonFileError, readJsonFile } from "./files.ts";
import { type ExpectedFailure, type Fixture, type FixtureResult, runFixtures } from "./fixtures.ts";
import { escapeControls, member } from "./json.ts";
import { loadSchemaSet } from "./schemas.ts";
import type { SchemaSet, Violation } from "./types.ts";

export interface CliOutcome {
  readonly exitCode: 0 | 1 | 2;
  readonly stdout: string;
  readonly stderr: string;
}

const USAGE = "Usage: npm run conformance -- --schemas <dir> --examples <dir> [--format text|json]";

/** The one expected-failure list of this harness, resolved relative to this module. */
const EXPECTED_FAILURES = new URL("../expected-failures.json", import.meta.url);

/** A usage or input problem: the CLI exits 2. */
class InputError extends Error {}

interface Options {
  readonly schemas: string;
  readonly examples: string;
  readonly format: "text" | "json";
}

function parsedValues(argv: readonly string[]): { schemas?: string; examples?: string; format?: string } {
  try {
    return parseArgs({
      args: [...argv],
      options: {
        schemas: { type: "string" },
        examples: { type: "string" },
        format: { type: "string", default: "text" },
      },
      strict: true,
      allowPositionals: false,
    }).values;
  } catch (error) {
    throw new InputError(messageOf(error));
  }
}

function parseOptions(argv: readonly string[]): Options {
  const { schemas, examples, format } = parsedValues(argv);
  if (schemas === undefined) throw new InputError("--schemas <dir> is required");
  if (examples === undefined) throw new InputError("--examples <dir> is required");
  if (format !== "text" && format !== "json") throw new InputError("--format must be text or json");
  return { schemas, examples, format };
}

function messageOf(error: unknown): string {
  if (!(error instanceof Error)) return String(error);
  return error.cause instanceof Error ? `${error.message}: ${error.cause.message}` : error.message;
}

async function requireDirectory(path: string, label: string): Promise<void> {
  // Every directory is the operator's argument, so the harness can run on any copy of the files.
  // eslint-disable-next-line security/detect-non-literal-fs-filename
  const info = await stat(path).catch(() => undefined);
  if (info?.isDirectory() !== true) throw new InputError(`${label} is not a directory: ${path}`);
}

/** Reads one JSON file within the input limits; any failure is an input error. */
async function readJson(path: string | URL, label: string, noFollow = false): Promise<unknown> {
  try {
    return await readJsonFile(path, label, { noFollow });
  } catch (error) {
    throw error instanceof JsonFileError ? new InputError(error.message) : error;
  }
}

/**
 * Every `.json` entry of a fixture set, which must be a regular file: an entry is checked without
 * following links, so no fixture drops out of the run silently. Other entries are ignored.
 */
async function readFixtures(examplesDir: string, set: "valid" | "invalid"): Promise<Fixture[]> {
  const dir = join(examplesDir, set);
  await requireDirectory(dir, `--examples ${set}/`);
  // eslint-disable-next-line security/detect-non-literal-fs-filename
  const names = await readdir(dir).catch((error: unknown) => {
    throw new InputError(`cannot list ${set}/: ${messageOf(error)}`);
  });
  return Promise.all(
    names
      .filter((name) => name.endsWith(".json"))
      .map(async (name) => {
        const label = `${set}/${name}`;
        // eslint-disable-next-line security/detect-non-literal-fs-filename
        const entry = await lstat(join(dir, name)).catch(() => undefined);
        if (entry?.isFile() !== true) throw new InputError(`${label} is not a regular file`);
        return { name, body: await readJson(join(dir, name), label, true) };
      }),
  );
}

function expectedFailure(name: string, value: unknown): ExpectedFailure {
  const rule = member(value, "rule");
  const path = member(value, "path");
  const keyword = member(value, "keyword");
  if (typeof rule !== "string" || typeof path !== "string" || (keyword !== undefined && typeof keyword !== "string")) {
    throw new InputError(`expected-failures.json: the entry for ${name} needs a string rule and path`);
  }
  return typeof keyword === "string" ? { rule, keyword, path } : { rule, path };
}

async function readExpectations(): Promise<Map<string, ExpectedFailure>> {
  const parsed = await readJson(EXPECTED_FAILURES, "expected-failures.json");
  if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new InputError("expected-failures.json is not an object of fixture names");
  }
  return new Map(Object.entries(parsed).map(([name, value]) => [name, expectedFailure(name, value)]));
}

async function loadSchemas(schemasDir: string): Promise<SchemaSet> {
  await requireDirectory(schemasDir, "--schemas");
  try {
    return await loadSchemaSet(schemasDir);
  } catch (error) {
    throw new InputError(messageOf(error));
  }
}

function describeViolation(violation: Violation): string {
  const keyword = violation.keyword === undefined ? "" : ` (${violation.keyword})`;
  return `${violation.rule} at ${JSON.stringify(violation.path)}${keyword}`;
}

function textLine(result: FixtureResult): string {
  if (result.outcome === "PASS") return `PASS ${result.file}`;
  const details = [
    ...(result.problem === undefined ? [] : [result.problem]),
    ...result.violations.map(describeViolation),
  ];
  return `FAIL ${result.file}: ${details.join("; ")}`;
}

/** One printed text line: control characters in names, paths and problems cannot forge output. */
function safeTextLine(result: FixtureResult): string {
  return escapeControls(textLine(result));
}

function render(results: readonly FixtureResult[], format: "text" | "json"): string {
  const passed = results.filter((result) => result.outcome === "PASS").length;
  const failed = results.length - passed;
  if (format === "json") return `${JSON.stringify({ results, summary: { passed, failed } }, null, 2)}\n`;
  const summary = `${String(results.length)} fixtures: ${String(passed)} passed, ${String(failed)} failed`;
  return `${[...results.map(safeTextLine), summary].join("\n")}\n`;
}

/** Runs the CLI on `argv` (the arguments after the script name) and returns what it would print. */
export async function runCli(argv: readonly string[]): Promise<CliOutcome> {
  try {
    const options = parseOptions(argv);
    const schemas = await loadSchemas(options.schemas);
    await requireDirectory(options.examples, "--examples");
    const [valid, invalid, expectations] = await Promise.all([
      readFixtures(options.examples, "valid"),
      readFixtures(options.examples, "invalid"),
      readExpectations(),
    ]);
    const results = runFixtures(schemas, valid, invalid, expectations);
    const exitCode = results.every((result) => result.outcome === "PASS") ? 0 : 1;
    return { exitCode, stdout: render(results, options.format), stderr: "" };
  } catch (error) {
    if (!(error instanceof InputError)) throw error;
    return { exitCode: 2, stdout: "", stderr: `conformance: ${escapeControls(error.message)}\n${USAGE}\n` };
  }
}

if (import.meta.main) {
  const { exitCode, stdout, stderr } = await runCli(process.argv.slice(2));
  process.stdout.write(stdout);
  process.stderr.write(stderr);
  process.exitCode = exitCode;
}

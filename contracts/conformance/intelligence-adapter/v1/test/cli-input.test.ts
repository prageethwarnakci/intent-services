// The CLI's handling of operator-supplied input. Every JSON file it reads (schemas, fixtures and
// expected-failures.json) is at most 4,194,304 bytes (the default II MS response size cap) and 64
// levels of nested objects and arrays, the root counting as 1 (CR-004); a `.json` entry of valid/ or
// invalid/ that is not a regular file exits 2 (CR-005); and file names and operator paths in text
// output and on stderr have their control characters escaped (CR-008). Each limit or entry error
// exits 2, names the file and prints none of its content. Backing: design, CLI (Input limits,
// Directory entries, Escaped output, and strict UTF-8 decoding); the design of
// test-intelligence-adapter-harness-case-ids-size-cap, Byte limit; contract section 8 (the II MS
// response size cap, 4 MiB by default) and section 12 (Conformance). Every change is made in a
// temporary copy; nothing under contracts/ is written and no symlink is created there.
import { spawnSync } from "node:child_process";
import { cpSync, mkdirSync, mkdtempSync, readFileSync, renameSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import { runCli } from "../src/cli.ts";
import { withValue } from "./cases/json.ts";
import {
  type JsonObject,
  cliPath,
  invalidFixture,
  listFixtures,
  loadExpectedFailures,
  packageDir,
  repoExamplesDir,
  repoSchemasDir,
  responseSchemaJson,
  validFixture,
} from "./cases/repo.ts";

const BYTE_LIMIT = 4_194_304;
const DEPTH_LIMIT = 64;
const MARKER = "MARKER-BODY-VALUE-6620";
const PLACEHOLDER = "DEEP-VALUE-PLACEHOLDER";
const FIXTURE_COUNT = listFixtures(repoExamplesDir, "valid").length + listFixtures(repoExamplesDir, "invalid").length;

interface Run {
  readonly exitCode: number | null;
  readonly stdout: string;
  readonly stderr: string;
}

let tempDirs: string[] = [];
afterEach(() => {
  for (const dir of tempDirs) rmSync(dir, { recursive: true, force: true });
  tempDirs = [];
});

function tempDir(prefix: string): string {
  const dir = mkdtempSync(join(tmpdir(), prefix));
  tempDirs.push(dir);
  return dir;
}

function examplesCopy(): string {
  const dir = tempDir("ia-conformance-input-examples-");
  cpSync(repoExamplesDir, dir, { recursive: true });
  return dir;
}

function schemasCopy(): string {
  const dir = tempDir("ia-conformance-input-schemas-");
  cpSync(repoSchemasDir, dir, { recursive: true });
  return dir;
}

/**
 * A copy of the package's src/, package.json and expected-failures.json, with node_modules linked
 * in, so a test can change expected-failures.json without touching the package's own file.
 */
function packageCopy(): string {
  const dir = tempDir("ia-conformance-input-package-");
  cpSync(join(packageDir, "src"), join(dir, "src"), { recursive: true });
  cpSync(join(packageDir, "package.json"), join(dir, "package.json"));
  cpSync(join(packageDir, "expected-failures.json"), join(dir, "expected-failures.json"));
  symlinkSync(join(packageDir, "node_modules"), join(dir, "node_modules"), "dir");
  return dir;
}

function spawnNode(script: string, args: readonly string[]): Run {
  const result = spawnSync(process.execPath, [script, ...args], { encoding: "utf8", timeout: 60_000 });
  return { exitCode: result.status, stdout: result.stdout, stderr: result.stderr };
}

/** An object nested `levels` levels deep under `key`, as JSON text: 1 is `{}`. */
function nestedText(levels: number, key: string): string {
  return `${`{"${key}":`.repeat(levels - 1)}{}${"}".repeat(levels - 1)}`;
}

/** The deepest nesting of objects and arrays in JSON text, the root counting as 1. */
function depthOf(text: string): number {
  let depth = 0;
  let deepest = 0;
  let inString = false;
  let escaped = false;
  for (const char of text) {
    if (inString) {
      if (escaped) escaped = false;
      else if (char === "\\") escaped = true;
      else if (char === '"') inString = false;
    } else if (char === '"') inString = true;
    else if (char === "{" || char === "[") deepest = Math.max(deepest, ++depth);
    else if (char === "}" || char === "]") depth -= 1;
  }
  return deepest;
}

/** `body` as JSON text, padded with trailing spaces to exactly `bytes` bytes. */
function textOfBytes(body: unknown, bytes: number): string {
  const text = JSON.stringify(body, null, 2);
  const padded = text + " ".repeat(bytes - Buffer.byteLength(text));
  expect(Buffer.byteLength(padded)).toBe(bytes);
  return padded;
}

/**
 * `body` as JSON text with an object nested under `pointer` so the whole document is exactly
 * `depth` levels deep. Every token of `pointer` steps into a container, so the value sits at
 * one more than the number of tokens.
 */
function textOfDepth(body: unknown, pointer: string, key: string, depth: number): string {
  const levels = depth - pointer.split("/").length + 1;
  const text = JSON.stringify(withValue(body, pointer, PLACEHOLDER), null, 2).replace(
    `"${PLACEHOLDER}"`,
    nestedText(levels, key),
  );
  if (depth <= 1_000) expect(depthOf(text)).toBe(depth);
  return text;
}

/** One kind of JSON file the CLI reads, with a body carrying MARKER and a way to run on a changed copy. */
interface InputFile {
  readonly label: string;
  /** The file name stderr must give. */
  readonly name: string;
  /** Where the deep object goes: a member the file's schema or reader ignores. */
  readonly deepAt: string;
  /** The nesting key; schemas nest `not`, so the deep part is still a schema. */
  readonly deepKey: string;
  body(): JsonObject;
  run(text: string): Promise<Run>;
}

const INPUT_FILES: readonly InputFile[] = [
  {
    label: "a valid fixture",
    name: "resolve-response-hospital.json",
    // An unknown member of the location service node: the schema and the tree walk read the node
    // but follow only contains, so the deep object is checked by the input limits alone.
    deepAt: "/knowledge/resources/0/deep",
    deepKey: "n",
    body: () => withValue(validFixture("resolve-response-hospital.json"), "/entities/0/displayName", MARKER),
    run: async (text) => {
      const dir = examplesCopy();
      writeFileSync(join(dir, "valid", "resolve-response-hospital.json"), text);
      return runCli(["--schemas", repoSchemasDir, "--examples", dir]);
    },
  },
  {
    label: "an invalid fixture",
    name: "resolve-request-missing-limits.json",
    deepAt: "/deep",
    deepKey: "n",
    body: () => withValue(invalidFixture("resolve-request-missing-limits.json"), "/scope/entities/0/term", MARKER),
    run: async (text) => {
      const dir = examplesCopy();
      writeFileSync(join(dir, "invalid", "resolve-request-missing-limits.json"), text);
      return runCli(["--schemas", repoSchemasDir, "--examples", dir]);
    },
  },
  {
    label: "a schema",
    name: "resolve-response.schema.json",
    deepAt: "/$defs/deepCheck",
    deepKey: "not",
    body: () => withValue(responseSchemaJson(), "/$comment", MARKER),
    run: async (text) => {
      const dir = schemasCopy();
      writeFileSync(join(dir, "resolve-response.schema.json"), text);
      return runCli(["--schemas", dir, "--examples", repoExamplesDir]);
    },
  },
  {
    label: "expected-failures.json",
    name: "expected-failures.json",
    deepAt: "/resolve-request-missing-limits.json/deep",
    deepKey: "n",
    body: () => withValue(loadExpectedFailures(), "/resolve-request-missing-limits.json/note", MARKER),
    run: (text) => {
      const dir = packageCopy();
      writeFileSync(join(dir, "expected-failures.json"), text);
      return Promise.resolve(
        spawnNode(join(dir, "src", "cli.ts"), ["--schemas", repoSchemasDir, "--examples", repoExamplesDir]),
      );
    },
  },
];

/** Exit 2, naming the file, with none of its content and no stack trace. */
function expectInputError(run: Run, name: string): void {
  expect(run.exitCode).toBe(2);
  expect(run.stderr).toContain(name);
  expect(run.stdout + run.stderr).not.toContain(MARKER);
  expect(run.stderr).not.toMatch(/^\s+at\s/m);
  expect(run.stderr).not.toContain("RangeError");
}

describe("CLI input limits, 4,194,304 bytes and 64 levels per JSON file (CR-004; design: CLI, Byte limit)", () => {
  it.each(INPUT_FILES)("reads $label of exactly 4,194,304 bytes", async (input) => {
    const run = await input.run(textOfBytes(input.body(), BYTE_LIMIT));
    expect(run.exitCode).toBe(0);
  });

  it.each(INPUT_FILES)("exits 2 on $label of 4,194,305 bytes, naming it and printing none of it", async (input) => {
    expectInputError(await input.run(textOfBytes(input.body(), BYTE_LIMIT + 1)), input.name);
  });

  it.each(INPUT_FILES)("reads $label nested exactly 64 levels deep", async (input) => {
    const run = await input.run(textOfDepth(input.body(), input.deepAt, input.deepKey, DEPTH_LIMIT));
    expect(run.exitCode).toBe(0);
  });

  it.each(INPUT_FILES)("exits 2 on $label nested 65 levels deep, naming it and printing none of it", async (input) => {
    const text = textOfDepth(input.body(), input.deepAt, input.deepKey, DEPTH_LIMIT + 1);
    expectInputError(await input.run(text), input.name);
  });

  it.each(INPUT_FILES)("exits 2 on $label nested 5,000 levels deep, with no stack trace", async (input) => {
    const text = textOfDepth(input.body(), input.deepAt, input.deepKey, 5_000);
    expectInputError(await input.run(text), input.name);
  });

  it("counts bytes, not characters: a fixture of at most 4,194,304 characters but over that in bytes exits 2", async () => {
    const body = withValue(validFixture("resolve-response-hospital.json"), "/pad", PLACEHOLDER);
    // Two bytes per character: 2,200,000 characters are 4,400,000 bytes.
    const text = JSON.stringify(body, null, 2).replace(`"${PLACEHOLDER}"`, JSON.stringify("é".repeat(2_200_000)));
    expect(text.length).toBeLessThanOrEqual(BYTE_LIMIT);
    expect(Buffer.byteLength(text)).toBeGreaterThan(BYTE_LIMIT);
    const dir = examplesCopy();
    writeFileSync(join(dir, "valid", "resolve-response-hospital.json"), text);
    expectInputError(await runCli(["--schemas", repoSchemasDir, "--examples", dir]), "resolve-response-hospital.json");
  });

  it("node src/cli.ts exits 2 on a fixture nested 5,000 levels deep, with no stack trace", () => {
    const input = INPUT_FILES[0];
    const dir = examplesCopy();
    writeFileSync(join(dir, "valid", input.name), textOfDepth(input.body(), input.deepAt, input.deepKey, 5_000));
    expectInputError(spawnNode(cliPath, ["--schemas", repoSchemasDir, "--examples", dir]), input.name);
  });
});

describe("CLI directory entries: every .json entry must be a regular file (CR-005; design: CLI)", () => {
  it("exits 2 on a fixture replaced by a symlink to its own body in the same directory", async () => {
    const dir = examplesCopy();
    const fixture = join(dir, "valid", "resolve-response-hospital.json");
    writeFileSync(
      fixture,
      JSON.stringify(withValue(validFixture("resolve-response-hospital.json"), "/entities/0/displayName", MARKER)),
    );
    renameSync(fixture, join(dir, "valid", "resolve-response-hospital.body"));
    symlinkSync("resolve-response-hospital.body", fixture);
    expectInputError(await runCli(["--schemas", repoSchemasDir, "--examples", dir]), "resolve-response-hospital.json");
  });

  it("exits 2 on a symlink that points outside the examples directory", async () => {
    const dir = examplesCopy();
    const outside = join(tempDir("ia-conformance-input-outside-"), "body.json");
    writeFileSync(outside, readFileSync(join(dir, "invalid", "resolve-request-missing-limits.json")));
    rmSync(join(dir, "invalid", "resolve-request-missing-limits.json"));
    symlinkSync(outside, join(dir, "invalid", "resolve-request-missing-limits.json"));
    expectInputError(
      await runCli(["--schemas", repoSchemasDir, "--examples", dir]),
      "resolve-request-missing-limits.json",
    );
  });

  it("exits 2 on a dangling symlink", async () => {
    const dir = examplesCopy();
    symlinkSync(join(dir, "absent.json"), join(dir, "valid", "resolve-request-dangling.json"));
    expectInputError(await runCli(["--schemas", repoSchemasDir, "--examples", dir]), "resolve-request-dangling.json");
  });

  it("exits 2 on a directory whose name ends .json", async () => {
    const dir = examplesCopy();
    mkdirSync(join(dir, "invalid", "resolve-request-folder.json"));
    expectInputError(await runCli(["--schemas", repoSchemasDir, "--examples", dir]), "resolve-request-folder.json");
  });

  it("ignores entries whose names do not end .json, whatever their type", async () => {
    const dir = examplesCopy();
    writeFileSync(join(dir, "valid", "README.md"), "notes\n");
    symlinkSync(join(dir, "valid", "README.md"), join(dir, "valid", "notes.txt"));
    mkdirSync(join(dir, "invalid", "archive"));
    symlinkSync(join(dir, "invalid", "archive"), join(dir, "invalid", "archive-link"));
    const run = await runCli(["--schemas", repoSchemasDir, "--examples", dir, "--format", "json"]);
    expect(run.exitCode).toBe(0);
    expect((JSON.parse(run.stdout) as { results: unknown[] }).results).toHaveLength(FIXTURE_COUNT);
  });
});

// The developer's choice, pinned at the GREEN re-check, where its mutants survived: only fixture
// entries refuse symbolic links; the schemas and expected-failures.json follow a link, but what
// they reach must be a regular file.
describe("CLI schemas and expected-failures.json: links followed, regular files only (CR-005)", () => {
  it("reads a schema that is a symlink to a regular file", async () => {
    const dir = schemasCopy();
    renameSync(join(dir, "resolve-response.schema.json"), join(dir, "response-schema.body"));
    symlinkSync("response-schema.body", join(dir, "resolve-response.schema.json"));
    expect((await runCli(["--schemas", dir, "--examples", repoExamplesDir])).exitCode).toBe(0);
  });

  it("exits 2 on a schema path that is a directory, naming it", async () => {
    const dir = schemasCopy();
    rmSync(join(dir, "resolve-response.schema.json"));
    mkdirSync(join(dir, "resolve-response.schema.json"));
    expectInputError(await runCli(["--schemas", dir, "--examples", repoExamplesDir]), "resolve-response.schema.json");
  });

  it("reads expected-failures.json through a symlink to a regular file", () => {
    const dir = packageCopy();
    renameSync(join(dir, "expected-failures.json"), join(dir, "expected-failures.body"));
    symlinkSync("expected-failures.body", join(dir, "expected-failures.json"));
    const run = spawnNode(join(dir, "src", "cli.ts"), ["--schemas", repoSchemasDir, "--examples", repoExamplesDir]);
    expect(run.exitCode).toBe(0);
  });

  it("exits 2 when expected-failures.json is a directory, naming it, with no stack trace", () => {
    const dir = packageCopy();
    rmSync(join(dir, "expected-failures.json"));
    mkdirSync(join(dir, "expected-failures.json"));
    const run = spawnNode(join(dir, "src", "cli.ts"), ["--schemas", repoSchemasDir, "--examples", repoExamplesDir]);
    expectInputError(run, "expected-failures.json");
  });
});

// CR-009. Every JSON file is decoded as strict UTF-8: invalid bytes exit 2, naming the file, and are
// never replaced silently with U+FFFD. Each case below is valid JSON once decoded leniently, so only
// the encoding is wrong.
const NOT_UTF_8 = [
  ["a bad leading byte", [0xff]],
  ["a bad continuation byte", [0xc3, 0x28]],
  ["a truncated multi-byte sequence", [0xe2, 0x82]],
] as const;

/** `body` as JSON bytes whose string at `pointer` ends in MARKER, a space and `bad`, before its closing quote. */
function bytesWithBadUtf8(body: unknown, pointer: string, bad: readonly number[]): Buffer {
  const [before, after] = JSON.stringify(withValue(body, pointer, PLACEHOLDER), null, 2).split(`"${PLACEHOLDER}"`);
  const bytes = Buffer.concat([Buffer.from(`${before}"${MARKER} `), Buffer.from(bad), Buffer.from(`"${after}`)]);
  expect(() => new TextDecoder("utf-8", { fatal: true }).decode(bytes)).toThrow();
  expect(() => JSON.parse(bytes.toString("utf8")) as unknown).not.toThrow();
  return bytes;
}

describe("CLI strict UTF-8 decoding (CR-009; design: CLI)", () => {
  it.each(NOT_UTF_8)("exits 2 on a fixture with %s, naming it and printing none of it", async (_label, bad) => {
    const dir = examplesCopy();
    const body = validFixture("resolve-response-hospital.json");
    writeFileSync(
      join(dir, "valid", "resolve-response-hospital.json"),
      bytesWithBadUtf8(body, "/entities/0/displayName", bad),
    );
    const run = await runCli(["--schemas", repoSchemasDir, "--examples", dir]);
    expectInputError(run, "resolve-response-hospital.json");
    expect(run.stdout + run.stderr).not.toContain("�");
  });

  // Guard for `ignoreBOM: true`: passes today, and fails if the fix lets the decoder strip the BOM.
  it("exits 2 on a fixture that starts with a UTF-8 BOM, naming it (guards ignoreBOM: true)", async () => {
    const dir = examplesCopy();
    const body = withValue(validFixture("resolve-response-hospital.json"), "/entities/0/displayName", MARKER);
    const bytes = Buffer.concat([Buffer.from([0xef, 0xbb, 0xbf]), Buffer.from(JSON.stringify(body, null, 2))]);
    // Only the BOM is wrong: a decoder that strips it reads a valid fixture.
    expect(() => JSON.parse(new TextDecoder("utf-8").decode(bytes)) as unknown).not.toThrow();
    writeFileSync(join(dir, "valid", "resolve-response-hospital.json"), bytes);
    expectInputError(await runCli(["--schemas", repoSchemasDir, "--examples", dir]), "resolve-response-hospital.json");
  });

  it("exits 2 on a schema with a bad continuation byte, naming it and printing none of it", async () => {
    const dir = schemasCopy();
    writeFileSync(
      join(dir, "resolve-response.schema.json"),
      bytesWithBadUtf8(responseSchemaJson(), "/description", [0xc3, 0x28]),
    );
    const run = await runCli(["--schemas", dir, "--examples", repoExamplesDir]);
    expectInputError(run, "resolve-response.schema.json");
    expect(run.stdout + run.stderr).not.toContain("�");
  });
});

describe("CLI output escapes control characters in names and paths (CR-008; design: CLI)", () => {
  const CONTROLS = [
    ["a newline", "\n", "\\n"],
    ["a carriage return", "\r", "\\r"],
    ["a tab", "\t", "\\t"],
    ["an escape (C0)", "\u001b", "\\u001b"],
    ["a bell (C0)", "\u0007", "\\u0007"],
    ["a delete", "\u007f", "\\u007f"],
    ["a next line (C1)", "\u0085", "\\u0085"],
    ["a control sequence introducer (C1)", "\u009b", "\\u009b"],
  ] as const;

  function outcomeLines(stdout: string): string[] {
    return stdout.split("\n").filter((line) => /^(PASS|FAIL)\b/.test(line));
  }

  it.each(CONTROLS)(
    "text output escapes %s in a fixture name, so no line can be forged",
    async (_label, raw, escaped) => {
      const dir = examplesCopy();
      const name = `resolve-request-x${raw}FAIL forged.json`;
      writeFileSync(join(dir, "valid", name), readFileSync(join(dir, "valid", "resolve-request-hospital.json")));
      const run = await runCli(["--schemas", repoSchemasDir, "--examples", dir]);
      expect(run.exitCode).toBe(1);
      expect(run.stdout).not.toContain(`resolve-request-x${raw}FAIL forged`);
      expect(run.stdout.toLowerCase()).toContain(`resolve-request-x${escaped}FAIL forged.json`.toLowerCase());
      expect(outcomeLines(run.stdout)).toHaveLength(FIXTURE_COUNT + 1);
    },
  );

  it("stderr escapes a fixture name it reports", async () => {
    const dir = examplesCopy();
    const name = "resolve-request-bad\u001b[31m\nFORGED.json";
    writeFileSync(join(dir, "valid", name), "{ not json");
    const run = await runCli(["--schemas", repoSchemasDir, "--examples", dir]);
    expect(run.exitCode).toBe(2);
    expect(run.stderr).not.toContain("\u001b");
    expect(run.stderr).not.toContain("\nFORGED");
    expect(run.stderr.toLowerCase()).toContain("resolve-request-bad\\u001b[31m\\nforged.json");
  });

  it.each(["--schemas", "--examples"])("stderr escapes an operator path given to %s", async (flag) => {
    const missing = join(tempDir("ia-conformance-input-paths-"), "no\nsuch\u001bdir\u0085here");
    const args =
      flag === "--schemas"
        ? ["--schemas", missing, "--examples", repoExamplesDir]
        : ["--schemas", repoSchemasDir, "--examples", missing];
    const run = await runCli(args);
    expect(run.exitCode).toBe(2);
    expect(run.stderr).not.toContain("no\nsuch");
    expect(run.stderr).not.toContain("\u001b");
    expect(run.stderr).not.toContain("\u0085");
    expect(run.stderr.toLowerCase()).toContain("no\\nsuch\\u001bdir\\u0085here");
  });

  it("leaves JSON output to JSON's own escaping: the parsed file name is the raw name", async () => {
    const dir = examplesCopy();
    const name = "resolve-request-x\nFAIL\u001b forged.json";
    writeFileSync(join(dir, "valid", name), readFileSync(join(dir, "valid", "resolve-request-hospital.json")));
    const run = await runCli(["--schemas", repoSchemasDir, "--examples", dir, "--format", "json"]);
    const output = JSON.parse(run.stdout) as { results: { file: string }[] };
    expect(output.results.map((result) => result.file)).toContain(`valid/${name}`);
  });
});

// The CLI: `npm run conformance -- --schemas <dir> --examples <dir> [--format text|json]`, which
// runs `node src/cli.ts`. Exit 0: every fixture behaved as expected. Exit 1: at least one did not.
// Exit 2: a usage or input error. Output never prints a fixture body.
// Backing: contract section 12 (Conformance: the published schemas and the conformance tests);
// II-AC-031. The CLI takes every location by argument, so it runs on any copy of the v1 files.
import { spawnSync } from "node:child_process";
import { cpSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import { runCli } from "../src/cli.ts";
import { withValue, without } from "./cases/json.ts";
import { cliPath, listFixtures, packageDir, readJson, repoExamplesDir, repoSchemasDir } from "./cases/repo.ts";

const REPO_ARGS = ["--schemas", repoSchemasDir, "--examples", repoExamplesDir];
const FIXTURE_COUNT = listFixtures(repoExamplesDir, "valid").length + listFixtures(repoExamplesDir, "invalid").length;
const MARKER = "MARKER-BODY-VALUE-9052";

let tempDirs: string[] = [];
afterEach(() => {
  for (const dir of tempDirs) rmSync(dir, { recursive: true, force: true });
  tempDirs = [];
});

function tempCopy(source: string, prefix: string): string {
  const dir = mkdtempSync(join(tmpdir(), prefix));
  tempDirs.push(dir);
  cpSync(source, dir, { recursive: true });
  return dir;
}

const BROKEN = "resolve-response-hospital.json";

/**
 * A copy of the v1 examples whose valid hospital response has no kpVersion and carries MARKER. A
 * response, because no other fixture depends on it, so it is the only fixture that fails.
 */
function brokenExamples(): string {
  const dir = tempCopy(repoExamplesDir, "ia-conformance-cli-");
  const path = join(dir, "valid", BROKEN);
  const broken = without(withValue(readJson(path), "/entities/0/displayName", MARKER), "/kpVersion");
  writeFileSync(path, `${JSON.stringify(broken, null, 2)}\n`);
  return dir;
}

/** Runs the real entrypoint, as `npm run conformance` does. */
function spawnCli(args: readonly string[]): { exitCode: number | null; stdout: string; stderr: string } {
  const result = spawnSync(process.execPath, [cliPath, ...args], {
    cwd: packageDir,
    encoding: "utf8",
    timeout: 60_000,
  });
  return { exitCode: result.status, stdout: result.stdout, stderr: result.stderr };
}

function outcomeLines(stdout: string): string[] {
  return stdout.split("\n").filter((line) => /^(PASS|FAIL)\b/.test(line));
}

describe("the repository's v1 fixtures (contract §12)", () => {
  // These counts change only when a fixture is added or removed, so a fixture cannot drop out of
  // every run unnoticed.
  // Issue #934 added one valid and five invalid case-variant fixtures. Issue #937 deleted the six
  // valid and eight invalid profile and revalidate fixtures and added three invalid ones: a request
  // and a response that carry operation, and a relationship type with no meaning. Issue #975 added
  // four valid fixtures for the intent's context (three requests and the answer to the first) and two
  // invalid ones, and renamed the request with no scope to resolve-request-missing-context-and-scope.
  // Issue #986 added three valid and two invalid requests that put the context at 65,536 and 65,537
  // bytes: ASCII, multi-byte text, and control-character escapes with numbers not in shortest form.
  // Issue #1013 added two valid responses: an unavailable answer with the issue code kp-failed, and
  // one with still-resolving (contract section 5).
  it("has 67 fixtures: 20 valid and 47 invalid", () => {
    expect(listFixtures(repoExamplesDir, "valid")).toHaveLength(20);
    expect(listFixtures(repoExamplesDir, "invalid")).toHaveLength(47);
    expect(FIXTURE_COUNT).toBe(67);
  });
});

describe("node src/cli.ts exit codes (design: CLI)", () => {
  it("exits 0 on the repository's v1 directories", () => {
    const { exitCode, stdout } = spawnCli(REPO_ARGS);
    expect(outcomeLines(stdout)).toHaveLength(FIXTURE_COUNT);
    expect(exitCode).toBe(0);
  });

  it("exits 1 when a valid fixture is made invalid in a temporary copy", () => {
    const { exitCode, stdout } = spawnCli(["--schemas", repoSchemasDir, "--examples", brokenExamples()]);
    const failed = outcomeLines(stdout).filter((line) => line.startsWith("FAIL"));
    expect(failed).toHaveLength(1);
    expect(failed[0]).toContain(BROKEN);
    expect(exitCode).toBe(1);
  });

  it("exits 2 with no arguments", () => {
    const { exitCode, stdout } = spawnCli([]);
    expect(outcomeLines(stdout)).toHaveLength(0);
    expect(exitCode).toBe(2);
  });
});

describe("runCli exit codes (design: CLI)", () => {
  it("returns 0 on the repository's v1 directories", async () => {
    expect((await runCli(REPO_ARGS)).exitCode).toBe(0);
  });

  it("returns 1 when a valid fixture is made invalid in a temporary copy", async () => {
    expect((await runCli(["--schemas", repoSchemasDir, "--examples", brokenExamples()])).exitCode).toBe(1);
  });

  it.each([
    ["no arguments", []],
    ["no --examples", ["--schemas", repoSchemasDir]],
    ["no --schemas", ["--examples", repoExamplesDir]],
    ["--examples with no value", ["--schemas", repoSchemasDir, "--examples"]],
  ])("returns 2 on a missing argument: %s", async (_label, args) => {
    const { exitCode, stdout } = await runCli(args);
    expect(outcomeLines(stdout)).toHaveLength(0);
    expect(exitCode).toBe(2);
  });

  it("returns 2 on an unknown --format", async () => {
    expect((await runCli([...REPO_ARGS, "--format", "yaml"])).exitCode).toBe(2);
  });

  it("returns 2 on a missing schemas directory", async () => {
    const missing = join(tempCopy(repoSchemasDir, "ia-conformance-cli-"), "absent");
    expect((await runCli(["--schemas", missing, "--examples", repoExamplesDir])).exitCode).toBe(2);
  });

  it("returns 2 on a missing examples directory", async () => {
    const missing = join(tempCopy(repoExamplesDir, "ia-conformance-cli-"), "absent");
    expect((await runCli(["--schemas", repoSchemasDir, "--examples", missing])).exitCode).toBe(2);
  });

  it("returns 2 on a fixture file that is not JSON", async () => {
    const dir = tempCopy(repoExamplesDir, "ia-conformance-cli-");
    writeFileSync(join(dir, "valid", "resolve-request-hospital.json"), "{ not json");
    expect((await runCli(["--schemas", repoSchemasDir, "--examples", dir])).exitCode).toBe(2);
  });

  it("returns 2 on a schema file that is not JSON", async () => {
    const dir = tempCopy(repoSchemasDir, "ia-conformance-cli-");
    writeFileSync(join(dir, "resolve-response.schema.json"), "{ not json");
    expect((await runCli(["--schemas", dir, "--examples", repoExamplesDir])).exitCode).toBe(2);
  });

  it("returns 2 on a schema that does not compile", async () => {
    const dir = tempCopy(repoSchemasDir, "ia-conformance-cli-");
    const path = join(dir, "resolve-response.schema.json");
    writeFileSync(path, JSON.stringify(withValue(readJson(path), "/type", "not-a-json-type")));
    expect((await runCli(["--schemas", dir, "--examples", repoExamplesDir])).exitCode).toBe(2);
  });
});

describe("runCli output (design: CLI)", () => {
  it("text, the default: one PASS line per fixture with its file name, then a summary line with the counts", async () => {
    const { stdout } = await runCli(REPO_ARGS);
    const lines = outcomeLines(stdout);
    expect(lines).toHaveLength(FIXTURE_COUNT);
    for (const name of [...listFixtures(repoExamplesDir, "valid"), ...listFixtures(repoExamplesDir, "invalid")]) {
      expect(
        lines.some((line) => line.startsWith("PASS") && line.includes(name)),
        name,
      ).toBe(true);
    }
    const summary = stdout.trim().split("\n").at(-1) ?? "";
    expect(summary).not.toMatch(/^(PASS|FAIL)\b/);
    expect(summary).toMatch(new RegExp(`\\b${FIXTURE_COUNT}\\b`));
    expect(summary).toMatch(/\b0\b/);
  });

  it("text: --format text gives the same output as the default", async () => {
    expect((await runCli([...REPO_ARGS, "--format", "text"])).stdout).toBe((await runCli(REPO_ARGS)).stdout);
  });

  it("text: a FAIL line names the file, the rule ids and the paths", async () => {
    const { stdout } = await runCli(["--schemas", repoSchemasDir, "--examples", brokenExamples()]);
    const failed = outcomeLines(stdout).filter((line) => line.startsWith("FAIL"));
    expect(failed).toHaveLength(1);
    expect(failed[0]).toContain(BROKEN);
    expect(failed[0]).toContain("RESP_SCHEMA");
    expect(failed[0]).toContain("/kpVersion");
  });

  it("json: { results: [{ file, outcome, violations }], summary: { passed, failed } }", async () => {
    const { stdout } = await runCli([...REPO_ARGS, "--format", "json"]);
    const output = JSON.parse(stdout) as {
      results: { file: unknown; outcome: unknown; violations: unknown }[];
      summary: { passed: unknown; failed: unknown };
    };
    expect(output.results).toHaveLength(FIXTURE_COUNT);
    for (const result of output.results) {
      expect(typeof result.file).toBe("string");
      expect(["PASS", "FAIL"]).toContain(result.outcome);
      expect(Array.isArray(result.violations)).toBe(true);
    }
    expect(output.summary).toEqual({ passed: FIXTURE_COUNT, failed: 0 });
  });

  it("json: a failing fixture carries its violations' rule, keyword and path", async () => {
    const { exitCode, stdout } = await runCli([
      "--schemas",
      repoSchemasDir,
      "--examples",
      brokenExamples(),
      "--format",
      "json",
    ]);
    const output = JSON.parse(stdout) as {
      results: { file: string; outcome: string; violations: unknown[] }[];
      summary: { passed: number; failed: number };
    };
    const failed = output.results.filter((result) => result.outcome === "FAIL");
    expect(failed).toHaveLength(1);
    expect(failed[0].file).toContain(BROKEN);
    expect(failed[0].violations).toContainEqual(
      expect.objectContaining({ rule: "RESP_SCHEMA", keyword: "required", path: "/kpVersion" }),
    );
    expect(output.summary).toEqual({ passed: FIXTURE_COUNT - 1, failed: 1 });
    expect(exitCode).toBe(1);
  });

  it.each(["text", "json"])("%s: never prints a fixture body", async (format) => {
    const examples = brokenExamples();
    const { stdout, stderr } = await runCli(["--schemas", repoSchemasDir, "--examples", examples, "--format", format]);
    const printed = stdout + stderr;
    expect(printed).not.toContain(MARKER);
    expect(printed).not.toContain(readFileSync(join(examples, "valid", BROKEN), "utf8").trim());
    // Values that appear only inside fixture bodies, never in a file name, rule id or path.
    for (const value of ["Sydney Hospital", "AU-NSW-SYD-HOSP-001", "t7-gurobi-optimiser"]) {
      expect(printed).not.toContain(value);
    }
  });
});

// The fixture runner: fixture naming, pairing and expected-failure matching. Pure: the CLI reads
// the files and passes their parsed bodies in. Every valid fixture must pass; every invalid
// fixture must fail with its expected failure; an unmatched expectation or fixture, or a name that
// does not parse, is a harness failure, so no fixture passes by failing for the wrong reason. A
// response, valid or invalid, is checked with the valid request it pairs with; one with no pair
// gets the schema and the tree rules only, never an invented request.
import { isLowerKebabCase, items, member, memberAt } from "./json.ts";
import { checkPair, checkUnpairedResponse } from "./pair.ts";
import { checkRequest } from "./request.ts";
import { treeNodes } from "./tree.ts";
import type { CheckResult, IntelligenceAdapterBinding, SchemaSet, Violation } from "./types.ts";

export type FixtureKind = "request" | "response";

export interface FixtureName {
  readonly kind: FixtureKind;
  readonly case: string;
}

/** The failure an invalid fixture must show: its entry in `expected-failures.json`. */
export interface ExpectedFailure {
  readonly rule: string;
  readonly keyword?: string;
  readonly path: string;
}

export interface Fixture {
  readonly name: string;
  readonly body: unknown;
}

export interface FixtureResult {
  /** `valid/<name>` or `invalid/<name>`. */
  readonly file: string;
  readonly outcome: "PASS" | "FAIL";
  readonly violations: readonly Violation[];
  /** Why a fixture failed for a reason other than its violations alone. */
  readonly problem?: string;
}

// Contract section 3 (Call): one knowledge call with no operation member, so every fixture is
// named for that one call.
const FIXTURE_NAME = /^resolve-(request|response)-([a-z0-9-]+)\.json$/;

/** Parses `resolve-<kind>-<case>.json`, the case in lowercase kebab-case; undefined otherwise. */
export function parseFixtureName(name: string): FixtureName | undefined {
  const match = FIXTURE_NAME.exec(name);
  if (match === null) return undefined;
  const [, kind, fixtureCase] = match;
  if (!isLowerKebabCase(fixtureCase)) return undefined;
  return { kind: kind as FixtureKind, case: fixtureCase };
}

/**
 * Among `candidates` of `kind`, the one whose case is the longest prefix of `name`'s case;
 * undefined when none is, or when `name` does not parse.
 */
function longestPrefixName(name: string, candidates: readonly string[], kind: FixtureKind): string | undefined {
  const fixture = parseFixtureName(name);
  if (fixture === undefined) return undefined;
  let best: { readonly name: string; readonly length: number } | undefined;
  for (const candidate of candidates) {
    const parsed = parseFixtureName(candidate);
    if (parsed?.kind !== kind) continue;
    if (!fixture.case.startsWith(parsed.case)) continue;
    if (best === undefined || parsed.case.length > best.length) best = { name: candidate, length: parsed.case.length };
  }
  return best?.name;
}

/**
 * The request a response pairs with: the request whose case is the longest prefix of the
 * response's case, so `resolve-response-box-migration-additive-fields` pairs with
 * `resolve-request-box-migration`.
 */
export function pairedRequestName(responseName: string, requestNames: readonly string[]): string | undefined {
  return longestPrefixName(responseName, requestNames, "request");
}

/** True when `violations` holds one with the expected rule and path, and keyword when given. */
export function matchesExpectation(violations: readonly Violation[], expected: ExpectedFailure): boolean {
  return violations.some(
    (violation) =>
      violation.rule === expected.rule &&
      violation.path === expected.path &&
      (expected.keyword === undefined || violation.keyword === expected.keyword),
  );
}

/** The string `target` of one kind in one targetReferences object, if any. */
function targetsIn(references: unknown, kind: string): string[] {
  const target = memberAt(references, [kind, "target"]);
  return typeof target === "string" ? [target] : [];
}

/**
 * The test binding a pair is checked with. The fixture set carries no binding, so the binding
 * agrees with the paired request (its candidate maximum and knowledge kinds) and allows the targets
 * `response` names, on a node at any depth or in knowledge.profile. The runner passes a valid
 * response itself, and for an invalid response the valid response it shadows, so a target the
 * valid one does not name fails; the unit tests cover the target and request-to-binding rules.
 */
export function fixtureBinding(request: unknown, response: unknown): IntelligenceAdapterBinding {
  const references = [
    ...treeNodes(response).map(({ node }) => member(node, "targetReferences")),
    memberAt(response, ["knowledge", "profile", "targetReferences"]),
  ];
  const allowed = (kind: string): string[] => references.flatMap((reference) => targetsIn(reference, kind));
  const maximum = memberAt(request, ["limits", "maxCandidates"]);
  return {
    adapterId: "conformance-fixture-adapter",
    owner: "t7",
    hosting: "option-a",
    endpoint: "https://conformance-fixture-adapter.invalid/v1",
    contractVersion: "1",
    maxCandidates: typeof maximum === "number" ? maximum : 0,
    knowledgeKinds: items(member(request, "knowledgeRequired")).filter((kind) => typeof kind === "string"),
    allowedTargets: {
      optimiser: allowed("optimiser"),
      orchestrator: allowed("orchestrator"),
      observer: allowed("observer"),
    },
  };
}

function outcome(file: string, result: CheckResult, problem?: string): FixtureResult {
  const failed = problem !== undefined || !result.ok;
  return {
    file,
    outcome: failed ? "FAIL" : "PASS",
    violations: result.violations,
    ...(problem === undefined ? {} : { problem }),
  };
}

const NAME_PROBLEM = "the file name is not resolve-<kind>-<case>.json";
const NO_VIOLATIONS: CheckResult = { ok: true, violations: [] };

/** The valid requests and valid responses of a run, which responses are paired and shadowed with. */
interface ValidSets {
  readonly requests: readonly Fixture[];
  readonly responses: readonly Fixture[];
}

/** The fixture of `kind` among `fixtures` whose case is the longest prefix of `name`'s case. */
function longestPrefixFixture(name: string, fixtures: readonly Fixture[], kind: FixtureKind): Fixture | undefined {
  const found = longestPrefixName(
    name,
    fixtures.map((fixture) => fixture.name),
    kind,
  );
  return fixtures.find((fixture) => fixture.name === found);
}

/**
 * A response with its paired request and a test binding that allows the targets `allowedFrom`
 * names, or alone when no request pairs with it.
 */
function checkResponse(
  schemas: SchemaSet,
  response: unknown,
  paired: Fixture | undefined,
  allowedFrom: unknown,
): CheckResult {
  if (paired === undefined) return checkUnpairedResponse(schemas, response);
  return checkPair(schemas, paired.body, response, fixtureBinding(paired.body, allowedFrom));
}

function runValid(schemas: SchemaSet, fixture: Fixture, sets: ValidSets): FixtureResult {
  const file = `valid/${fixture.name}`;
  const name = parseFixtureName(fixture.name);
  if (name === undefined) return outcome(file, NO_VIOLATIONS, NAME_PROBLEM);
  if (name.kind === "request") return outcome(file, checkRequest(schemas, fixture.body));
  const paired = longestPrefixFixture(fixture.name, sets.requests, "request");
  const result = checkResponse(schemas, fixture.body, paired, fixture.body);
  return paired === undefined
    ? outcome(file, result, "no valid request pairs with this response")
    : outcome(file, result);
}

/**
 * An invalid response, with its paired request and a binding that allows only the targets of the
 * valid response it shadows: the one whose case is the longest prefix of its own, so an extra
 * target fails. With none, the binding allows the invalid response's own targets.
 */
function checkInvalidResponse(schemas: SchemaSet, fixture: Fixture, sets: ValidSets): CheckResult {
  const shadowed = longestPrefixFixture(fixture.name, sets.responses, "response");
  const paired = longestPrefixFixture(fixture.name, sets.requests, "request");
  return checkResponse(schemas, fixture.body, paired, shadowed === undefined ? fixture.body : shadowed.body);
}

function runInvalid(
  schemas: SchemaSet,
  fixture: Fixture,
  sets: ValidSets,
  expected: ExpectedFailure | undefined,
): FixtureResult {
  const file = `invalid/${fixture.name}`;
  const name = parseFixtureName(fixture.name);
  if (name === undefined) return outcome(file, NO_VIOLATIONS, NAME_PROBLEM);
  const result =
    name.kind === "request" ? checkRequest(schemas, fixture.body) : checkInvalidResponse(schemas, fixture, sets);
  if (expected === undefined) return outcome(file, result, "expected-failures.json has no entry for this fixture");
  if (result.ok) return outcome(file, result, "the fixture passed; it is expected to fail");
  if (!matchesExpectation(result.violations, expected)) {
    return outcome(file, result, "the fixture failed, but not with its expected rule, keyword and path");
  }
  return { file, outcome: "PASS", violations: result.violations };
}

/**
 * Runs every fixture: valid ones first, then invalid ones and unmatched expectations, each set in
 * file-name order.
 */
export function runFixtures(
  schemas: SchemaSet,
  valid: readonly Fixture[],
  invalid: readonly Fixture[],
  expectations: ReadonlyMap<string, ExpectedFailure>,
): FixtureResult[] {
  // File names are unique within a run, so two names never compare equal.
  const byName = (a: Fixture, b: Fixture): number => (a.name < b.name ? -1 : 1);
  const sets: ValidSets = {
    requests: valid.filter((fixture) => parseFixtureName(fixture.name)?.kind === "request"),
    responses: valid.filter((fixture) => parseFixtureName(fixture.name)?.kind === "response"),
  };
  const validResults = valid.toSorted(byName).map((fixture) => runValid(schemas, fixture, sets));
  const invalidNames = new Set(invalid.map((fixture) => fixture.name));
  const unmatched: Fixture[] = [...expectations.keys()]
    .filter((name) => !invalidNames.has(name))
    .map((name) => ({ name, body: undefined }));
  const invalidResults = [...invalid, ...unmatched]
    .toSorted(byName)
    .map((fixture) =>
      invalidNames.has(fixture.name)
        ? runInvalid(schemas, fixture, sets, expectations.get(fixture.name))
        : outcome(`invalid/${fixture.name}`, NO_VIOLATIONS, "the expected failure has no fixture"),
    );
  return [...validResults, ...invalidResults];
}

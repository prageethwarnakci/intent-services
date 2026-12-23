// checkRequest: a ResolveRequest against the 64-level depth limit of contract section 8
// (REQ_DEPTH_LIMIT), then against the v1 schema (REQ_SCHEMA), the major-track rule of contract
// section 2 (REQ_MAJOR_VERSION), which a schema cannot express because it compares two fields, and
// the 64 KiB limit of contract section 4 on the intent's context (REQ_CONTEXT_SIZE_LIMIT), which a
// schema cannot express because it counts bytes.
import { DEPTH_LIMIT, nestingDepth } from "./files.ts";
import { member, memberAt } from "./json.ts";
import { toResult } from "./rules.ts";
import type { CheckResult, RuleId, SchemaError, SchemaSet, Violation } from "./types.ts";

/** One violation per schema error, keeping Ajv's keyword. */
export function schemaViolations(rule: RuleId, errors: readonly SchemaError[]): Violation[] {
  return errors.map(({ keyword, path, message }) => ({ rule, path, message, keyword }));
}

/**
 * The single violation of a body nested deeper than the file reader's 64 levels, the root counting
 * as 1, or none. The depth is measured without recursion. A checker that finds one runs no other
 * check, because Ajv and the deep comparison of repeated nodes recurse.
 */
export function depthViolations(
  rule: "REQ_DEPTH_LIMIT" | "RESP_DEPTH_LIMIT",
  body: unknown,
  what: "request" | "response",
): Violation[] {
  if (nestingDepth(body, DEPTH_LIMIT) <= DEPTH_LIMIT) return [];
  return [
    {
      rule,
      path: "",
      message: `the ${what} is nested deeper than ${String(DEPTH_LIMIT)} levels of objects and arrays`,
    },
  ];
}

const LEADING_MAJOR = /^([0-9]+)\./;

/** The whole number before the first dot of `version`, or undefined when there is none. */
export function majorOfVersion(version: unknown): number | undefined {
  const match = typeof version === "string" ? LEADING_MAJOR.exec(version) : null;
  return match === null ? undefined : Number(match[1]);
}

/** True when `body`'s intentSpecification major differs from the major its version states. */
export function majorDisagrees(body: unknown): boolean {
  const major = majorOfVersion(memberAt(body, ["intentSpecification", "version"]));
  return major !== undefined && memberAt(body, ["intentSpecification", "major"]) !== major;
}

/** The most bytes a request's context may hold as compact UTF-8 JSON: 64 KiB (contract section 4). */
export const CONTEXT_BYTE_LIMIT = 65_536;

/**
 * The bytes of `value` as compact UTF-8 JSON: JSON.stringify of the parsed value, so a body's own
 * whitespace never counts, encoded as UTF-8, so a character counts as its UTF-8 bytes. Call it only
 * on a value within the depth limit, because JSON.stringify recurses.
 */
export function compactJsonBytes(value: unknown): number {
  return Buffer.byteLength(JSON.stringify(value), "utf8");
}

/** True when `body` carries a context over CONTEXT_BYTE_LIMIT; a body with no context has none. */
export function contextTooLarge(body: unknown): boolean {
  const context = member(body, "context");
  return context !== undefined && compactJsonBytes(context) > CONTEXT_BYTE_LIMIT;
}

/** The violations of checkRequest, unordered. */
export function requestViolations(schemas: SchemaSet, request: unknown): Violation[] {
  const violations = schemaViolations("REQ_SCHEMA", schemas.request(request));
  // Checked only when the schema passes, so a malformed request reports its schema errors alone.
  const schemaPasses = violations.length === 0;
  if (schemaPasses && majorDisagrees(request)) {
    violations.push({
      rule: "REQ_MAJOR_VERSION",
      path: "/intentSpecification/major",
      message: "intentSpecification.major differs from the number before the first dot of intentSpecification.version",
    });
  }
  if (schemaPasses && contextTooLarge(request)) {
    violations.push({
      rule: "REQ_CONTEXT_SIZE_LIMIT",
      path: "/context",
      message: `context is over ${String(CONTEXT_BYTE_LIMIT)} bytes as compact UTF-8 JSON`,
    });
  }
  return violations;
}

export function checkRequest(schemas: SchemaSet, request: unknown): CheckResult {
  const tooDeep = depthViolations("REQ_DEPTH_LIMIT", request, "request");
  return toResult(tooDeep.length > 0 ? tooDeep : requestViolations(schemas, request));
}

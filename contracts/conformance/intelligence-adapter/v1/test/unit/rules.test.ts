// RULES: every rule id the harness reports, with the contract sections and II MS acceptance
// criteria behind it. Backing: design, Harness rules (contract §4 Rules and §8 Tree, Candidates,
// Target references and Size, depth and time; II-AC-034, II-AC-035, II-AC-043, II-AC-051, II-AC-053,
// II-AC-055); the design of test-intelligence-adapter-harness-case-ids-size-cap, Rules: the four
// rules that compare resource ids also list II-AC-058 (resource ids compare case-insensitively);
// docs-intelligence-adapter-knowledge-endpoint, task 4.4: REQ_SCHEMA and RESP_SCHEMA also list
// II-AC-059 (the knowledge call, with no operation member).
import { describe, expect, it } from "vitest";
import { RULES } from "../../src/index.ts";

function rule(id: string): { contract: string; acceptance: readonly string[]; rejects: string } | undefined {
  return (RULES as readonly { id: string; contract: string; acceptance: readonly string[]; rejects: string }[]).find(
    (definition) => definition.id === id,
  );
}

describe("RULES: the tree and depth rules (design: Harness rules)", () => {
  // RESP_SLA_UNKNOWN_TARGET compares target names, not resource ids, so it does not list II-AC-058.
  it.each([
    ["RESP_SLA_UNKNOWN_TARGET", ["II-AC-043"]],
    ["RESP_NODE_CONFLICT", ["II-AC-043", "II-AC-058"]],
    ["RESP_NODE_CYCLE", ["II-AC-043", "II-AC-058"]],
  ])("lists %s, backed by contract section 4 and section 8 and by %j", (id, acceptance) => {
    const definition = rule(id);
    expect(definition, id).toBeDefined();
    expect(definition?.contract).toContain("section 4");
    expect(definition?.contract).toContain("section 8");
    expect(definition?.acceptance).toEqual(acceptance);
    expect(definition?.rejects.length).toBeGreaterThan(0);
  });

  it.each([
    ["RESP_CANDIDATE_MAXIMUM", "II-AC-034"],
    ["RESP_TARGET_NOT_ALLOWED", "II-AC-035"],
  ])("keeps %s, backed by %s", (id, acceptance) => {
    expect(rule(id)?.acceptance).toContain(acceptance);
  });

  it("lists RESP_NODE_MISPLACED, backed by contract section 4 and section 8 and by II-AC-053 (node placement)", () => {
    const definition = rule("RESP_NODE_MISPLACED");
    expect(definition).toBeDefined();
    expect(definition?.contract).toContain("section 4");
    expect(definition?.contract).toContain("section 8");
    expect(definition?.acceptance).toEqual(["II-AC-053"]);
    expect(definition?.rejects.length).toBeGreaterThan(0);
  });

  // Issue #921, design.md of docs-adapter-linked-services-gzip, Rule details for the harness; issue
  // #934 adds II-AC-058 to both.
  it.each([
    ["RESP_CONTAINMENT_UNRESOLVED", ["II-AC-055", "II-AC-058"]],
    ["RESP_CONTAINMENT_CYCLE", ["II-AC-043", "II-AC-058"]],
  ])("lists %s, backed by contract section 4 Rules and section 8 Tree and by %j", (id, acceptance) => {
    const definition = rule(id);
    expect(definition, id).toBeDefined();
    expect(definition?.contract).toContain("section 4 Rules");
    expect(definition?.contract).toContain("section 8 Tree");
    expect(definition?.acceptance).toEqual(acceptance);
    expect(definition?.rejects.length).toBeGreaterThan(0);
  });

  it("places the containment rules right after RESP_NODE_CYCLE: unresolved, then cycle", () => {
    const ids: readonly string[] = RULES.map((definition) => definition.id);
    const cycle = ids.indexOf("RESP_NODE_CYCLE");
    expect(cycle).toBeGreaterThanOrEqual(0);
    expect(ids.slice(cycle, cycle + 4)).toEqual([
      "RESP_NODE_CYCLE",
      "RESP_CONTAINMENT_UNRESOLVED",
      "RESP_CONTAINMENT_CYCLE",
      "RESP_NODE_MISPLACED",
    ]);
  });

  it.each(["REQ_DEPTH_LIMIT", "RESP_DEPTH_LIMIT"])(
    "lists %s, backed by contract section 8 (Size, depth and time) and by II-AC-051",
    (id) => {
      const definition = rule(id);
      expect(definition, id).toBeDefined();
      expect(definition?.contract).toContain("section 8");
      expect(definition?.acceptance).toEqual(["II-AC-051"]);
      expect(definition?.rejects.length).toBeGreaterThan(0);
    },
  );

  it("lists every rule id once", () => {
    const ids = RULES.map((definition) => definition.id);
    expect(new Set(ids).size).toBe(ids.length);
  });
});

describe("RULES: the context size rule (contract §4 Rules for the context; II-AC-061)", () => {
  // Issue #975: the request rule for the 64 KiB limit on the intent's context, which no schema
  // keyword can state. It sits with the rules checkRequest reports.
  it("lists REQ_CONTEXT_SIZE_LIMIT once, right after REQ_MAJOR_VERSION, backed by section 4 and II-AC-061", () => {
    const ids: readonly string[] = RULES.map((definition) => definition.id);
    expect(ids.filter((id) => id === "REQ_CONTEXT_SIZE_LIMIT")).toHaveLength(1);
    expect(ids.indexOf("REQ_CONTEXT_SIZE_LIMIT")).toBe(ids.indexOf("REQ_MAJOR_VERSION") + 1);
    const definition = rule("REQ_CONTEXT_SIZE_LIMIT");
    expect(definition?.contract).toBe("section 4 Rules for the context");
    expect(definition?.acceptance).toEqual(["II-AC-061"]);
    expect(definition?.rejects).toContain("65,536 bytes");
  });
});

describe("RULES: the schema rules (contract §3 Call; II-AC-059)", () => {
  // Issue #937, question 3, answer b: the two schema rules also back II-AC-059 (the knowledge call;
  // the body carries no operation member, which both schemas reject at the root).
  it.each([
    ["REQ_SCHEMA", ["II-AC-059"]],
    ["RESP_SCHEMA", ["II-AC-031", "II-AC-059"]],
  ])("lists %s, backed by %j", (id, acceptance) => {
    const definition = rule(id);
    expect(definition, id).toBeDefined();
    expect(definition?.acceptance).toEqual(acceptance);
  });
});

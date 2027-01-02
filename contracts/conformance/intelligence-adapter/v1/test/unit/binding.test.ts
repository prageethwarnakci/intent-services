// checkBindings: binding validation before II MS issues a token. A rejected binding's index is in
// `rejected`, and its major track then fails closed as if it had no binding (see lookup.test.ts).
// Backing: contract section 2 (Lookup and binding) and section 3 (Versioning, Authentication);
// II-AC-024 (endpoint, address, hosting) and II-AC-025 (adapterId).
import { describe, expect, it } from "vitest";
import { checkBindings } from "../../src/binding.ts";
import { NOW, UNBOUND_AT, afterUnbound, deployment, entry } from "../cases/bindings.ts";
import { deepFreeze } from "../cases/repo.ts";

const SPEC = "hospital-surgical-slice-spec";
const HOST = "https://hospital-kp-adapter.kp-adapters.svc.cluster.local";

function rulesAndPaths(result: { violations: readonly { rule: string; path: string }[] }): [string, string][] {
  return result.violations.map((violation) => [violation.rule, violation.path]);
}

function sorted(indexes: readonly number[]): number[] {
  return [...indexes].sort((a, b) => a - b);
}

describe("checkBindings: a valid binding", () => {
  it("passes one valid entry with no history", () => {
    expect(checkBindings([entry({ major: 1 })], [], NOW)).toEqual({ ok: true, violations: [], rejected: [] });
  });

  it("does not check an entry with no intelligenceAdapter (lookup fails it closed instead)", () => {
    const entries = [entry({ major: 1, adapter: null }), entry({ major: 2, deploymentId: "dep-2", adapter: null })];
    expect(checkBindings(entries, [], NOW)).toEqual({ ok: true, violations: [], rejected: [] });
  });
});

describe("checkBindings: BINDING_ENDPOINT_SUFFIX (contract §2, §3 Versioning; II-AC-024)", () => {
  // The suffix is read from the URL path, so a query string or fragment after /v1 does not move it.
  it.each([`${HOST}/knowledge/v1`, `${HOST}/v1`, "http://10.0.0.7:8080/kp/v1", `${HOST}/knowledge/v1?trace=on`])(
    "passes the endpoint %s",
    (endpoint) => {
      expect(checkBindings([entry({ major: 1, adapter: { endpoint } })], [], NOW).ok).toBe(true);
    },
  );

  it.each([
    ["a trailing slash", `${HOST}/knowledge/v1/`],
    ["another contract major", `${HOST}/knowledge/v2`],
    ["a longer number", `${HOST}/knowledge/v10`],
    ["no slash before the version", `${HOST}/knowledge-v1`],
    ["no version", `${HOST}/knowledge`],
    ["no path", HOST],
  ])("fails an endpoint with %s", (_label, endpoint) => {
    const result = checkBindings([entry({ major: 1, adapter: { endpoint } })], [], NOW);
    expect(rulesAndPaths(result)).toEqual([["BINDING_ENDPOINT_SUFFIX", "/0/intelligenceAdapter/endpoint"]]);
    expect(result.rejected).toEqual([0]);
  });

  it.each([
    ["text that is not a URL", "not a url"],
    ["a relative path", "/knowledge/v1"],
    ["an empty string", ""],
  ])("fails an endpoint that does not parse as a URL: %s", (_label, endpoint) => {
    const result = checkBindings([entry({ major: 1, adapter: { endpoint } })], [], NOW);
    expect(rulesAndPaths(result)).toEqual([["BINDING_ENDPOINT_SUFFIX", "/0/intelligenceAdapter/endpoint"]]);
    expect(result.rejected).toEqual([0]);
  });

  it("takes the suffix from the binding's contractVersion: contractVersion 2 with a /v1 endpoint fails", () => {
    const result = checkBindings([entry({ major: 1, adapter: { contractVersion: "2" } })], [], NOW);
    expect(rulesAndPaths(result)).toContainEqual(["BINDING_ENDPOINT_SUFFIX", "/0/intelligenceAdapter/endpoint"]);
  });
});

describe("checkBindings: BINDING_SHARED_ADDRESS (contract §2, §3 Versioning; II-AC-024)", () => {
  it("fails two majors of one specKey on one address, rejecting both", () => {
    const entries = [
      entry({ major: 1, deploymentId: "dep-1", adapter: { adapterId: "kp-one", endpoint: `${HOST}/kp/v1` } }),
      entry({ major: 2, deploymentId: "dep-2", adapter: { adapterId: "kp-two", endpoint: `${HOST}/kp/v1` } }),
    ];
    const result = checkBindings(entries, [], NOW);
    expect(rulesAndPaths(result)).toEqual([
      ["BINDING_SHARED_ADDRESS", "/0/intelligenceAdapter/endpoint"],
      ["BINDING_SHARED_ADDRESS", "/1/intelligenceAdapter/endpoint"],
    ]);
    expect(sorted(result.rejected)).toEqual([0, 1]);
  });

  it("counts the specKey default as a major: a default and a major on one address both fail", () => {
    const entries = [
      entry({ deploymentId: "dep-0", adapter: { adapterId: "kp-default", endpoint: `${HOST}/kp/v1` } }),
      entry({ major: 2, deploymentId: "dep-2", adapter: { adapterId: "kp-two", endpoint: `${HOST}/kp/v1` } }),
    ];
    const result = checkBindings(entries, [], NOW);
    expect(result.violations.map((violation) => violation.rule)).toEqual([
      "BINDING_SHARED_ADDRESS",
      "BINDING_SHARED_ADDRESS",
    ]);
    expect(sorted(result.rejected)).toEqual([0, 1]);
  });

  it("compares origin plus path: two endpoints that differ only in the query string share an address", () => {
    const entries = [
      entry({ major: 1, deploymentId: "dep-1", adapter: { adapterId: "kp-one", endpoint: `${HOST}/kp/v1?major=1` } }),
      entry({ major: 2, deploymentId: "dep-2", adapter: { adapterId: "kp-two", endpoint: `${HOST}/kp/v1?major=2` } }),
    ];
    const result = checkBindings(entries, [], NOW);
    expect(rulesAndPaths(result)).toEqual([
      ["BINDING_SHARED_ADDRESS", "/0/intelligenceAdapter/endpoint"],
      ["BINDING_SHARED_ADDRESS", "/1/intelligenceAdapter/endpoint"],
    ]);
    expect(sorted(result.rejected)).toEqual([0, 1]);
  });

  it("rejects one address even when the same deployment serves both majors", () => {
    const entries = [
      entry({ major: 1, deploymentId: "dep-1", adapter: { endpoint: `${HOST}/kp/v1` } }),
      entry({ major: 2, deploymentId: "dep-1", adapter: { endpoint: `${HOST}/kp/v1` } }),
    ];
    const result = checkBindings(entries, [], NOW);
    expect(result.violations.map((violation) => violation.rule)).toEqual([
      "BINDING_SHARED_ADDRESS",
      "BINDING_SHARED_ADDRESS",
    ]);
  });

  it("passes two addresses on one host", () => {
    const entries = [
      entry({ major: 1, deploymentId: "dep-1", adapter: { adapterId: "kp-one", endpoint: `${HOST}/major-1/v1` } }),
      entry({ major: 2, deploymentId: "dep-2", adapter: { adapterId: "kp-two", endpoint: `${HOST}/major-2/v1` } }),
    ];
    expect(checkBindings(entries, [], NOW)).toEqual({ ok: true, violations: [], rejected: [] });
  });

  it("passes one path on two origins (another port)", () => {
    const entries = [
      entry({ major: 1, deploymentId: "dep-1", adapter: { adapterId: "kp-one", endpoint: `${HOST}/kp/v1` } }),
      entry({ major: 2, deploymentId: "dep-2", adapter: { adapterId: "kp-two", endpoint: `${HOST}:8443/kp/v1` } }),
    ];
    expect(checkBindings(entries, [], NOW).ok).toBe(true);
  });

  it("compares addresses within one specKey only", () => {
    const entries = [
      entry({ specKey: SPEC, major: 1, deploymentId: "dep-1", adapter: { endpoint: `${HOST}/kp/v1` } }),
      entry({ specKey: "other-spec", major: 1, deploymentId: "dep-1", adapter: { endpoint: `${HOST}/kp/v1` } }),
    ];
    expect(checkBindings(entries, [], NOW).ok).toBe(true);
  });
});

describe("checkBindings: BINDING_HOSTING (contract §2, §3 Authentication; II-AC-024)", () => {
  it.each(["option-b", "Option-A", ""])("fails hosting %j", (hosting) => {
    const result = checkBindings([entry({ major: 1, adapter: { hosting } })], [], NOW);
    expect(rulesAndPaths(result)).toEqual([["BINDING_HOSTING", "/0/intelligenceAdapter/hosting"]]);
    expect(result.rejected).toEqual([0]);
  });
});

describe("checkBindings: BINDING_ADAPTER_ID_FORMAT (contract §2; II-AC-025)", () => {
  it.each(["a", "kp1", "hospital-kp-adapter-2"])("passes the adapterId %j", (adapterId) => {
    expect(checkBindings([entry({ major: 1, adapter: { adapterId } })], [], NOW).ok).toBe(true);
  });

  it.each([
    ["upper case", "Hospital-KP"],
    ["a trailing hyphen", "hospital-kp-"],
    ["a leading hyphen", "-hospital-kp"],
    ["a double hyphen", "hospital--kp"],
    ["an underscore", "hospital_kp"],
    ["a space", "hospital kp"],
    ["nothing", ""],
  ])("fails an adapterId with %s", (_label, adapterId) => {
    const result = checkBindings([entry({ major: 1, adapter: { adapterId } })], [], NOW);
    expect(rulesAndPaths(result)).toEqual([["BINDING_ADAPTER_ID_FORMAT", "/0/intelligenceAdapter/adapterId"]]);
    expect(result.rejected).toEqual([0]);
  });
});

describe("checkBindings: BINDING_ADAPTER_ID_DUPLICATE (contract §2; II-AC-025)", () => {
  it("fails two entries with one adapterId and different deployments, rejecting both", () => {
    const entries = [
      entry({ specKey: SPEC, major: 1, deploymentId: "dep-1", adapter: { adapterId: "kp", endpoint: `${HOST}/a/v1` } }),
      entry({
        specKey: "other-spec",
        major: 1,
        deploymentId: "dep-2",
        adapter: { adapterId: "kp", endpoint: `${HOST}/b/v1` },
      }),
    ];
    const result = checkBindings(entries, [], NOW);
    expect(rulesAndPaths(result)).toEqual([
      ["BINDING_ADAPTER_ID_DUPLICATE", "/0/intelligenceAdapter/adapterId"],
      ["BINDING_ADAPTER_ID_DUPLICATE", "/1/intelligenceAdapter/adapterId"],
    ]);
    expect(sorted(result.rejected)).toEqual([0, 1]);
  });

  it("fails an adapterId held by an active deployment in the history", () => {
    const history = [deployment({ deploymentId: "dep-other", adapterId: "hospital-kp-adapter" })];
    const result = checkBindings([entry({ major: 1, deploymentId: "dep-1" })], history, NOW);
    expect(rulesAndPaths(result)).toEqual([["BINDING_ADAPTER_ID_DUPLICATE", "/0/intelligenceAdapter/adapterId"]]);
    expect(result.rejected).toEqual([0]);
  });

  it("passes the same adapterId on entries of the same deployment", () => {
    const entries = [
      entry({ major: 1, deploymentId: "dep-1", adapter: { endpoint: `${HOST}/major-1/v1` } }),
      entry({ major: 2, deploymentId: "dep-1", adapter: { endpoint: `${HOST}/major-2/v1` } }),
    ];
    expect(checkBindings(entries, [], NOW).ok).toBe(true);
  });

  it("passes an active history record of the entry's own deployment", () => {
    const history = [deployment({ deploymentId: "dep-1", adapterId: "hospital-kp-adapter" })];
    expect(checkBindings([entry({ major: 1, deploymentId: "dep-1" })], history, NOW).ok).toBe(true);
  });

  it("passes an active history record with another adapterId", () => {
    const history = [deployment({ deploymentId: "dep-other", adapterId: "another-kp-adapter" })];
    expect(checkBindings([entry({ major: 1, deploymentId: "dep-1" })], history, NOW).ok).toBe(true);
  });
});

describe("checkBindings: BINDING_ADAPTER_ID_REUSE_WINDOW, 3,720 s (contract §2; II-AC-025)", () => {
  // One token lifetime (one hour) plus 120 seconds after the previous adapter was unbound.
  const unbound = [deployment({ deploymentId: "dep-old", adapterId: "hospital-kp-adapter", unboundAt: UNBOUND_AT })];

  it.each([0, 1, 3600, 3719, 3719.5])("rejects reuse %s s after the previous adapter was unbound", (seconds) => {
    const result = checkBindings([entry({ major: 1, deploymentId: "dep-new" })], unbound, afterUnbound(seconds));
    expect(rulesAndPaths(result)).toEqual([["BINDING_ADAPTER_ID_REUSE_WINDOW", "/0/intelligenceAdapter/adapterId"]]);
    expect(result.rejected).toEqual([0]);
  });

  it.each([3720, 3721, 86400])("accepts reuse %s s after the previous adapter was unbound", (seconds) => {
    const result = checkBindings([entry({ major: 1, deploymentId: "dep-new" })], unbound, afterUnbound(seconds));
    expect(result).toEqual({ ok: true, violations: [], rejected: [] });
  });

  it("compares instants, not text: unboundAt with a +10:00 offset and now in UTC", () => {
    const history = [
      deployment({ deploymentId: "dep-old", adapterId: "hospital-kp-adapter", unboundAt: "2026-12-03T20:00:00+10:00" }),
    ];
    const at = (now: string) => checkBindings([entry({ major: 1, deploymentId: "dep-new" })], history, now);
    expect(at("2026-12-03T11:01:59Z").rejected).toEqual([0]);
    expect(at("2026-12-03T11:02:00Z").ok).toBe(true);
  });

  it("passes the same deployment bound again inside the window", () => {
    const history = [deployment({ deploymentId: "dep-1", adapterId: "hospital-kp-adapter", unboundAt: UNBOUND_AT })];
    expect(checkBindings([entry({ major: 1, deploymentId: "dep-1" })], history, afterUnbound(10)).ok).toBe(true);
  });

  it("passes another adapterId unbound inside the window", () => {
    const history = [deployment({ deploymentId: "dep-old", adapterId: "another-kp-adapter", unboundAt: UNBOUND_AT })];
    expect(checkBindings([entry({ major: 1, deploymentId: "dep-new" })], history, afterUnbound(10)).ok).toBe(true);
  });
});

// CR-002. The reuse window guards against token replay, so it must not depend on the host's date
// parser: `now` and an applicable `unboundAt` must be strict RFC 3339 instants,
// YYYY-MM-DDThh:mm:ss[.fraction] with Z or ±hh:mm (T and Z in either case), naming a real calendar
// instant. Anything else rejects the entry under BINDING_ADAPTER_ID_REUSE_WINDOW. Each history below
// is set so that a lenient parse of the bad value would land outside the window and accept the reuse.
const NOT_RFC_3339 = [
  ["a date only", "2026-12-03"],
  ["a locale date", "12/03/2026"],
  ["a space and no offset", "2026-12-03 10:00:00"],
  ["a number", "0"],
  ["no offset", "2026-12-03T11:02:00"],
  ["no seconds", "2026-12-03T11:02Z"],
  ["an offset with no colon", "2026-12-03T11:02:00+1000"],
  ["an RFC 1123 date", "Thu, 03 Dec 2026 11:02:00 GMT"],
  ["an extended year", "+002026-12-03T11:02:00Z"],
  ["February 30", "2026-02-30T10:00:00Z"],
  ["February 29 in a common year", "2026-02-29T10:00:00Z"],
  ["April 31", "2026-04-31T10:00:00Z"],
  ["hour 24", "2026-12-03T24:00:00Z"],
  ["hour 25", "2026-12-03T25:00:00Z"],
  ["minute 60", "2026-12-03T10:60:00Z"],
  ["month 13", "2026-13-01T10:00:00Z"],
  ["an offset hour of 25", "2026-12-03T11:02:00+25:00"],
  ["surrounding space", " 2026-12-03T11:02:00Z "],
  ["an empty string", ""],
  // Added at the GREEN re-check, where each of these survived as a mutant.
  ["a space instead of T, with an offset", "2026-12-03 11:02:00Z"],
  ["an offset minute of 60", "2026-12-03T11:02:00+10:60"],
  // A leap second is refused, failing closed (the developer's choice).
  ["a leap second", "2026-12-31T23:59:60Z"],
] as const;

describe("checkBindings: strict RFC 3339 instants for the reuse window (CR-002; contract §2; II-AC-025)", () => {
  const REUSE = [["BINDING_ADAPTER_ID_REUSE_WINDOW", "/0/intelligenceAdapter/adapterId"]];

  it.each(NOT_RFC_3339)("rejects the reuse when now is %s (%j)", (_label, now) => {
    const history = [
      deployment({ deploymentId: "dep-old", adapterId: "hospital-kp-adapter", unboundAt: "1999-01-01T00:00:00Z" }),
    ];
    const result = checkBindings([entry({ major: 1, deploymentId: "dep-new" })], history, now);
    expect(rulesAndPaths(result)).toEqual(REUSE);
    expect(result.rejected).toEqual([0]);
  });

  it.each(NOT_RFC_3339)("rejects the reuse when unboundAt is %s (%j)", (_label, unboundAt) => {
    const history = [deployment({ deploymentId: "dep-old", adapterId: "hospital-kp-adapter", unboundAt })];
    const result = checkBindings([entry({ major: 1, deploymentId: "dep-new" })], history, "2027-06-01T00:00:00Z");
    expect(rulesAndPaths(result)).toEqual(REUSE);
    expect(result.rejected).toEqual([0]);
  });

  it.each([
    ["lowercase t and z", "2026-12-03t10:00:00z", "2026-12-03t11:02:00z"],
    ["nine fraction digits", "2026-12-03T10:00:00.123456789Z", "2026-12-03T11:02:00.123456789Z"],
    ["two different offsets", "2026-12-03T20:00:00+10:00", "2026-12-03T06:02:00-05:00"],
    ["a +00:00 offset", "2026-12-03T10:00:00+00:00", "2026-12-03T11:02:00Z"],
    ["a leap day", "2028-02-29T10:00:00Z", "2028-02-29T11:02:00Z"],
  ])("accepts reuse exactly 3,720 s later with %s", (_label, unboundAt, now) => {
    const history = [deployment({ deploymentId: "dep-old", adapterId: "hospital-kp-adapter", unboundAt })];
    expect(checkBindings([entry({ major: 1, deploymentId: "dep-new" })], history, now)).toEqual({
      ok: true,
      violations: [],
      rejected: [],
    });
  });

  it("compares fractions of a second: 3,719.8 s is rejected though the whole seconds differ by 3,720", () => {
    const history = [
      deployment({ deploymentId: "dep-old", adapterId: "hospital-kp-adapter", unboundAt: "2026-12-03T10:00:00.7Z" }),
    ];
    const at = (now: string) => checkBindings([entry({ major: 1, deploymentId: "dep-new" })], history, now);
    expect(rulesAndPaths(at("2026-12-03T11:02:00.5Z"))).toEqual(REUSE);
    expect(at("2026-12-03T11:02:00.70Z").ok).toBe(true);
  });

  it("still measures the window on valid offsets: 3,719 s later across two offsets is rejected", () => {
    const history = [
      deployment({ deploymentId: "dep-old", adapterId: "hospital-kp-adapter", unboundAt: "2026-12-03T20:00:00+10:00" }),
    ];
    const result = checkBindings([entry({ major: 1, deploymentId: "dep-new" })], history, "2026-12-03T06:01:59-05:00");
    expect(rulesAndPaths(result)).toEqual(REUSE);
  });

  it("checks only an applicable unboundAt: another adapterId's or the same deployment's bad value plays no part", () => {
    const history = [
      deployment({ deploymentId: "dep-old", adapterId: "another-kp-adapter", unboundAt: "2026-12-03" }),
      deployment({ deploymentId: "dep-new", adapterId: "hospital-kp-adapter", unboundAt: "12/03/2026" }),
    ];
    expect(checkBindings([entry({ major: 1, deploymentId: "dep-new" })], history, NOW).ok).toBe(true);
  });
});

describe("checkBindings result (design: rejected indexes, stable order, pure)", () => {
  it("rejects only the failing entries", () => {
    const entries = [
      entry({ major: 1, deploymentId: "dep-1", adapter: { adapterId: "kp-one", endpoint: `${HOST}/one/v1` } }),
      entry({
        major: 2,
        deploymentId: "dep-2",
        adapter: { adapterId: "kp-two", endpoint: `${HOST}/two/v1`, hosting: "option-b" },
      }),
      entry({ major: 3, deploymentId: "dep-3", adapter: { adapterId: "kp-three", endpoint: `${HOST}/three/v1` } }),
    ];
    const result = checkBindings(entries, [], NOW);
    expect(result.ok).toBe(false);
    expect(result.rejected).toEqual([1]);
  });

  it("indexes the entries as given: an entry with no intelligenceAdapter keeps its place", () => {
    const entries = [
      entry({ major: 1, deploymentId: "dep-1", adapter: null }),
      entry({ major: 2, deploymentId: "dep-2", adapter: { endpoint: `${HOST}/two/v1`, hosting: "option-b" } }),
    ];
    const result = checkBindings(entries, [], NOW);
    expect(rulesAndPaths(result)).toEqual([["BINDING_HOSTING", "/1/intelligenceAdapter/hosting"]]);
    expect(result.rejected).toEqual([1]);
  });

  it("orders the violations of one entry by rule id", () => {
    const adapter = { adapterId: "Bad_Id", hosting: "option-b", endpoint: `${HOST}/kp/v1/` };
    expect(rulesAndPaths(checkBindings([entry({ major: 1, adapter })], [], NOW))).toEqual([
      ["BINDING_ENDPOINT_SUFFIX", "/0/intelligenceAdapter/endpoint"],
      ["BINDING_HOSTING", "/0/intelligenceAdapter/hosting"],
      ["BINDING_ADAPTER_ID_FORMAT", "/0/intelligenceAdapter/adapterId"],
    ]);
  });

  it("orders violations by rule id before path, across entries", () => {
    const entries = [
      entry({
        major: 1,
        deploymentId: "dep-1",
        adapter: { adapterId: "kp-one", endpoint: `${HOST}/one/v1`, hosting: "option-b" },
      }),
      entry({ major: 2, deploymentId: "dep-2", adapter: { adapterId: "kp-two", endpoint: `${HOST}/two/v1/` } }),
    ];
    const result = checkBindings(entries, [], NOW);
    expect(rulesAndPaths(result)).toEqual([
      ["BINDING_ENDPOINT_SUFFIX", "/1/intelligenceAdapter/endpoint"],
      ["BINDING_HOSTING", "/0/intelligenceAdapter/hosting"],
    ]);
    expect(sorted(result.rejected)).toEqual([0, 1]);
  });

  it("does not mutate its inputs", () => {
    const entries = deepFreeze([
      entry({ major: 1, deploymentId: "dep-new", adapter: { hosting: "option-b" } }),
      entry({ major: 2, deploymentId: "dep-new", adapter: { endpoint: `${HOST}/major-2/v1` } }),
    ]);
    const history = deepFreeze([
      deployment({ deploymentId: "dep-old", adapterId: "hospital-kp-adapter", unboundAt: UNBOUND_AT }),
    ]);
    expect(() => checkBindings(entries, history, afterUnbound(5))).not.toThrow();
  });
});

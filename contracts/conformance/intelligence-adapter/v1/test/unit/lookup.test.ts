// selectBinding: the adapter lookup by major track. Order: parse the major from the version; an
// entry with that specKey and major wins; otherwise the specKey default (no major); then the
// `rejected` and intelligenceAdapter checks. Every failure fails closed with KNOWLEDGE_LOOKUP_ERROR.
// Backing: contract section 2 (Lookup and binding); II-AC-022, II-AC-023, II-AC-024, II-AC-025,
// II-AC-027.
import { describe, expect, it } from "vitest";
import { selectBinding } from "../../src/lookup.ts";
import { entry } from "../cases/bindings.ts";
import { deepFreeze } from "../cases/repo.ts";

const SPEC = "hospital-surgical-slice-spec";
const HOST = "https://hospital-kp-adapter.kp-adapters.svc.cluster.local";

function failClosed(rule: string): unknown {
  return { kind: "fail-closed", reason: "KNOWLEDGE_LOOKUP_ERROR", rule };
}

// Index 0: the major-1 entry. Index 1: the specKey default. Index 2: another specKey's major 2.
function entries() {
  return [
    entry({
      specKey: SPEC,
      major: 1,
      deploymentId: "dep-1",
      adapter: { adapterId: "kp-one", endpoint: `${HOST}/one/v1` },
    }),
    entry({
      specKey: SPEC,
      deploymentId: "dep-0",
      adapter: { adapterId: "kp-default", endpoint: `${HOST}/default/v1` },
    }),
    entry({
      specKey: "other-spec",
      major: 2,
      deploymentId: "dep-x",
      adapter: { adapterId: "kp-x", endpoint: `${HOST}/x/v1` },
    }),
  ];
}

describe("selectBinding: the major track (contract §2; II-AC-022)", () => {
  it("selects the entry for the specKey and major over the specKey default", () => {
    const all = entries();
    expect(selectBinding(all, [], SPEC, "1.20")).toEqual({ kind: "bound", entry: all[0] });
  });

  it("keeps the binding across a minor version change", () => {
    const all = entries();
    expect(selectBinding(all, [], SPEC, "1.1")).toEqual({ kind: "bound", entry: all[0] });
    expect(selectBinding(all, [], SPEC, "1.99")).toEqual({ kind: "bound", entry: all[0] });
  });

  it("selects the specKey default for a major with no entry of its own", () => {
    const all = entries();
    expect(selectBinding(all, [], SPEC, "3.1")).toEqual({ kind: "bound", entry: all[1] });
  });

  it("reads the whole number before the first dot: version 10.1 selects major 10, not major 1", () => {
    const all = [
      entry({
        specKey: SPEC,
        major: 1,
        deploymentId: "dep-1",
        adapter: { adapterId: "kp-one", endpoint: `${HOST}/one/v1` },
      }),
      entry({
        specKey: SPEC,
        major: 10,
        deploymentId: "dep-10",
        adapter: { adapterId: "kp-ten", endpoint: `${HOST}/ten/v1` },
      }),
    ];
    expect(selectBinding(all, [], SPEC, "10.1")).toEqual({ kind: "bound", entry: all[1] });
  });
});

describe("selectBinding: LOOKUP_NO_BINDING, no fallback (contract §2; II-AC-023)", () => {
  it("fails closed for a major with no entry and no specKey default, never using another major's entry", () => {
    const all = [
      entry({
        specKey: SPEC,
        major: 1,
        deploymentId: "dep-1",
        adapter: { adapterId: "kp-one", endpoint: `${HOST}/one/v1` },
      }),
      entry({
        specKey: SPEC,
        major: 2,
        deploymentId: "dep-2",
        adapter: { adapterId: "kp-two", endpoint: `${HOST}/two/v1` },
      }),
    ];
    expect(selectBinding(all, [], SPEC, "3.1")).toEqual(failClosed("LOOKUP_NO_BINDING"));
  });

  it("never uses another specKey's entry for the same major", () => {
    const all = entries().filter((candidate) => candidate.specKey === "other-spec");
    expect(selectBinding(all, [], SPEC, "2.1")).toEqual(failClosed("LOOKUP_NO_BINDING"));
  });

  it("fails closed for a specKey with no entries", () => {
    expect(selectBinding(entries(), [], "unknown-spec", "1.1")).toEqual(failClosed("LOOKUP_NO_BINDING"));
    expect(selectBinding([], [], SPEC, "1.1")).toEqual(failClosed("LOOKUP_NO_BINDING"));
  });
});

describe("selectBinding: LOOKUP_NO_ADAPTER (contract §2; II-AC-023)", () => {
  it("fails closed when the major's entry has no intelligenceAdapter", () => {
    const all = [entry({ specKey: SPEC, major: 1, deploymentId: "dep-1", adapter: null })];
    expect(selectBinding(all, [], SPEC, "1.1")).toEqual(failClosed("LOOKUP_NO_ADAPTER"));
  });

  it("fails closed when the serving specKey default has no intelligenceAdapter", () => {
    const all = [entry({ specKey: SPEC, deploymentId: "dep-0", adapter: null })];
    expect(selectBinding(all, [], SPEC, "4.2")).toEqual(failClosed("LOOKUP_NO_ADAPTER"));
  });

  it("does not fall through to the default when the major's entry has no intelligenceAdapter", () => {
    const all = entries();
    const withoutAdapter = [entry({ specKey: SPEC, major: 1, deploymentId: "dep-1", adapter: null }), all[1], all[2]];
    expect(selectBinding(withoutAdapter, [], SPEC, "1.20")).toEqual(failClosed("LOOKUP_NO_ADAPTER"));
  });
});

describe("selectBinding: LOOKUP_BINDING_REJECTED, fails closed as if it had none (contract §2; II-AC-024, II-AC-025)", () => {
  it("fails closed for a rejected major entry, with no fall-through to the specKey default", () => {
    expect(selectBinding(entries(), [0], SPEC, "1.20")).toEqual(failClosed("LOOKUP_BINDING_REJECTED"));
  });

  it("fails closed for a rejected specKey default serving a major with no entry", () => {
    expect(selectBinding(entries(), [1], SPEC, "3.1")).toEqual(failClosed("LOOKUP_BINDING_REJECTED"));
  });

  it("is not affected by another entry's rejection", () => {
    const all = entries();
    expect(selectBinding(all, [1, 2], SPEC, "1.20")).toEqual({ kind: "bound", entry: all[0] });
    expect(selectBinding(all, [0, 2], SPEC, "3.1")).toEqual({ kind: "bound", entry: all[1] });
  });
});

describe("selectBinding: LOOKUP_VERSION_INVALID, no selection (contract §2; II-AC-027)", () => {
  it.each(["1", "0.1", "1.0", "a.b", "1.2.3", "", "1.", ".1"])("fails closed for version %j", (version) => {
    expect(selectBinding(entries(), [], SPEC, version)).toEqual(failClosed("LOOKUP_VERSION_INVALID"));
  });

  it("checks the version before the lookup: an invalid version with no entries is LOOKUP_VERSION_INVALID", () => {
    expect(selectBinding([], [], SPEC, "0.1")).toEqual(failClosed("LOOKUP_VERSION_INVALID"));
  });
});

describe("selectBinding result (design: pure)", () => {
  it("does not mutate its inputs", () => {
    const all = deepFreeze(entries());
    const rejected = deepFreeze([0]);
    expect(() => selectBinding(all, rejected, SPEC, "1.20")).not.toThrow();
    expect(() => selectBinding(all, [], SPEC, "3.1")).not.toThrow();
  });
});

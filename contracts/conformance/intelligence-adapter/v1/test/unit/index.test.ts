// index.ts re-exports the public API of the design, so the live-adapter suites of #878 parts (b)
// and (c) can reuse the same checkers.
import { describe, expect, it } from "vitest";
import * as api from "../../src/index.ts";

describe("public API (design: Public API)", () => {
  it.each([
    "createSchemaSet",
    "loadSchemaSet",
    "checkRequest",
    "checkResponseSchema",
    "checkPair",
    "checkBindings",
    "selectBinding",
  ])("index.ts exports the function %s", (name) => {
    expect(typeof (api as Record<string, unknown>)[name]).toBe("function");
  });
});

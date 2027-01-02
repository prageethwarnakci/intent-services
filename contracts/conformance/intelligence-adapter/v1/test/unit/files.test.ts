// readJsonFile decodes each file as strict UTF-8 (CR-009): invalid bytes are a JsonFileError, which
// the CLI turns into exit 2, never a silent U+FFFD replacement. Valid multi-byte characters must
// still read unchanged, including one split across a read chunk, so the fix cannot over-reject.
// Backing: design, CLI (strict UTF-8 decoding, the byte order mark included).
// readJsonFile also refuses input nested deeper than 64 levels of objects and arrays, the root
// counting as 1. Depth is not a rule: deeper input is an input error. Backing: design, Schema versus
// harness (response nesting); contract section 8 (Size, depth and time); II-AC-051 for II MS.
// readJsonFile's size limit is 4,194,304 bytes (4 MiB, the contract's default for the II MS
// response size cap): no file at or below it is refused for its size alone; the JSON, depth and
// UTF-8 rules above still apply. Backing: contract section 8 (the size cap); design of
// test-intelligence-adapter-harness-case-ids-size-cap, Byte limit.
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import { BYTE_LIMIT, DEPTH_LIMIT, JsonFileError, nestingDepth, readJsonFile } from "../../src/files.ts";

const MARKER = "MARKER-BODY-VALUE-3381";

/** Byte sequences that are not UTF-8, each placed right before a string's closing quote. */
const NOT_UTF_8 = [
  ["a bad leading byte", [0xff]],
  ["a bad continuation byte", [0xc3, 0x28]],
  ["a truncated multi-byte sequence", [0xe2, 0x82]],
] as const;

let tempDirs: string[] = [];
afterEach(() => {
  for (const dir of tempDirs) rmSync(dir, { recursive: true, force: true });
  tempDirs = [];
});

function fileOf(bytes: Buffer): string {
  const dir = mkdtempSync(join(tmpdir(), "ia-conformance-utf8-"));
  tempDirs.push(dir);
  const path = join(dir, "body.json");
  writeFileSync(path, bytes);
  return path;
}

describe("readJsonFile: at most 4,194,304 bytes, the default II MS response size cap (design: Byte limit)", () => {
  it("sets the limit at 4,194,304 bytes", () => {
    expect(BYTE_LIMIT).toBe(4_194_304);
  });
});

describe("readJsonFile: strict UTF-8 (CR-009; design: CLI)", () => {
  it.each(NOT_UTF_8)("rejects %s with a JsonFileError naming the file and quoting none of it", async (_label, bad) => {
    const bytes = Buffer.concat([Buffer.from(`{"text":"${MARKER} `), Buffer.from(bad), Buffer.from('"}')]);
    // Only the encoding is wrong: decoded leniently, the text is valid JSON.
    expect(() => JSON.parse(bytes.toString("utf8")) as unknown).not.toThrow();
    const error: unknown = await readJsonFile(fileOf(bytes), "body.json").then(
      () => undefined,
      (reason: unknown) => reason,
    );
    expect(error).toBeInstanceOf(JsonFileError);
    expect((error as Error).message).toContain("body.json");
    expect((error as Error).message).not.toContain(MARKER);
  });

  // Guard for `ignoreBOM: true`: passes today, and fails if the fix lets the decoder strip the BOM.
  it("rejects a file that starts with a UTF-8 BOM with a JsonFileError (guards ignoreBOM: true)", async () => {
    const bytes = Buffer.concat([Buffer.from([0xef, 0xbb, 0xbf]), Buffer.from(`{"text":"${MARKER}"}`)]);
    const error: unknown = await readJsonFile(fileOf(bytes), "body.json").then(
      () => undefined,
      (reason: unknown) => reason,
    );
    expect(error).toBeInstanceOf(JsonFileError);
    expect((error as Error).message).toContain("body.json");
    expect((error as Error).message).not.toContain(MARKER);
  });

  it("reads two-, three- and four-byte characters unchanged", async () => {
    const text = "é ü € 日本 😀";
    await expect(readJsonFile(fileOf(Buffer.from(JSON.stringify({ text }))), "body.json")).resolves.toEqual({ text });
  });

  it.each([
    ["€", 3],
    ["😀", 4],
  ])("reads a %s split across the 65,536-byte read boundary unchanged", async (char, size) => {
    const prefix = '{"pad":"';
    const fill = "a".repeat(65_535 - prefix.length);
    const text = `${prefix}${fill}${char}"}`;
    // The character starts at byte 65,535 and ends past byte 65,536.
    expect(Buffer.byteLength(`${prefix}${fill}`)).toBe(65_535);
    expect(Buffer.byteLength(char)).toBe(size);
    await expect(readJsonFile(fileOf(Buffer.from(text)), "body.json")).resolves.toEqual({ pad: `${fill}${char}` });
  });
});

/** JSON text nested `levels` levels deep, the root counting as 1, with MARKER as the innermost value. */
function nested(levels: number, kind: "object" | "array" | "mixed"): string {
  const open = (level: number): string => (kind === "object" || (kind === "mixed" && level % 2 === 0) ? '{"n":' : "[");
  const close = (level: number): string => (kind === "object" || (kind === "mixed" && level % 2 === 0) ? "}" : "]");
  const levelsBelowRoot = Array.from({ length: levels - 1 }, (_unused, index) => index);
  const innermost = kind === "array" ? `["${MARKER}"]` : `{"m":"${MARKER}"}`;
  return `${levelsBelowRoot.map(open).join("")}${innermost}${levelsBelowRoot.reverse().map(close).join("")}`;
}

describe("readJsonFile: at most 64 levels of nesting, the root counting as 1 (design: response nesting; II-AC-051)", () => {
  it("sets the limit at 64", () => {
    expect(DEPTH_LIMIT).toBe(64);
  });

  it.each([
    ["an empty object", {}, 1],
    ["an empty array", [], 1],
    ["an object of scalars: scalars add no level", { a: 1, b: "x", c: null }, 1],
    ["an object in an object", { a: {} }, 2],
    ["an object in an array in an array", [[{}]], 3],
  ])("measures %s as %i", (_label, value, depth) => {
    expect(nestingDepth(value, DEPTH_LIMIT)).toBe(depth);
  });

  it.each(["object", "array", "mixed"] as const)("builds %s nesting at the depth it is asked for", (kind) => {
    for (const levels of [1, 2, 64, 65]) {
      expect(nestingDepth(JSON.parse(nested(levels, kind)) as unknown, 1_000), `${kind} ${String(levels)}`).toBe(
        levels,
      );
    }
  });

  it.each(["object", "array", "mixed"] as const)("reads %s nesting of exactly 64 levels", async (kind) => {
    const text = nested(64, kind);
    await expect(readJsonFile(fileOf(Buffer.from(text)), "body.json")).resolves.toEqual(JSON.parse(text));
  });

  it.each(["object", "array", "mixed"] as const)(
    "rejects %s nesting of 65 levels with a JsonFileError naming the file and quoting none of it",
    async (kind) => {
      const error: unknown = await readJsonFile(fileOf(Buffer.from(nested(65, kind))), "body.json").then(
        () => undefined,
        (reason: unknown) => reason,
      );
      expect(error).toBeInstanceOf(JsonFileError);
      expect((error as Error).message).toContain("body.json");
      expect((error as Error).message).not.toContain(MARKER);
    },
  );

  it("rejects 5,000 levels with a JsonFileError, not a stack overflow", async () => {
    const error: unknown = await readJsonFile(fileOf(Buffer.from(nested(5_000, "mixed"))), "body.json").then(
      () => undefined,
      (reason: unknown) => reason,
    );
    expect(error).toBeInstanceOf(JsonFileError);
  });

  it("stops counting once past the limit: nestingDepth reports limit + 1 for anything deeper", () => {
    expect(nestingDepth(JSON.parse(nested(200, "object")) as unknown, DEPTH_LIMIT)).toBe(DEPTH_LIMIT + 1);
  });
});

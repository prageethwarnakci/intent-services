// Bounded reading of the JSON files the harness takes from an operator: schemas, fixtures and the
// expected-failure list. Each file is at most 4,194,304 bytes (4 MiB, the contract's default for
// the II MS response size cap), checked on the file size and on the bytes read, so no file at or
// below that size is refused for its size alone. Each file also has at most 64 levels of nested
// objects and arrays, measured without recursion before any validation, because Ajv validates
// recursively and a deep enough body would overflow the stack. Each file is decoded as strict
// UTF-8, so invalid bytes fail instead of becoming U+FFFD and letting a corrupt file pass. A
// failure names the file and never its content.
import { constants } from "node:fs";
import { open } from "node:fs/promises";

export const BYTE_LIMIT = 4_194_304;
export const DEPTH_LIMIT = 64;

const CHUNK_BYTES = 65_536;

// `fatal` makes invalid UTF-8 an error. `ignoreBOM` keeps a leading byte order mark in the text, so
// JSON parsing refuses it (RFC 8259, section 8.1, allows that) and a conformance check stays strict.
const STRICT_UTF_8 = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true });

/** A JSON file that cannot be used; its message names the file and never quotes its content. */
export class JsonFileError extends Error {}

export interface ReadOptions {
  /** Refuse a symbolic link at the final path component instead of following it. */
  readonly noFollow?: boolean;
}

function reason(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

/**
 * The deepest nesting of objects and arrays in `value`, the root counting as 1, or `limit + 1` as
 * soon as the nesting passes `limit`. Iterative, so any depth is measured safely.
 */
export function nestingDepth(value: unknown, limit: number): number {
  let deepest = 0;
  const pending: { readonly node: unknown; readonly depth: number }[] = [{ node: value, depth: 1 }];
  for (let next = pending.pop(); next !== undefined; next = pending.pop()) {
    const { node, depth } = next;
    if (node === null || typeof node !== "object") continue;
    if (depth > limit) return limit + 1;
    deepest = Math.max(deepest, depth);
    for (const child of Object.values(node)) pending.push({ node: child, depth: depth + 1 });
  }
  return deepest;
}

async function readBounded(path: string | URL, label: string, options: ReadOptions): Promise<Buffer> {
  // The path is the operator's argument, so the harness can run on any copy of the files.
  const flags = options.noFollow === true ? constants.O_RDONLY | constants.O_NOFOLLOW : constants.O_RDONLY;
  // eslint-disable-next-line security/detect-non-literal-fs-filename
  const handle = await open(path, flags).catch((error: unknown) => {
    throw new JsonFileError(`cannot read ${label}: ${reason(error)}`);
  });
  try {
    const info = await handle.stat();
    if (!info.isFile()) throw new JsonFileError(`${label} is not a regular file`);
    if (info.size > BYTE_LIMIT) throw new JsonFileError(`${label} is larger than ${String(BYTE_LIMIT)} bytes`);
    const chunks: Buffer[] = [];
    let total = 0;
    for (;;) {
      const { bytesRead, buffer } = await handle.read(Buffer.alloc(CHUNK_BYTES), 0, CHUNK_BYTES, null);
      if (bytesRead === 0) break;
      total += bytesRead;
      if (total > BYTE_LIMIT) throw new JsonFileError(`${label} is larger than ${String(BYTE_LIMIT)} bytes`);
      chunks.push(buffer.subarray(0, bytesRead));
    }
    return Buffer.concat(chunks, total);
  } finally {
    await handle.close();
  }
}

/**
 * The whole file as text, decoded in one pass over every byte read, so a multi-byte character
 * split across two read chunks decodes correctly.
 */
function decodeUtf8(bytes: Uint8Array, label: string): string {
  try {
    return STRICT_UTF_8.decode(bytes);
  } catch {
    // Neither the decoder's error nor the bytes are passed on: the message names the file only.
    throw new JsonFileError(`${label} is not valid UTF-8`);
  }
}

/**
 * Reads and parses one JSON file within the byte and nesting limits. `label` names the file in
 * error messages.
 */
export async function readJsonFile(path: string | URL, label: string, options: ReadOptions = {}): Promise<unknown> {
  const bytes = await readBounded(path, label, options);
  const text = decodeUtf8(bytes, label);
  let value: unknown;
  try {
    value = JSON.parse(text) as unknown;
  } catch {
    // The parser's message quotes the input, so it is not passed on.
    throw new JsonFileError(`${label} is not valid JSON`);
  }
  if (nestingDepth(value, DEPTH_LIMIT) > DEPTH_LIMIT) {
    throw new JsonFileError(`${label} is nested deeper than ${String(DEPTH_LIMIT)} levels`);
  }
  return value;
}

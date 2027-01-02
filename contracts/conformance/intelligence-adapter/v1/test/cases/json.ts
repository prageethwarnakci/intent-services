// Mutated copies of fixture bodies, addressed by JSON Pointer. Each helper returns a new deep copy
// and leaves its argument unchanged.

function tokens(pointer: string): string[] {
  if (pointer === "") return [];
  if (!pointer.startsWith("/")) throw new Error(`not a JSON Pointer: ${pointer}`);
  return pointer
    .slice(1)
    .split("/")
    .map((token) => token.replaceAll("~1", "/").replaceAll("~0", "~"));
}

function container(node: unknown, token: string): Record<string, unknown> | unknown[] {
  if (node === null || typeof node !== "object") throw new Error(`no container at token ${token}`);
  return node as Record<string, unknown> | unknown[];
}

function step(node: unknown, token: string): unknown {
  const parent = container(node, token);
  return Array.isArray(parent) ? parent[Number(token)] : parent[token];
}

/** The value at `pointer`, or undefined when absent. */
export function valueAt(doc: unknown, pointer: string): unknown {
  let node = doc;
  for (const token of tokens(pointer)) {
    if (node === null || typeof node !== "object") return undefined;
    node = step(node, token);
  }
  return node;
}

/** A copy of `doc` with `value` set at `pointer`; the parent must exist. */
export function withValue<T>(doc: T, pointer: string, value: unknown): T {
  const path = tokens(pointer);
  const last = path.pop();
  if (last === undefined) return structuredClone(value) as T;
  const copy = structuredClone(doc);
  let node: unknown = copy;
  for (const token of path) node = step(node, token);
  const parent = container(node, last);
  if (Array.isArray(parent)) parent[Number(last)] = structuredClone(value);
  else parent[last] = structuredClone(value);
  return copy;
}

/** A copy of `doc` with the member or item at `pointer` removed. */
export function without<T>(doc: T, pointer: string): T {
  const path = tokens(pointer);
  const last = path.pop();
  if (last === undefined) throw new Error("cannot remove the root");
  const copy = structuredClone(doc);
  let node: unknown = copy;
  for (const token of path) node = step(node, token);
  const parent = container(node, last);
  if (Array.isArray(parent)) parent.splice(Number(last), 1);
  else delete parent[last];
  return copy;
}

/** A copy of `doc` with several pointers set, applied in order. */
export function withValues<T>(doc: T, changes: Readonly<Record<string, unknown>>): T {
  let copy = doc;
  for (const [pointer, value] of Object.entries(changes)) copy = withValue(copy, pointer, value);
  return copy;
}

// Read-only access to parsed JSON bodies of unknown shape, JSON Pointer handling, the lowercase
// kebab-case test and control-character escaping for printed text. A checker runs on bodies that may fail their schema, so every read
// tolerates any shape and reads own members only, never inherited ones.

/** The own member `key` of a JSON object, or undefined for any other value. */
export function member(value: unknown, key: string): unknown {
  if (value === null || typeof value !== "object" || Array.isArray(value)) return undefined;
  return Object.getOwnPropertyDescriptor(value, key)?.value;
}

/** The value reached by following `keys` from `value`, or undefined when any step is missing. */
export function memberAt(value: unknown, keys: readonly string[]): unknown {
  return keys.reduce<unknown>((node, key) => member(node, key), value);
}

/** The items of a JSON array, or no items for any other value. */
export function items(value: unknown): readonly unknown[] {
  return Array.isArray(value) ? value : [];
}

/** One JSON Pointer reference token, escaped (RFC 6901). */
export function escapeToken(token: string): string {
  return token.replaceAll("~", "~0").replaceAll("/", "~1");
}

/** A JSON Pointer from unescaped reference tokens. */
export function pointer(...tokens: readonly (string | number)[]): string {
  return tokens.map((token) => `/${escapeToken(String(token))}`).join("");
}

const ARRAY_INDEX = /^(0|[1-9][0-9]*)$/;

/**
 * Orders two JSON Pointers token by token: array indexes numerically, other tokens by code unit,
 * and a pointer before the pointers below it.
 */
export function comparePointers(left: string, right: string): number {
  const a = left.split("/");
  const b = right.split("/");
  for (const [index, segment] of a.entries()) {
    const other = b.at(index);
    if (other === undefined) return 1;
    if (segment === other) continue;
    if (ARRAY_INDEX.test(segment) && ARRAY_INDEX.test(other)) return Number(segment) - Number(other);
    return segment < other ? -1 : 1;
  }
  return a.length - b.length;
}

const KEBAB_PART = /^[a-z0-9]+$/;

/**
 * True for lowercase kebab-case, `^[a-z0-9]+(-[a-z0-9]+)*$`: parts of lowercase letters and digits
 * joined by single hyphens. Tested part by part, so the check stays linear for any input.
 */
export function isLowerKebabCase(text: string): boolean {
  return text.split("-").every((part) => KEBAB_PART.test(part));
}

const NAMED_ESCAPES: ReadonlyMap<string, string> = new Map([
  ["\n", "\\n"],
  ["\r", "\\r"],
  ["\t", "\\t"],
]);

// C0 controls, DEL and C1 controls.
const CONTROL_CHARACTER = /[\u0000-\u001f\u007f-\u009f]/g;

/**
 * `text` with every C0 and C1 control character and DEL escaped as `\n`, `\r`, `\t` or `\u00XX`,
 * so a printed file name or path cannot forge a line or a terminal sequence.
 */
export function escapeControls(text: string): string {
  return text.replace(
    CONTROL_CHARACTER,
    (char) => NAMED_ESCAPES.get(char) ?? `\\u${char.charCodeAt(0).toString(16).padStart(4, "0")}`,
  );
}

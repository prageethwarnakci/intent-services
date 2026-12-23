// selectBinding: the adapter lookup by major track (contract section 2, Lookup and binding). The
// key is the specKey plus the major of the specification version. Every failure fails closed
// with KNOWLEDGE_LOOKUP_ERROR, and the lookup never falls back to another major's entry.
import type { DomainCapabilityEntry, RuleId, Selection } from "./types.ts";

/** `<major>.<minor>`, both whole numbers above 0, as ID MS assigns it. */
const VERSION = /^([1-9][0-9]*)\.[1-9][0-9]*$/;

function failClosed(rule: RuleId): Selection {
  return { kind: "fail-closed", reason: "KNOWLEDGE_LOOKUP_ERROR", rule };
}

/**
 * Selects the entry serving `specKey` at `version`: the entry for that major, otherwise the
 * specKey default. A selected entry that is in `rejected` (indexes from checkBindings) or has no
 * intelligenceAdapter fails closed; neither falls through to the default.
 */
export function selectBinding(
  entries: readonly DomainCapabilityEntry[],
  rejected: readonly number[],
  specKey: string,
  version: string,
): Selection {
  const parsed = VERSION.exec(version);
  if (parsed === null) return failClosed("LOOKUP_VERSION_INVALID");
  const major = Number(parsed[1]);
  const ofSpecKey = entries.map((entry, index) => ({ entry, index })).filter(({ entry }) => entry.specKey === specKey);
  const selected =
    ofSpecKey.find(({ entry }) => entry.major === major) ?? ofSpecKey.find(({ entry }) => entry.major === undefined);
  if (selected === undefined) return failClosed("LOOKUP_NO_BINDING");
  const { entry, index } = selected;
  if (rejected.includes(index)) return failClosed("LOOKUP_BINDING_REJECTED");
  if (entry.intelligenceAdapter === undefined) return failClosed("LOOKUP_NO_ADAPTER");
  return { kind: "bound", entry };
}

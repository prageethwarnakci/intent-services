// checkBindings: binding validation before II MS issues a token (contract section 2, Lookup and
// binding; section 3, Versioning and Authentication). A rejected entry's major track then fails
// closed as if it had no binding (see selectBinding).
import { elapsedAtLeast, type Instant, parseInstant } from "./instant.ts";
import { isLowerKebabCase, pointer } from "./json.ts";
import { toResult } from "./rules.ts";
import type {
  BindingCheckResult,
  DeploymentRecord,
  DomainCapabilityEntry,
  IntelligenceAdapterBinding,
  RuleId,
  Violation,
} from "./types.ts";

/** One token lifetime (one hour) plus the 120 seconds of iat and exp allowance. */
const REUSE_WINDOW_SECONDS = 3_720;

interface BoundEntry {
  readonly index: number;
  readonly specKey: string;
  readonly deploymentId: string;
  readonly adapter: IntelligenceAdapterBinding;
  /** The parsed endpoint, or null when it does not parse as a URL. */
  readonly url: URL | null;
}

type BindingField = "endpoint" | "hosting" | "adapterId";

function boundEntries(entries: readonly DomainCapabilityEntry[]): BoundEntry[] {
  return entries.flatMap((entry, index) => {
    const adapter = entry.intelligenceAdapter;
    if (adapter === undefined) return [];
    const url = URL.parse(adapter.endpoint);
    return [{ index, specKey: entry.specKey, deploymentId: entry.deploymentId, adapter, url }];
  });
}

function endpointSuffixFails(entry: BoundEntry): boolean {
  return entry.url === null || !entry.url.pathname.endsWith(`/v${entry.adapter.contractVersion}`);
}

/** The address of an endpoint: URL origin plus path, ignoring query and fragment. */
function address(url: URL): string {
  return `${url.origin}${url.pathname}`;
}

/** Contract section 2: two majors of one specKey, the default included, never share an address. */
function sharesAddress(entry: BoundEntry, all: readonly BoundEntry[]): boolean {
  const own = entry.url;
  if (own === null) return false;
  return all.some(
    (other) =>
      other.index !== entry.index &&
      other.specKey === entry.specKey &&
      other.url !== null &&
      address(other.url) === address(own),
  );
}

function duplicatesAdapterId(
  entry: BoundEntry,
  all: readonly BoundEntry[],
  history: readonly DeploymentRecord[],
): boolean {
  const { adapterId } = entry.adapter;
  const heldElsewhere = (heldBy: string, deploymentId: string): boolean =>
    heldBy === adapterId && deploymentId !== entry.deploymentId;
  return (
    all.some((other) => heldElsewhere(other.adapter.adapterId, other.deploymentId)) ||
    history.some((record) => record.unboundAt === undefined && heldElsewhere(record.adapterId, record.deploymentId))
  );
}

/**
 * True when another deployment unbound the same adapterId less than the window ago. A `now` or an
 * applicable `unboundAt` outside the harness timestamp profile rejects the reuse, failing closed.
 */
function reusedInsideWindow(
  entry: BoundEntry,
  history: readonly DeploymentRecord[],
  now: Instant | undefined,
): boolean {
  return history.some((record) => {
    if (record.unboundAt === undefined) return false;
    if (record.adapterId !== entry.adapter.adapterId || record.deploymentId === entry.deploymentId) return false;
    const unbound = parseInstant(record.unboundAt);
    return unbound === undefined || now === undefined || !elapsedAtLeast(unbound, now, REUSE_WINDOW_SECONDS);
  });
}

function entryViolations(
  entry: BoundEntry,
  all: readonly BoundEntry[],
  history: readonly DeploymentRecord[],
  now: Instant | undefined,
): Violation[] {
  const { adapter } = entry;
  const checks: readonly (readonly [boolean, RuleId, BindingField, string])[] = [
    [
      endpointSuffixFails(entry),
      "BINDING_ENDPOINT_SUFFIX",
      "endpoint",
      "the endpoint is not a URL whose path ends in /v{contractVersion}",
    ],
    [
      sharesAddress(entry, all),
      "BINDING_SHARED_ADDRESS",
      "endpoint",
      "another entry of the same specKey uses the same endpoint address",
    ],
    [adapter.hosting !== "option-a", "BINDING_HOSTING", "hosting", "hosting is not option-a"],
    [
      !isLowerKebabCase(adapter.adapterId),
      "BINDING_ADAPTER_ID_FORMAT",
      "adapterId",
      "adapterId is not lowercase kebab-case",
    ],
    [
      duplicatesAdapterId(entry, all, history),
      "BINDING_ADAPTER_ID_DUPLICATE",
      "adapterId",
      "another deployment holds the same adapterId",
    ],
    [
      reusedInsideWindow(entry, history, now),
      "BINDING_ADAPTER_ID_REUSE_WINDOW",
      "adapterId",
      "adapterId is reused within 3,720 seconds of another deployment's unbinding, or a timestamp is outside the harness timestamp profile (RFC 3339, no leap second)",
    ],
  ];
  return checks
    .filter(([fails]) => fails)
    .map(([, rule, field, message]) => ({ rule, path: pointer(entry.index, "intelligenceAdapter", field), message }));
}

/**
 * Validates every entry's intelligenceAdapter binding at the instant `now`, in the harness timestamp
 * profile. An entry with no intelligenceAdapter is not checked; the lookup fails it closed instead.
 */
export function checkBindings(
  entries: readonly DomainCapabilityEntry[],
  history: readonly DeploymentRecord[],
  now: string,
): BindingCheckResult {
  const bound = boundEntries(entries);
  const instant = parseInstant(now);
  const perEntry = bound.map((entry) => ({
    index: entry.index,
    violations: entryViolations(entry, bound, history, instant),
  }));
  const rejected = perEntry.filter((entry) => entry.violations.length > 0).map((entry) => entry.index);
  return { ...toResult(perEntry.flatMap((entry) => entry.violations)), rejected };
}

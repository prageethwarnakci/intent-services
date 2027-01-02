// Instants in the harness timestamp profile (RFC 3339, no leap second), for the adapterId reuse
// window. The window guards against token replay, so it must not depend on a host's lenient date
// parser: only `YYYY-MM-DDThh:mm:ss[.fraction]` with an explicit offset (`Z` or `±hh:mm`; `T` and
// `Z` in either case) naming a real calendar instant is accepted, and a second of 60 is not. Times
// are compared exactly, fractions included.

// The fraction is an alternation with the empty string, not an optional group, so no quantifier
// nests inside another.
const RFC_3339 = /^(\d{4})-(\d{2})-(\d{2})[Tt](\d{2}):(\d{2}):(\d{2})(\.\d+|)(?:[Zz]|([+-])(\d{2}):(\d{2}))$/;

export interface Instant {
  /** Whole seconds since the Unix epoch, offset applied. */
  readonly seconds: bigint;
  /** The fraction of a second as written, digits only; empty when absent. */
  readonly fraction: string;
}

/** The instant `text` names, or undefined when it is outside the harness timestamp profile. */
export function parseInstant(text: string): Instant | undefined {
  const match: readonly (string | undefined)[] | null = RFC_3339.exec(text);
  if (match === null) return undefined;
  const [year, month, day, hour, minute, second] = match.slice(1, 7).map(Number);
  const [, , , , , , , dotFraction = "", sign, offsetHour = "0", offsetMinute = "0"] = match;
  const fraction = dotFraction.slice(1);
  if (hour > 23 || minute > 59 || second > 59 || Number(offsetHour) > 23 || Number(offsetMinute) > 59) {
    return undefined;
  }
  const date = new Date(0);
  // setUTCFullYear keeps years below 100 as written, unlike Date.UTC.
  date.setUTCFullYear(year, month - 1, day);
  if (date.getUTCFullYear() !== year || date.getUTCMonth() !== month - 1 || date.getUTCDate() !== day) {
    return undefined;
  }
  const offsetSeconds = (Number(offsetHour) * 60 + Number(offsetMinute)) * 60 * (sign === "-" ? -1 : 1);
  const seconds = date.getTime() / 1000 + hour * 3600 + minute * 60 + second - offsetSeconds;
  return { seconds: BigInt(seconds), fraction };
}

/** True when at least `seconds` whole seconds separate `from` and the later `to`. */
export function elapsedAtLeast(from: Instant, to: Instant, seconds: number): boolean {
  const digits = Math.max(from.fraction.length, to.fraction.length);
  const scale = 10n ** BigInt(digits);
  const scaled = (instant: Instant): bigint =>
    instant.seconds * scale + BigInt(`0${instant.fraction.padEnd(digits, "0")}`);
  return scaled(to) - scaled(from) >= BigInt(seconds) * scale;
}

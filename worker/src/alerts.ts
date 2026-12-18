// The alert shown on a device's card and page (PROTOCOL.md section 3.9): the current state, not just
// the newest event. All events stay in the device's events (Activity, get_events) either way.

export interface AlertEvent {
  ts: string;
  name: string;
  level?: "info" | "warning" | "alarm";
  /** Names of earlier events this one resolves (e.g. protection_reset clears protection_tripped). */
  clears?: string[];
}

/** A warning is shown this long; an alarm until it is cleared or acknowledged. */
export const WARNING_BANNER_MS = 60 * 60 * 1000;

/**
 * The newest alarm that is still active, else the newest warning that is: not cleared by a later
 * event's `clears`, not acknowledged in the dashboard (`ackTs`: everything up to then), and for a
 * warning not older than WARNING_BANNER_MS. Events are stored oldest first.
 */
export function activeAlert<T extends AlertEvent>(events: T[], ackTs: string | null, now = Date.now()): T | null {
  let alarm: T | null = null;
  let warning: T | null = null;
  const cleared = new Set<string>();
  for (let i = events.length - 1; i >= 0; i--) {
    const e = events[i];
    if ((e.level === "alarm" || e.level === "warning") && !cleared.has(e.name) && !(ackTs && e.ts <= ackTs)) {
      if (e.level === "alarm") alarm ??= e;
      else if (now - Date.parse(e.ts) < WARNING_BANNER_MS) warning ??= e;
    }
    for (const n of e.clears ?? []) cleared.add(n); // only events before this one
  }
  return alarm ?? warning;
}

/** The optional `clears` field of an event message: up to 16 event names. */
export function parseClears(v: unknown): string[] | undefined {
  if (!Array.isArray(v)) return undefined;
  const names = v.filter((n): n is string => typeof n === "string" && n.length > 0 && n.length <= 64).slice(0, 16);
  return names.length ? names : undefined;
}
